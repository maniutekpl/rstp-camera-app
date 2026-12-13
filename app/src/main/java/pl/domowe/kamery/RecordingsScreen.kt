// Recordings of one camera: choose a day, tap a time and watch it with seeking and fullscreen.
package pl.domowe.kamery

import android.content.Context
import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.IOException
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale

private const val SKIP_MS = 30_000L

// Growth worth continuing with while the camera is still recording the file.
private const val MIN_CONTINUE_MS = 10_000L

// day: "2026-12-13"; startSeconds: start counted from midnight; size in bytes.
private data class Recording(
    val fileName: String,
    val day: String,
    val startSeconds: Long,
    val size: Long,
)

// startAt: position to start from, in milliseconds.
private data class Playback(val recording: Recording, val startAt: Long = 0)

// The recording made right after this one; the list is sorted newest first.
private fun List<Recording>.after(recording: Recording) =
    lastOrNull { it.fileName > recording.fileName }

// Shinobi names recordings after their start, e.g. "2026-12-13T20-15-00.mp4".
private val FILE_NAME = Regex("""(\d{4}-\d{2}-\d{2})T(\d{2})-(\d{2})-(\d{2}).*\.mp4""")

private fun parseRecording(entry: SmbEntry): Recording? {
    val (day, hours, minutes, seconds) = FILE_NAME.matchEntire(entry.name)?.destructured ?: return null
    return Recording(
        fileName = entry.name,
        day = day,
        startSeconds = hours.toLong() * 3600 + minutes.toLong() * 60 + seconds.toLong(),
        size = entry.size,
    )
}

// "2026-12-13" → "nd., 13 gru"
private fun dayLabel(day: String): String = try {
    SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(day)
        ?.let { SimpleDateFormat("EEE, d MMM", Locale.forLanguageTag("pl")).format(it) } ?: day
} catch (e: ParseException) {
    day
}

private fun clockTime(seconds: Long) =
    "%02d:%02d:%02d".format(seconds / 3600 % 24, seconds / 60 % 60, seconds % 60)

private fun shortTime(milliseconds: Long) =
    "%d:%02d".format(milliseconds / 60_000, milliseconds / 1000 % 60)

@Composable
fun RecordingsScreen(camera: Camera, server: RecordingServer, onBack: () -> Unit) {
    val folder = childPath(parseSmbAddress(server.address)?.path ?: "", camera.recordingsFolder)
    // Newest first; null while loading.
    var recordings by remember { mutableStateOf<List<Recording>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    // Bumped on "Odśwież" to load the list again.
    var attempt by remember { mutableIntStateOf(0) }
    // null shows the newest day.
    var chosenDay by remember { mutableStateOf<String?>(null) }
    var playing by remember { mutableStateOf<Playback?>(null) }
    var fullscreenTapped by remember { mutableStateOf(false) }
    var controlsVisible by remember { mutableStateOf(true) }
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val fullscreen = playing != null && (fullscreenTapped || landscape)

    LaunchedEffect(server, folder, attempt) {
        recordings = null
        error = null
        try {
            recordings = listSmb(server, folder).mapNotNull { parseRecording(it) }
        } catch (e: IOException) {
            error = e.message
        }
    }

    // Plays what the camera recorded next. The newest recording may have grown or got a successor
    // since the list was loaded, so in that case the list is read again first.
    suspend fun playNext(finished: Playback, session: RecordingSession) {
        val recording = finished.recording
        var next = recordings?.after(recording)
        if (next == null) {
            val fresh = try {
                listSmb(server, folder).mapNotNull { parseRecording(it) }
            } catch (e: IOException) {
                return // already logged; the player keeps showing "Koniec nagrania"
            }
            recordings = fresh
            next = fresh.after(recording)
            val opened = session.openedSize
            val size = fresh.find { it.fileName == recording.fileName }?.size ?: 0
            if (opened in 1 until size) {
                val grownMs = (size - opened) * session.length / opened
                if (next != null || grownMs >= MIN_CONTINUE_MS) {
                    playing = Playback(recording, startAt = session.length)
                    return
                }
            }
        }
        if (next == null) return
        if (chosenDay == recording.day) chosenDay = next.day
        playing = Playback(next)
    }

    HideSystemBars(fullscreen)
    BackHandler(enabled = playing != null) {
        if (fullscreenTapped && !landscape) fullscreenTapped = false else playing = null
    }

    // As in ViewScreen, the video stays at the same place in the tree in both modes,
    // so switching to fullscreen does not open the recording again.
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(if (fullscreen) Color.Black else MaterialTheme.colorScheme.background)
            .then(if (fullscreen) Modifier else Modifier.safeDrawingPadding().padding(16.dp)),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!fullscreen) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    camera.name,
                    style = MaterialTheme.typography.headlineMedium,
                    maxLines = 1,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { attempt++ }) { Text("Odśwież") }
                OutlinedButton(onClick = onBack) { Text("Wróć") }
            }
        }

        playing?.let { playback ->
            val recording = playback.recording
            key(recording.fileName, playback.startAt) {
                KeepScreenOn()
                val context = LocalContext.current
                val scope = rememberCoroutineScope()
                var finished by remember { mutableStateOf(false) }
                val session = remember {
                    RecordingSession(
                        context = context,
                        server = server,
                        path = childPath(folder, recording.fileName),
                        scope = scope,
                        startAt = playback.startAt,
                        onFinished = { finished = true },
                    )
                }
                LaunchedEffect(finished) {
                    if (finished) {
                        playNext(playback, session)
                        finished = false
                    }
                }
                // Same setting as the live view.
                val prefs = remember { context.getSharedPreferences(PREFS_SETTINGS, Context.MODE_PRIVATE) }
                var soundMuted by remember { mutableStateOf(prefs.getBoolean(KEY_SOUND_MUTED, false)) }
                LaunchedEffect(soundMuted) { session.setSoundMuted(soundMuted) }
                DisposableEffect(Unit) {
                    onDispose { session.release() }
                }
                val controls = @Composable {
                    RecordingControls(
                        session = session,
                        recording = recording,
                        soundMuted = soundMuted,
                        onSoundMuted = {
                            soundMuted = it
                            prefs.edit().putBoolean(KEY_SOUND_MUTED, it).apply()
                        },
                    )
                }

                Box(
                    modifier = (if (fullscreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth().aspectRatio(16f / 9f))
                        .background(Color.Black),
                ) {
                    RecordingVideo(session, modifier = Modifier.fillMaxSize())
                    // Transparent layer on top of the video: the video view itself would swallow taps.
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .pointerInput(fullscreen) {
                                detectTapGestures {
                                    if (fullscreen) {
                                        controlsVisible = !controlsVisible
                                    } else {
                                        fullscreenTapped = true
                                        controlsVisible = true
                                    }
                                }
                            },
                    )
                    if (fullscreen && controlsVisible) {
                        // Dark colours in both themes, because the controls lie on the picture.
                        MaterialTheme(colorScheme = darkColorScheme()) {
                            Surface(
                                color = Color.Black.copy(alpha = 0.6f),
                                contentColor = Color.White,
                                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) {
                                    controls()
                                }
                            }
                        }
                    }
                }
                if (!fullscreen) Column { controls() }
            }
        }

        if (!fullscreen) {
            val loaded = recordings
            when {
                error != null -> Text(error ?: "", color = MaterialTheme.colorScheme.error)
                loaded == null -> Text("Wczytywanie listy nagrań…")
                loaded.isEmpty() -> Text("W folderze tej kamery nie ma nagrań.")
                else -> RecordingList(
                    recordings = loaded,
                    chosenDay = chosenDay,
                    playing = playing?.recording,
                    onDay = { chosenDay = it },
                    onPlay = { playing = Playback(it) },
                )
            }
        }
    }
}

@Composable
private fun RecordingList(
    recordings: List<Recording>,
    chosenDay: String?,
    playing: Recording?,
    onDay: (String) -> Unit,
    onPlay: (Recording) -> Unit,
) {
    val byDay = remember(recordings) { recordings.groupBy { it.day } }
    // The chosen day may disappear after a refresh, when the server deletes old recordings.
    val day = chosenDay?.takeIf { it in byDay } ?: byDay.keys.first()

    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(byDay.keys.toList(), key = { it }) { item ->
            FilterChip(
                selected = item == day,
                onClick = { onDay(item) },
                label = { Text(dayLabel(item)) },
            )
        }
    }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(96.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(byDay.getValue(day), key = { it.fileName }) { recording ->
            val label = @Composable { Text(clockTime(recording.startSeconds).take(5)) }
            if (recording.fileName == playing?.fileName) {
                Button(onClick = {}) { label() }
            } else {
                OutlinedButton(onClick = { onPlay(recording) }) { label() }
            }
        }
    }
}

@Composable
private fun RecordingControls(
    session: RecordingSession,
    recording: Recording,
    soundMuted: Boolean,
    onSoundMuted: (Boolean) -> Unit,
) {
    // Position under the finger while the slider is dragged; the video jumps when it is let go.
    var dragged by remember { mutableStateOf<Float?>(null) }
    val position = dragged?.toLong() ?: session.position
    val ready = session.length > 0

    Row(verticalAlignment = Alignment.CenterVertically) {
        // Real time of the picture, as on the clock.
        Text(
            "${dayLabel(recording.day)}, ${clockTime(recording.startSeconds + position / 1000)}",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.weight(1f),
        )
        Text(
            session.status.ifEmpty { "${shortTime(position)} / ${shortTime(session.length)}" },
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    Slider(
        value = position.toFloat().coerceIn(0f, session.length.toFloat()),
        onValueChange = { dragged = it },
        onValueChangeFinished = {
            dragged?.let { session.seekTo(it.toLong()) }
            dragged = null
        },
        valueRange = 0f..session.length.coerceAtLeast(1).toFloat(),
        enabled = ready,
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(enabled = ready, onClick = { session.seekTo(session.position - SKIP_MS) }) {
            Text("−30 s")
        }
        TextButton(enabled = ready, onClick = { session.togglePlay() }) {
            Text(if (session.playing) "Pauza" else "Odtwórz")
        }
        TextButton(enabled = ready, onClick = { session.seekTo(session.position + SKIP_MS) }) {
            Text("+30 s")
        }
        TextButton(onClick = { onSoundMuted(!soundMuted) }) {
            Text(if (soundMuted) "🔇 Włącz dźwięk" else "🔊 Wycisz")
        }
    }
}
