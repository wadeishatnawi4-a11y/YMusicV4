package io.ymusic.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.launch

/**
 * Hongqi: the car system's steering keys, sent straight to this app. Media sessions and media-button
 * routing depend on a listener grant and on which app the car hands its keys to; this explicit
 * broadcast reaches the player whether the app is on screen or in the background.
 *
 * Extra "cmd": next / prev (the player's own Next / Previous: the next video, or 10 s when there is
 * none), fwd / back (10 s), toggle, play, pause.
 */
class HongqiControl : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val cmd = intent.getStringExtra("cmd") ?: return
        val app = context.applicationContext as? YMusicApplication ?: return
        val pending = goAsync()
        val graph = app.graphAsync()
        app.appScope.launch {
            try {
                val p = graph.await().player
                when (cmd) {
                    "next" -> p.skipNext()
                    "prev" -> p.skipPrev()
                    "fwd" -> {
                        val pr = p.progress.value
                        val to = pr.positionMs + 10_000L
                        p.seekTo(if (pr.durationMs > 0L) to.coerceAtMost(maxOf(0L, pr.durationMs - 1_000L)) else to)
                    }
                    "back" -> p.seekTo((p.progress.value.positionMs - 10_000L).coerceAtLeast(0L))
                    "toggle" -> p.togglePlay()
                    "play" -> p.play()
                    "pause" -> p.pause()
                    else -> Log.w(TAG, "unknown command $cmd")
                }
                Log.i(TAG, "steering $cmd")
            } catch (t: Throwable) {
                Log.w(TAG, "steering $cmd failed", t)
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "HongqiControl"
    }
}
