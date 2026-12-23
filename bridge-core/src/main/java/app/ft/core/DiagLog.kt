package app.ft.core

// FT messages may include peer identifiers and pairing details. Keep only severity totals.
object DiagLog {
    private val warnings = java.util.concurrent.atomic.AtomicInteger()
    val warningCount get() = warnings.get()
    fun i(tag: String, message: String) = Unit
    fun d(tag: String, message: String) = Unit
    fun e(tag: String, message: String, error: Throwable) { warnings.incrementAndGet() }
    fun w(tag: String, message: String) { warnings.incrementAndGet() }
}
