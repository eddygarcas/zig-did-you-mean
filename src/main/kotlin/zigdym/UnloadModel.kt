package zigdym

import com.intellij.ide.AppLifecycleListener

/** With "Until the IDE closes", frees the models' graphics memory when the IDE exits. */
class UnloadModel : AppLifecycleListener {
    override fun appWillBeClosed(isRestart: Boolean) {
        if (DidYouMeanSettings.get().state.keepLoadedMinutes >= 0) return
        listOfNotNull(DidYouMeanService.loaded, DidYouMeanService.loadedCompletion).forEach { runCatching { it.unload() } }
    }
}
