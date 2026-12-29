package `in`.rajeshshop.lockmyx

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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Inbuilt mpv player (libmpv + FFmpeg) for video AND audio inside the vault.
 * The file is decrypted to a private cache temp file, played, then shredded.
 * No separate audio player — audio uses this same screen with a music tile.
 */
@Composable
fun MpvPlayerScreen(store: VaultStore, item: VaultItem, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var tempFile by remember { mutableStateOf<File?>(null) }
    var mpv by remember { mutableStateOf<MPVLib?>(null) }
    var playing by remember { mutableStateOf(false) }
    var position by remember { mutableStateOf(0.0) }
    var duration by remember { mutableStateOf(0.0) }
    var speed by remember { mutableStateOf(1.0) }
    var rotated by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var surfaceReady by remember { mutableStateOf(false) }
    var loaded by remember { mutableStateOf(false) }
    val isAudio = item.kind == Kind.AUDIO

    LaunchedEffect(item.id) {
        try {
            val f = withContext(Dispatchers.IO) { store.decryptToTemp(item) }
            tempFile = f
            val player = MPVLib.create(ctx) ?: throw IllegalStateException("mpv init failed")
            player.setOptionString("vo", if (isAudio) "null" else "gpu")
            player.setOptionString("hwdec", "mediacodec-copy")
            player.setOptionString("ao", "audiotrack")
            player.setOptionString("force-window", "no")
            player.init()
            player.observeProperty("time-pos", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
            player.observeProperty("duration", MPVLib.MpvFormat.MPV_FORMAT_DOUBLE)
            player.observeProperty("pause", MPVLib.MpvFormat.MPV_FORMAT_FLAG)
            player.addObserver(object : MPVLib.EventObserver {
                override fun eventProperty(name: String, value: Double) {
                    when (name) {
                        "time-pos" -> position = value
                        "duration" -> duration = value
                    }
                }
                override fun eventProperty(name: String, value: Boolean) {
                    if (name == "pause") playing = !value
                }
            })
            mpv = player
            if (isAudio) {
                player.command(arrayOf("loadfile", f.absolutePath)); loaded = true
            }
            playing = true
        } catch (e: Exception) {
            error = "Could not play: ${e.message}"
        }
    }

    LaunchedEffect(mpv, tempFile, surfaceReady) {
        val p = mpv; val f = tempFile
        if (p != null && f != null && surfaceReady && !loaded) {
            p.command(arrayOf("loadfile", f.absolutePath)); loaded = true
        }
    }

    DisposableEffect(item.id) {
        onDispose {
            try { mpv?.command(arrayOf("stop")) } catch (_: Exception) { }
            try { mpv?.destroy() } catch (_: Exception) { }
            tempFile?.let { Crypto.shred(it) }
        }
    }

    // keep position fresh even if property events are sparse
    LaunchedEffect(mpv) {
        while (true) {
            delay(500)
            mpv?.let {
                it.getPropertyDouble("time-pos")?.let { p -> position = p }
                it.getPropertyDouble("duration")?.let { d -> if (d > 0) duration = d }
                it.getPropertyBoolean("pause")?.let { p -> playing = !p }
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
                                mpv?.attachSurface(h.surface)
                                surfaceReady = true
                            }
                            override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, ht: Int) {
                                mpv?.setPropertyString("android-surface-size", "${w}x$ht")
                            }
                            override fun surfaceDestroyed(h: SurfaceHolder) {
                                surfaceReady = false
                                mpv?.detachSurface()
                            }
                        })
                    }
                }, modifier = Modifier.fillMaxSize())
                if (!playing) {
                    Box(Modifier.size(84.dp).clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.45f))
                        .clickable { mpv?.setPropertyBoolean("pause", false) },
                        contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.PlayArrow, "Play", tint = Color.White,
                            modifier = Modifier.size(48.dp))
                    }
                }
            }
            error?.let { Text(it, color = Color(0xFFFCA5A5), modifier = Modifier.padding(20.dp)) }
        }

        Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp)) {
            Slider(
                value = if (duration > 0) (position / duration).toFloat().coerceIn(0f, 1f) else 0f,
                onValueChange = { v ->
                    if (duration > 0) {
                        position = v * duration
                        mpv?.command(arrayOf("seek", (v * duration).toString(), "absolute"))
                    }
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
                    mpv?.command(arrayOf("seek", "-10", "relative"))
                }
                Spacer(Modifier.width(24.dp))
                Box(Modifier.size(72.dp).clip(CircleShape).background(Brand.Orange)
                    .clickable { mpv?.setPropertyBoolean("pause", playing) },
                    contentAlignment = Alignment.Center) {
                    Icon(if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        if (playing) "Pause" else "Play", tint = Color.White,
                        modifier = Modifier.size(38.dp))
                }
                Spacer(Modifier.width(24.dp))
                PlayerRoundBtn(Icons.Filled.Forward10) {
                    mpv?.command(arrayOf("seek", "10", "relative"))
                }
            }
            Spacer(Modifier.height(14.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PlayerChip("Speed ${speed}x", Modifier.weight(1f)) {
                    speed = when (speed) { 1.0 -> 1.25; 1.25 -> 1.5; 1.5 -> 2.0; 2.0 -> 0.5; else -> 1.0 }
                    mpv?.setPropertyDouble("speed", speed)
                }
                PlayerChip("Subtitles", Modifier.weight(1f)) {
                    mpv?.command(arrayOf("cycle", "sub"))
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PlayerChip("Audio", Modifier.weight(1f)) {
                    mpv?.command(arrayOf("cycle", "audio"))
                }
                PlayerChip("Rotate", Modifier.weight(1f)) {
                    rotated = !rotated
                    mpv?.setPropertyInt("video-rotate", if (rotated) 90 else 0)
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
