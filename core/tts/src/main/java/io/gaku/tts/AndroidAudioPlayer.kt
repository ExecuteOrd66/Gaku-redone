package io.gaku.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

/**
 * Android [AudioPlayer] implementation using [MediaPlayer] with
 * [AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK] so background game/video audio ducks smoothly
 * during Japanese TTS playback and immediately resumes on completion, error, or interrupt.
 */
class AndroidAudioPlayer(
    context: Context,
) : AudioPlayer {

    private val audioManager = context.applicationContext
        .getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val audioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val lock = Any()
    private var activePlayer: MediaPlayer? = null
    private var activeFocusRequest: AudioFocusRequest? = null
    private var activeContinuation: CancellableContinuation<Boolean>? = null

    override suspend fun playFile(file: File): Boolean = withContext(Dispatchers.IO) {
        if (!file.isFile || file.length() <= 0L) return@withContext false

        stop()

        suspendCancellableCoroutine { cont ->
            val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(audioAttributes)
                .setOnAudioFocusChangeListener { change ->
                    if (change == AudioManager.AUDIOFOCUS_LOSS ||
                        change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                    ) {
                        stop()
                    }
                }
                .build()

            val focusResult = audioManager.requestAudioFocus(focusRequest)
            if (focusResult == AudioManager.AUDIOFOCUS_REQUEST_FAILED) {
                cont.resume(false)
                return@suspendCancellableCoroutine
            }

            val player = MediaPlayer()
            try {
                player.setAudioAttributes(audioAttributes)
                player.setDataSource(file.absolutePath)
                player.setOnCompletionListener {
                    finishPlayback(success = true)
                }
                player.setOnErrorListener { _, _, _ ->
                    finishPlayback(success = false)
                    true
                }
                player.prepare()

                synchronized(lock) {
                    activePlayer = player
                    activeFocusRequest = focusRequest
                    activeContinuation = cont
                }

                cont.invokeOnCancellation {
                    stop()
                }

                player.start()
            } catch (_: Throwable) {
                runCatching { player.release() }
                runCatching { audioManager.abandonAudioFocusRequest(focusRequest) }
                if (cont.isActive) cont.resume(false)
            }
        }
    }

    override fun stop() {
        finishPlayback(success = false)
    }

    override fun release() {
        stop()
    }

    private fun finishPlayback(success: Boolean) {
        val player: MediaPlayer?
        val focus: AudioFocusRequest?
        val cont: CancellableContinuation<Boolean>?
        synchronized(lock) {
            player = activePlayer
            focus = activeFocusRequest
            cont = activeContinuation
            activePlayer = null
            activeFocusRequest = null
            activeContinuation = null
        }

        if (player != null) {
            runCatching {
                if (player.isPlaying) player.stop()
            }
            runCatching { player.release() }
        }
        if (focus != null) {
            runCatching { audioManager.abandonAudioFocusRequest(focus) }
        }
        if (cont != null && cont.isActive) {
            cont.resume(success)
        }
    }
}
