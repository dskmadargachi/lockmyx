package `in`.rajeshshop.lockmyx

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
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
 * The file is decrypted to a private cache temp file, played, then shredded.
 * No separate audio player — audio uses this same screen with a music tile.
 *
 * libmpv 0.5.1 API note: MPVLib is a static Java wrapper (create/init/
 * command/getProperty... are static, format constants are MPVLib.MPV_FORMAT_*,
 * and EventObserver has six abstract methods, all implemented below).
 * The instance-style API (MPVLib.create() returning a player, MpvFormat)
 * only exists in libmpv 1.0.0+, which needs a newer AGP/Kotlin/compileSdk
 * than this project uses — see app/build.gradle.kts.
 */
@Composable
fun MpvPlayerScreen(store: VaultStore, item: VaultItem, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var tempFile by remember { mutableStateOf<File?>(null) }
    var mpvReady by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(false) }
    var position by remember { mutableStateOf(0.0) }
    var duration by remember { mutableStateOf(0.0) }
    var speed by remember { mutableStateOf(1.0) }
    var rotated by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var surface by remember { mutableStateOf<Surface?>(null) }
    var surfaceReady by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    var decrypting by remember { mutableStateOf(true) }
    var loadStartedAt by remember { mutableStateOf(0L) }
    var softwareRetry by remember { mutableStateOf(false) }
    val isAudio = item.kind == Kind.AUDIO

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
                        if (duration > 0 && position >= duration - 1.5) playing = false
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
            // Hardware decode first (mpv falls back to software per-codec);
            // if nothing loads we retry once fully in software below.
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

    // Attach as soon as both mpv and the Surface exist (either may come first:
    // decrypting the file takes time, so surfaceCreated can fire before init).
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

    // keep position fresh even if property events are sparse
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

    Column(Modifier.fillMaxSize().background(Color(0xFF0B0B12))) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White)
            }
            Text(item.name, color = Color.White, fontWeight = FontWeight.SemiBold,
                maxLines = 1, modifier = Modifier.weight(1f))
            Text("mpv", color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
        }

        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
            if (isAudio) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Box(Modifier.size(150.dp).clip(RoundedCornerShape(28.dp))
                        .background(Brand.Orange), contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.MusicNote, null, tint = Color.White,
                            modifier = Modifier.size(80.dp))
                    }
                    Spacer(Modifier.height(16.dp))
                    Text(item.name, color = Color.White, fontSize = 16.sp)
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
                if (!playing) {
                    Box(Modifier.size(84.dp).clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.45f))
                        .clickable { if (mpvReady) MPVLib.setPropertyBoolean("pause", false) },
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.PlayArrow, "Play", tint = Color.White,
                            modifier = Modifier.size(48.dp))
                    }
                }
            }
            if (decrypting) Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = Brand.Orange)
                Spacer(Modifier.height(12.dp))
                Text("Decrypting…", color = Color.White, fontSize = 14.sp)
            }
            if (error != null) Text(error!!, color = Color(0xFFFCA5A5), modifier = Modifier.padding(20.dp))
        }

        Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
            Slider(
                value = if (duration > 0) (position / duration).toFloat().coerceIn(0f, 1f) else 0f,
                onValueChange = { v -> if (duration > 0) position = v * duration },
                onValueChangeFinished = {
                    if (duration > 0 && mpvReady)
                        MPVLib.command(arrayOf("seek", position.toString(), "absolute"))
                },
                colors = SliderDefaults.colors(thumbColor = Color.White,
                    activeTrackColor = Brand.Orange, inactiveTrackColor = Color(0xFF475569)))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(fmtTime(position), color = Color(0xFFCBD5E1), fontSize = 13.sp)
                Text(fmtTime(duration), color = Color(0xFFCBD5E1), fontSize = 13.sp)
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically) {
                PlayerRoundBtn(Icons.Filled.Replay10) {
                    if (mpvReady) MPVLib.command(arrayOf("seek", "-10", "relative"))
                }
                Spacer(Modifier.width(24.dp))
                Box(Modifier.size(72.dp).clip(CircleShape).background(Brand.Orange)
                    .clickable { if (mpvReady) MPVLib.setPropertyBoolean("pause", playing) },
                    contentAlignment = Alignment.Center) {
                    Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        if (playing) "Pause" else "Play", tint = Color.White,
                        modifier = Modifier.size(38.dp))
                }
                Spacer(Modifier.width(24.dp))
                PlayerRoundBtn(Icons.Filled.Forward10) {
                    if (mpvReady) MPVLib.command(arrayOf("seek", "10", "relative"))
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PlayerChip("Speed ${speed}x", Modifier.weight(1f)) {
                    speed = when (speed) { 1.0 -> 1.25; 1.25 -> 1.5; 1.5 -> 2.0; 2.0 -> 0.5; else -> 1.0 }
                    if (mpvReady) MPVLib.setPropertyDouble("speed", speed)
                }
                PlayerChip("Subtitles", Modifier.weight(1f)) {
                    if (mpvReady) MPVLib.command(arrayOf("cycle", "sub"))
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PlayerChip("Audio", Modifier.weight(1f)) {
                    if (mpvReady) MPVLib.command(arrayOf("cycle", "audio"))
                }
                PlayerChip("Rotate", Modifier.weight(1f)) {
                    rotated = !rotated
                    if (mpvReady) MPVLib.setPropertyInt("video-rotate", if (rotated) 90 else 0)
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun PlayerRoundBtn(icon: androidx.compose.ui.graphics.vector.ImageVector, onClick: () -> Unit) {
    Box(Modifier.size(56.dp).clip(CircleShape).background(Color(0xFF1E293B))
        .clickable { onClick() }, contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = Color.White, modifier = Modifier.size(28.dp))
    }
}

@Composable
private fun PlayerChip(label: String, modifier: Modifier, onClick: () -> Unit) {
    Box(modifier.clip(RoundedCornerShape(14.dp)).background(Color(0xFF1E293B))
        .clickable { onClick() }.padding(vertical = 14.dp), contentAlignment = Alignment.Center) {
        Text(label, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
    }
}

fun fmtTime(sec: Double): String {
    if (sec.isNaN() || sec < 0) return "0:00"
    val s = sec.toInt()
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
           else "%d:%02d".format(s / 60, s % 60)
}
