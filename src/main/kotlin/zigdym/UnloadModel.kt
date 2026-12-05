package zigdym

import com.intellij.ide.AppLifecycleListener

/** With "Until the IDE closes", frees the model's graphics memory when the IDE exits. */
class UnloadModel : AppLifecycleListener {
    override fun appWillBeClosed(isRestart: Boolean) {
        if (DidYouMeanSettings.get().state.keepLoadedMinutes >= 0) return
        DidYouMeanService.loaded?.let { runCatching { it.unload() } }
    }
}
