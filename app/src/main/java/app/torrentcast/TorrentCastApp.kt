package app.torrentcast

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch

class TorrentCastApp : Application() {
    /** Torrent Cast itself: one for the whole app, whichever screen or service is using it. */
    lateinit var controller: Controller
        private set

    private val scope = MainScope()

    override fun onCreate() {
        super.onCreate()
        controller = Controller(this)
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                controller.setForeground(true)
                // Android may have refused the service while the app was behind: asked for again now that it
                // is in front (asking for one that runs does nothing).
                if (controller.backgroundWork.value) PlaybackService.start(this@TorrentCastApp)
            }

            override fun onStop(owner: LifecycleOwner) = controller.setForeground(false)
        })
        // While something this device cast is on the TV, a service keeps the app going when its screen is left
        // (the TV fetches a file from here, and the queue goes on). The service ends itself when that is over.
        scope.launch {
            controller.backgroundWork.collect { work -> if (work) PlaybackService.start(this@TorrentCastApp) }
        }
    }
}
