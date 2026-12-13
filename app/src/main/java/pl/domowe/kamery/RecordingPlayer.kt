// Plays one recording from the network share: pause, seeking and mute on top of LibVLC.
package pl.domowe.kamery

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout
import java.io.IOException

@Composable
fun RecordingVideo(session: RecordingSession, modifier: Modifier = Modifier) {
    AndroidView(
        factory = { ctx ->
            VLCVideoLayout(ctx).also { layout ->
                session.player.attachViews(layout, null, false, false)
                session.start()
            }
        },
        modifier = modifier,
    )
}

// An end this far before the real one means the connection broke, not that the recording finished.
private const val EARLY_END_MS = 5_000L

// Owns the VLC player and the network file of one recording; used on the main thread only.
// The screen reads the state below; release() must be called when the player is no longer shown.
class RecordingSession(
    private val context: Context,
    private val server: RecordingServer,
    private val path: String,
    private val scope: CoroutineScope,
    private val startAt: Long = 0,
    // Called when the recording was played to its end.
    private val onFinished: () -> Unit = {},
) {
    private val libVlc = LibVLC(context, arrayListOf("--file-caching=1000"))
    val player = MediaPlayer(libVlc)
    private val file =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) RecordingFile(server, path) else null
    private var descriptor: ParcelFileDescriptor? = null
    private var ended = false
    private var soundMuted = false
    // VLC refuses the volume until the audio output exists, so it is retried while playing.
    private var volumeApplied = false

    // Empty while everything is fine.
    var status by mutableStateOf("Otwieranie…")
        private set
    var playing by mutableStateOf(false)
        private set

    // Milliseconds; length is 0 until the recording is open.
    var position by mutableLongStateOf(startAt)
        private set
    var length by mutableLongStateOf(0L)
        private set

    // Bytes available when the recording was opened; 0 if not known.
    val openedSize: Long
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) file?.size ?: 0 else 0

    init {
        player.setEventListener { event -> onEvent(event) }
    }

    fun start() {
        if (file == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            play(startAt)
            return
        }
        scope.launch {
            try {
                descriptor = withContext(Dispatchers.IO) { file.open(context) }
                play(startAt)
            } catch (e: IOException) {
                status = "Błąd: ${e.message}"
            }
        }
    }

    fun togglePlay() {
        when {
            ended -> play(0)
            playing -> player.pause()
            else -> player.play()
        }
    }

    fun seekTo(time: Long) {
        if (length == 0L) return
        val target = time.coerceIn(0, length)
        position = target
        // After the end VLC has closed the file, so it has to be started again.
        if (ended) play(target) else player.setTime(target)
    }

    fun setSoundMuted(value: Boolean) {
        soundMuted = value
        volumeApplied = false
        applyVolume()
    }

    fun release() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) file?.cancel()
        player.setEventListener(null)
        player.stop()
        player.detachViews()
        player.release()
        libVlc.release()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) file?.close()
    }

    private fun play(from: Long) {
        val media = newMedia() ?: return
        media.setHWDecoderEnabled(true, false)
        if (from > 0) media.addOption(":start-time=${from / 1000}")
        ended = false
        volumeApplied = false
        player.media = media
        media.release()
        player.play()
    }

    private fun newMedia(): Media? {
        descriptor?.let {
            try {
                // VLC reads from the current position, which is at the end after the first play.
                Os.lseek(it.fileDescriptor, 0, OsConstants.SEEK_SET)
            } catch (e: ErrnoException) {
                Log.w("RecordingPlayer", "Cannot rewind", e)
                status = "Błąd: nie udało się otworzyć nagrania"
                return null
            }
            return Media(libVlc, it.fileDescriptor)
        }
        // Android 7 cannot show a network file to VLC as a local one, so VLC connects by itself
        // (slow start).
        val location = parseSmbAddress(server.address) ?: return null
        return Media(libVlc, Uri.parse(smbUrl(location, path))).apply {
            // Login as VLC options, so the password is never part of the address.
            addOption(":smb-user=${server.user}")
            addOption(":smb-pwd=${server.password}")
        }
    }

    private fun applyVolume() {
        if (!volumeApplied) volumeApplied = player.setVolume(if (soundMuted) 0 else 100) == 0
    }

    private fun onEvent(event: MediaPlayer.Event) {
        when (event.type) {
            MediaPlayer.Event.Playing -> {
                playing = true
                applyVolume()
            }
            MediaPlayer.Event.Paused -> playing = false
            MediaPlayer.Event.LengthChanged -> length = event.lengthChanged
            MediaPlayer.Event.TimeChanged -> {
                status = ""
                position = event.timeChanged
                applyVolume()
            }
            MediaPlayer.Event.EncounteredError -> {
                playing = false
                ended = true
                status = "Błąd: VLC nie odtworzył nagrania"
            }
            MediaPlayer.Event.EndReached -> {
                playing = false
                ended = true
                if (position < length - EARLY_END_MS) {
                    status = "Przerwane, sprawdź połączenie"
                } else {
                    status = "Koniec nagrania"
                    onFinished()
                }
            }
        }
    }
}
