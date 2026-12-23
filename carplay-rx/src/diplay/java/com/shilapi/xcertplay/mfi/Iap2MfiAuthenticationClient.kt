// CarBridge: expose payload-free stages and typed outcomes for local diagnostics.
package com.shilapi.xcertplay.mfi

import com.shilapi.xcertplay.iap2.message.Iap2AuthenticationMessages
import com.shilapi.xcertplay.iap2.session.Iap2Session
import com.shilapi.xcertplay.iap2.wire.Iap2Frame

/** Runs LIVI's minimal iAP2 CSM MFi exchange without taking ownership of [Iap2Session]. */
class Iap2MfiAuthenticationClient(
    private val authentication: MfiAuthenticator,
    private val maximumCertificateLength: Int = MfiAuthenticationClient.DEFAULT_MAXIMUM_CERTIFICATE_OUTPUT_LENGTH,
    private val onStep: (Step) -> Unit = {},
) {
    enum class Step { CERTIFICATE_SENT, SIGNING, RESPONSE_SENT }

    init {
        require(maximumCertificateLength in 1..MAX_CSM_CERTIFICATE_BYTES) {
            "maximumCertificateLength must be in 1..$MAX_CSM_CERTIFICATE_BYTES"
        }
    }

    /** Blocks until the phone confirms AA05, or throws a typed authentication failure. */
    fun run(
        session: Iap2Session,
        timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
        onProgress: (String) -> Unit = {},
    ) = exchange(session::recv, session::send, { session.isClosed }, timeoutMillis, onProgress)

    internal fun exchange(
        recv: (Long) -> Iap2Frame?,
        send: (Iap2Frame, Long) -> Unit,
        closed: () -> Boolean,
        timeoutMillis: Long,
        onProgress: (String) -> Unit = {},
    ) {
        require(timeoutMillis in 1..MAX_TIMEOUT_MILLIS) {
            "timeoutMillis must be in 1..$MAX_TIMEOUT_MILLIS"
        }
        val deadlineNanos = deadlineAfter(timeoutMillis)
        val certificate = authentication.readCertificate(maximumCertificateLength)
        val certificateFrame = when (authentication.certificateType) {
            MfiCertificateType.MFI -> Iap2AuthenticationMessages.accessoryCertificate(certificate)
            MfiCertificateType.BAA -> Iap2AuthenticationMessages.accessoryCertificateBody(certificate)
        }
        val certificatePayloadBytes = certificateFrame.payload.size
        onProgress(
            "mfi type=${authentication.certificateType} " +
                "certificate loaded bytes=${certificate.size} " +
                "payload bytes=$certificatePayloadBytes",
        )
        fun budget(): Long = remainingMillis(deadlineNanos).also {
            if (it == 0L) throw Iap2MfiAuthenticationException.timeout()
        }
        while (true) {
            val frame = recv(budget()) ?: if (closed()) {
                throw Iap2MfiAuthenticationException("iAP2 channel closed", reason = Iap2MfiAuthenticationException.Reason.CLOSED)
            } else throw Iap2MfiAuthenticationException.timeout()
            when (frame.messageId) {
                REQUEST_CERTIFICATE -> {
                    onProgress("iap2 mfi rx=0xaa00 request-certificate")
                    send(certificateFrame, budget())
                    onStep(Step.CERTIFICATE_SENT)
                    onProgress("iap2 mfi tx=0xaa01 certificate bytes=$certificatePayloadBytes")
                }
                REQUEST_CHALLENGE -> {
                    val challenge = requireParameterZero(frame)
                    if (challenge.size !in 1..MAXIMUM_CHALLENGE_BYTES) {
                        throw Iap2MfiAuthenticationException("Invalid iAP2 MFi challenge length ${challenge.size}")
                    }
                    onProgress("iap2 mfi rx=0xaa02 challenge bytes=${challenge.size}")
                    onStep(Step.SIGNING)
                    val signature = try {
                        authentication.signChallenge(challenge)
                    } catch (error: Exception) {
                        throw Iap2MfiAuthenticationException("Accessory signing failed", error,
                            Iap2MfiAuthenticationException.Reason.SIGNING)
                    }
                    send(Iap2AuthenticationMessages.response(signature), budget())
                    onStep(Step.RESPONSE_SENT)
                    onProgress("iap2 mfi tx=0xaa03 signature bytes=${signature.size}")
                }
                AUTHENTICATION_SUCCEEDED -> {
                    onProgress("iap2 mfi rx=0xaa05 authentication-succeeded")
                    return
                }
                AUTHENTICATION_FAILED -> throw Iap2MfiAuthenticationException(
                    "iPhone sent AuthenticationFailed", reason = Iap2MfiAuthenticationException.Reason.REJECTED,
                )
                else -> throw Iap2MfiAuthenticationException(
                    "Unexpected iAP2 MFi message 0x${frame.messageId.toString(16).padStart(4, '0')}",
                )
            }
        }
    }

    private fun requireParameterZero(frame: Iap2Frame): ByteArray {
        return try {
            Iap2AuthenticationMessages.challenge(frame)
        } catch (failure: Exception) {
            throw Iap2MfiAuthenticationException("iAP2 MFi challenge is missing parameter 0", failure)
        }
    }

    private fun deadlineAfter(timeoutMillis: Long): Long {
        val now = System.nanoTime()
        val delta = timeoutMillis * NANOS_PER_MILLISECOND
        return if (Long.MAX_VALUE - now < delta) Long.MAX_VALUE else now + delta
    }

    private fun remainingMillis(deadlineNanos: Long): Long {
        val remaining = deadlineNanos - System.nanoTime()
        if (remaining <= 0) return 0
        return ((remaining + NANOS_PER_MILLISECOND - 1) / NANOS_PER_MILLISECOND)
            .coerceAtMost(MAX_TIMEOUT_MILLIS)
    }

    companion object {
        private const val REQUEST_CERTIFICATE = 0xaa00
        private const val CERTIFICATE = 0xaa01
        private const val REQUEST_CHALLENGE = 0xaa02
        private const val RESPONSE = 0xaa03
        private const val AUTHENTICATION_FAILED = 0xaa04
        private const val AUTHENTICATION_SUCCEEDED = 0xaa05
        private const val MAXIMUM_CHALLENGE_BYTES = 128
        private const val MAX_CSM_CERTIFICATE_BYTES = 65_525
        private const val DEFAULT_TIMEOUT_MILLIS = 30_000L
        private const val MAX_TIMEOUT_MILLIS = 5 * 60 * 1_000L
        private const val NANOS_PER_MILLISECOND = 1_000_000L
    }
}

/** A malformed, rejected, unexpected, or timed-out iAP2 MFi authentication exchange. */
class Iap2MfiAuthenticationException(
    message: String,
    cause: Throwable? = null,
    val reason: Reason = Reason.PROTOCOL,
) : MfiException(message, cause) {
    enum class Reason { PROTOCOL, CLOSED, TIMEOUT, REJECTED, SIGNING }
    companion object {
        internal fun timeout() = Iap2MfiAuthenticationException(
            "Timed out during iAP2 MFi authentication", reason = Reason.TIMEOUT,
        )
    }
}
