package android.os

// Single-threaded stand-in for the host runner. Never packaged with the app.
class CancellationSignal {
    private var cancelled = false
    private var listener: (() -> Unit)? = null
    fun setOnCancelListener(callback: (() -> Unit)?) {
        listener = callback
        if (cancelled) callback?.invoke()
    }
    fun cancel() {
        if (cancelled) return
        cancelled = true
        listener?.invoke()
    }
    fun throwIfCanceled() { if (cancelled) throw java.util.concurrent.CancellationException() }
}
