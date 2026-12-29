package me.d3sox.nevumi.ui

import androidx.compose.runtime.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** The background work of a form: [busy] while it runs, and [error] after it failed, which the form can also set or clear. */
@Stable
internal class BusyAction(private val scope: CoroutineScope) {
    var busy by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)

    /** Runs [operation] unless another one still runs, as a second tap can arrive before the form is disabled; a failure without a message shows [fallback]. */
    fun run(fallback: String? = null, operation: suspend () -> Unit) {
        if (busy) return
        busy = true; error = null
        scope.launch {
            try { operation() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { error = failure.message ?: fallback ?: failure.toString() }
            finally { busy = false }
        }
    }
}

@Composable
internal fun rememberBusyAction(): BusyAction {
    val scope = rememberCoroutineScope()
    return remember { BusyAction(scope) }
}
