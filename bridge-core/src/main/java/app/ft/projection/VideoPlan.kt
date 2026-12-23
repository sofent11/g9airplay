// Modified for CarBridge: standalone single-profile Android sender.
package app.ft.projection

data class VideoPlan(
    val contentWidth: Int,
    val contentHeight: Int,
    val streamWidth: Int,
    val streamHeight: Int,
    val fps: Int,
    val bitrate: Int,
    val qpFloor: Int = 0,
    val constantBitrate: Boolean = false,
    val preserveAspect: Boolean = false,
    val allowVbrFallback: Boolean = false
)
