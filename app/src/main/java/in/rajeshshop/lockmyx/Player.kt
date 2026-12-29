package `in`.rajeshshop.lockmyx

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import dev.jdtech.mpv.MPVLib
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Inbuilt mpv player (libmpv + FFmpeg) for video AND audio inside the vault.
 * The file is stream-decrypted from the vault folder to a private cache temp
 * file (bounded memory), played, then shredded. No separate audio player.
 *
 * Controls (Rajesh's order, v1.3) — ONLY: Previous, Play/Pause, Forward +10s,
 * Next, Mute. Plus a thin seek bar with times. No speed/subtitle/rotate/etc.
 * Controls auto-hide while playing; tap the video to show/hide them.
 *
 * libmpv 0.5.1 API note: MPVLib is a static Java wrapper. The instance-style
 * API only exists in libmpv 1.0.0+, which needs a newer toolchain than this
 * project uses — see app/build.gradle.kts.
 */
@Composable
fun MpvPlayerScreen(store: VaultStore, playlist: List<VaultItem>,
                    startId: String, onBack: () -> Unit) {
    var index by remember(startId) {
        mutableStateOf(playlist.indexOfFirst { it.id == startId }.coerceAtLeast(0))
    }
    val item = playlist.getOrNull(index)
    if (item == null) {
        LaunchedEffect(Unit) { onBack() }
        Box(Modifier.fillMaxSize().background(Color.Black))
        return
    }
    // key() fully remounts mpv per track: temp file shredded, next decrypted.
    key(item.id) {
        MpvTrackScreen(
            store = store, item = item,
            hasPrev = index > 0, hasNext = index < playlist.size - 1,
            onPrev = { if (index > 0) index-- },
            onNext = { if (index < playlist.size - 1) index++ },
            onEnded = { if (index < playlist.size - 1) index++ },
            onBack = onBack)
    }
}

@Composable
private fun MpvTrackScreen(store: VaultStore, item: VaultItem,
                           hasPrev: Boolean, hasNext: Boolean,
                           onPrev: () -> Unit, onNext: () -> Unit,
                           onEnded: () -> Unit, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var tempFile by remember { mutableStateOf<File?>(null) }
    var mpvReady by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var muted by remember { mutableStateOf(false) }
    var position by remember { mutableStateOf(0.0) }
    var duration by remember { mutableStateOf(0.0) }
    var error by remember { mutableStateOf<String?>(null) }
    var surface by remember { mutableStateOf<Surface?>(null) }
    var surfaceReady by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var decrypting by remember { mutableStateOf(true) }
    var loadStartedAt by remember { mutableStateOf(0L) }
    var softwareRetry by remember { mutableStateOf(false) }
    var controlsVisible by remember { mutableStateOf(true) }
    var endedHandled by remember { mutableStateOf(false) }
    val isAudio = item.kind == Kind.AUDIO

    // auto-hide controls after 3s of playing; any tap brings them back
    LaunchedEffect(controlsVisible, playing) {
        if (controlsVisible && playing && !isAudio) {
            delay(3000)
            if (playing) controlsVisible = false
        }
    }

    val observer = remember {
        object : MPVLib.EventObserver {
            override fun eventProperty(property: String) { }
            override fun eventProperty(property: String, value: Long) { }
            override fun eventProperty(property: String, value: Double) {
                when (property) {
                    "time-pos" -> position = value
                    "duration" -> duration = value
                }
            }
            override fun eventProperty(property: String, value: Boolean) {
                if (property == "pause") playing = !value
            }
            override fun eventProperty(property: String, value: String) { }
            override fun event(eventId: Int) {
                // mpv event ids: 7 = END_FILE, 8 = FILE_LOADED
                when (eventId) {
                    8 -> AppLog.log("play", "mpv file loaded kind=${item.kind}")
                    7 -> {
                        AppLog.log("play", "mpv end-file pos=$position dur=$duration")
                        if (duration > 0 && position >= duration - 1.5) {
                            playing = false
                            if (!endedHandled) { endedHandled = true; onEnded() }
                        }
                    }
                }
            }
        }
    }

    LaunchedEffect(item.id) {
        try {
            AppLog.log("play", "open kind=${item.kind} mime=${item.mime} " +
                "ext=${item.name.substringAfterLast('.', "?")} size=${item.size}")
            val f = withContext(Dispatchers.IO) { store.decryptToTemp(item) }
            decrypting = false
            tempFile = f
            MPVLib.create(ctx)
            MPVLib.setOptionString("vo", if (isAudio) "null" else "gpu")
            MPVLib.setOptionString("gpu-context", "android")
            MPVLib.setOptionString("hwdec", "mediacodec-copy,mediacodec,no")
            MPVLib.setOptionString("cache", "yes")
            MPVLib.setOptionString("demuxer-max-bytes", "64MiB")
            MPVLib.setOptionString("audio-file-auto", "no")
            MPVLib.setOptionString("ao", "audiotrack")
            MPVLib.setOptionString("force-window", "no")
            MPVLib.init()
            MPVLib.observeProperty("time-pos", MPVLib.MPV_FORMAT_DOUBLE)
            MPVLib.observeProperty("duration", MPVLib.MPV_FORMAT_DOUBLE)
            MPVLib.observeProperty("pause", MPVLib.MPV_FORMAT_FLAG)
            MPVLib.addObserver(observer)
            mpvReady = true
            if (isAudio) {
                MPVLib.command(arrayOf("loadfile", f.absolutePath)); loaded = true
                loadStartedAt = System.currentTimeMillis()
            }
            playing = true
        } catch (t: Throwable) {
            decrypting = false
            AppLog.error("play", "open failed kind=${item.kind} mime=${item.mime}", t)
            error = "Could not play this file. Reason saved in Settings > Log. " +
                "You can Export it and open it in another player."
        }
    }

    LaunchedEffect(mpvReady, surface) {
        val s = surface
        if (mpvReady && s != null) MPVLib.attachSurface(s)
    }

    LaunchedEffect(mpvReady, tempFile, surfaceReady) {
        val f = tempFile
        if (mpvReady && f != null && surfaceReady && !loaded) {
            MPVLib.command(arrayOf("loadfile", f.absolutePath)); loaded = true
            loadStartedAt = System.currentTimeMillis()
        }
    }

    DisposableEffect(item.id) {
        onDispose {
            try { MPVLib.removeObserver(observer) } catch (_: Exception) { }
            try { MPVLib.command(arrayOf("stop")) } catch (_: Exception) { }
            try { MPVLib.destroy() } catch (_: Exception) { }
            tempFile?.let { Crypto.shred(it) }
        }
    }

    LaunchedEffect(loaded, duration, softwareRetry) {
        if (loaded && duration <= 0.0 && loadStartedAt > 0) {
            delay(9000)
            if (duration <= 0.0 && error == null) {
                val f = tempFile
                if (!softwareRetry && f != null && mpvReady) {
                    softwareRetry = true
                    AppLog.log("play", "no duration after 9s, retrying software decode " +
                        "kind=${item.kind} mime=${item.mime}")
                    try {
                        MPVLib.setPropertyString("hwdec", "no")
                        MPVLib.command(arrayOf("loadfile", f.absolutePath))
                        loadStartedAt = System.currentTimeMillis()
                    } catch (t: Throwable) {
                        AppLog.error("play", "software retry failed", t)
                    }
                } else {
                    AppLog.error("play", "mpv could not load kind=${item.kind} " +
                        "mime=${item.mime} ext=${item.name.substringAfterLast('.', "?")} " +
                        "size=${item.size} (unsupported codec/container or corrupt file)",
                        RuntimeException("mpv load timeout, duration=0"))
                    error = "This video could not be played (unsupported codec or " +
                        "damaged file). Reason saved in Settings > Log. " +
                        "Export it to try another player."
                    playing = false
                }
            }
        }
    }

    LaunchedEffect(mpvReady) {
        while (true) {
            delay(500)
            if (mpvReady) {
                MPVLib.getPropertyDouble("time-pos")?.let { position = it }
                MPVLib.getPropertyDouble("duration")?.let { if (it > 0) duration = it }
                MPVLib.getPropertyBoolean("pause")?.let { playing = !it }
            }
        }
    }

    fun togglePlay() {
        if (!mpvReady) return
        // replay from the start if the track had finished
        if (!playing && duration > 0 && position >= duration - 0.5) {
            MPVLib.command(arrayOf("seek", "0", "absolute"))
            endedHandled = false
        }
        MPVLib.setPropertyBoolean("pause", playing)
        controlsVisible = true
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // ---- video / audio surface (tap toggles controls) ----
        Box(Modifier.fillMaxSize().clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null) { controlsVisible = !controlsVisible },
            contentAlignment = Alignment.Center) {
            if (isAudio) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(150.dp).clip(RoundedCornerShape(28.dp))
                        .background(Brand.Orange), contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.MusicNote, null, tint = Color.White,
                            modifier = Modifier.size(80.dp))
                    }
                    Spacer(Modifier.height(16.dp))
                    Text(item.name, color = Color.White, fontSize = 16.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 28.dp))
                }
            } else {
                AndroidView(factory = { c ->
                    SurfaceView(c).also { sv ->
                        sv.holder.addCallback(object : SurfaceHolder.Callback {
                            override fun surfaceCreated(h: SurfaceHolder) {
                                surface = h.surface
                                surfaceReady = true
                            }
                            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {
                                if (mpvReady) MPVLib.setPropertyString(
                                    "android-surface-size", "${w}x$ht")
                            }
                            override fun surfaceDestroyed(h: SurfaceHolder) {
                                surfaceReady = false
                                surface = null
                                if (mpvReady) MPVLib.detachSurface()
                            }
                        })
                    }
                }, modifier = Modifier.fillMaxSize())
            }
            if (decrypting) Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = Brand.Orange)
                Spacer(Modifier.height(12.dp))
                Text("Decrypting…", color = Color.White, fontSize = 14.sp)
            }
            if (error != null) Text(error!!, color = Color(0xFFFCA5A5),
                modifier = Modifier.padding(20.dp))
        }

        // ---- top bar: back + title (auto-hides with controls) ----
        AnimatedVisibility(visible = controlsVisible || !playing || isAudio,
            enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter)) {
            Row(Modifier.fillMaxWidth()
                .background(Color.Black.copy(alpha = 0.45f))
                .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack, modifier = Modifier.size(52.dp)) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White)
                }
                Text(item.name, color = Color.White, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f))
            }
        }

        // ---- bottom controls: seek + ONLY Prev / Play / +10s / Next / Mute ----
        AnimatedVisibility(visible = controlsVisible || !playing || isAudio,
            enter = fadeIn(), exit = fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)) {
            Column(Modifier.fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.94f))
                .padding(horizontal = 18.dp, vertical = 12.dp)) {
                // thin seek bar + times
                Slider(
                    value = if (duration > 0)
                        (position / duration).toFloat().coerceIn(0f, 1f) else 0f,
                    onValueChange = { v ->
                        controlsVisible = true
                        if (duration > 0) position = v * duration
                    },
                    onValueChangeFinished = {
                        if (duration > 0 && mpvReady)
                            MPVLib.command(arrayOf("seek", position.toString(), "absolute"))
                    },
                    colors = SliderDefaults.colors(
                        thumbColor = Brand.Orange,
                        activeTrackColor = Brand.Orange,
                        inactiveTrackColor =
                            MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth().height(28.dp))
                Row(Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(fmtTime(position), fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface)
                    Text(fmtTime(duration), fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically) {
                    PlayerBtn(Icons.Filled.SkipPrevious, "Previous", enabled = hasPrev) {
                        controlsVisible = true; onPrev()
                    }
                    // big orange play/pause (Concept 4)
                    Box(Modifier.size(72.dp).clip(CircleShape).background(Brand.Orange)
                        .clickable { togglePlay() },
                        contentAlignment = Alignment.Center) {
                        Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            if (playing) "Pause" else "Play", tint = Color.White,
                            modifier = Modifier.size(40.dp))
                    }
                    PlayerBtn(Icons.Filled.Forward10, "Forward 10 seconds") {
                        controlsVisible = true
                        if (mpvReady) MPVLib.command(arrayOf("seek", "10", "relative"))
                    }
                    PlayerBtn(Icons.Filled.SkipNext, "Next", enabled = hasNext) {
                        controlsVisible = true; onNext()
                    }
                    PlayerBtn(
                        if (muted) Icons.Filled.VolumeOff else Icons.Filled.VolumeUp,
                        if (muted) "Unmute" else "Mute") {
                        controlsVisible = true
                        muted = !muted
                        if (mpvReady) MPVLib.setPropertyBoolean("mute", muted)
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerBtn(icon: ImageVector, label: String,
                      enabled: Boolean = true, onClick: () -> Unit) {
    val tint = if (enabled) MaterialTheme.colorScheme.onSurface
               else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    Box(Modifier.size(58.dp).clip(CircleShape)
        .background(MaterialTheme.colorScheme.surfaceVariant.copy(
            alpha = if (enabled) 0.75f else 0.35f))
        .clickable(enabled = enabled) { onClick() },
        contentAlignment = Alignment.Center) {
        Icon(icon, label, tint = tint, modifier = Modifier.size(30.dp))
    }
}

fun fmtTime(sec: Double): String {
    if (sec.isNaN() || sec < 0) return "0:00"
    val s = sec.toInt()
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
           else "%d:%02d".format(s / 60, s % 60)
}
