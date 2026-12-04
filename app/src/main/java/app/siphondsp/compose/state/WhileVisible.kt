package app.siphondsp.compose.state

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CoroutineScope

/**
 * [LaunchedEffect] for a polling loop that should only run while the screen can be seen: [block]
 * starts when the activity is started, is cancelled when it is stopped, and starts again on return.
 *
 * A plain `LaunchedEffect { while (true) { ...; delay() } }` keeps going while the activity sits
 * stopped behind another app: Compose stops drawing, but `delay()` doesn't wait for frames. On the
 * head unit SiphonDSP_J is the home screen, so it sits stopped behind Maps or Spotify for hours;
 * a loop that reads the engine, or holds the spectrum analyser, must use this instead.
 */
@Composable
fun WhileVisibleEffect(vararg keys: Any?, block: suspend CoroutineScope.() -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, *keys) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED, block)
    }
}
