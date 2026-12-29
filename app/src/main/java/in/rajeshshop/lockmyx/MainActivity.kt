package `in`.rajeshshop.lockmyx

import android.app.Application
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File
import kotlin.math.sqrt

class LockMyXApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppLog.init(this)
        AppLog.log("app", "LockMyX v1.5 started")
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            AppLog.error("crash", "Uncaught on ${thread.name}", e)
            prev?.uncaughtException(thread, e)
        }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // no screenshots / recents preview of the vault
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val prefs = Prefs(this)
        // folder settings mirror (theme etc.) before first composition
        try { VaultFolder.applySettings(this) } catch (_: Throwable) { }
        val real = VaultStore(this, "vault")
        val fake = VaultStore(this, "fake")
        setContent {
            var themeTick by remember { mutableStateOf(0) }
            val dark = remember(themeTick) {
                if (prefs.followSystemTheme) null else prefs.darkMode
            }
            LockMyXTheme(dark = dark ?: androidx.compose.foundation.isSystemInDarkTheme()) {
                Surface(Modifier.fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)) {
                    AppRoot(real, fake, prefs, onThemeChanged = { themeTick++; Unit })
                }
            }
        }
    }
}

private sealed interface Route {
    data object Folder : Route
    data object Setup : Route
    data object Unlock : Route
    data class Home(val store: VaultStore) : Route
}

/** .LockMyX first (v1.4): existing hidden vault auto-detected -> PIN
 *  unlock. No permission / migration pending / damaged manifest -> gate.
 *  Empty skeleton -> create PIN. */
private fun startRoute(ctx: android.content.Context, real: VaultStore): Route =
    when (VaultFolder.currentState(ctx)) {
        VaultFolder.FolderState.EXISTING_VAULT -> Route.Unlock
        VaultFolder.FolderState.SKELETON ->
            if (VaultFolder.legacyExists(ctx) && !VaultFolder.migratedFromInternal(ctx))
                Route.Folder else Route.Setup
        VaultFolder.FolderState.EMPTY -> Route.Folder
        else -> Route.Folder
    }.also { if (it == Route.Unlock || it == Route.Setup) VaultFolder.applySettings(ctx) }

@Composable
fun AppRoot(real: VaultStore, fake: VaultStore, prefs: Prefs, onThemeChanged: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var route by remember { mutableStateOf<Route>(startRoute(ctx, real)) }
    var tab by remember { mutableStateOf(0) }
    var refreshKey by remember { mutableStateOf(0) }
    var openItem by remember { mutableStateOf<VaultItem?>(null) }
    var slideshow by remember { mutableStateOf<List<VaultItem>?>(null) }
    var pinFlow by remember { mutableStateOf<String?>(null) } // "change" | "fake"
    var confirmLock by remember { mutableStateOf(false) }
    var updateInfo by remember { mutableStateOf<Updater.Info?>(null) }
    LaunchedEffect(Unit) {
        updateInfo = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            Updater.check(ctx)
        }
    }
    val refresh: () -> Unit = { refreshKey++ }

    fun lockNow() {
        real.lock(); fake.lock()
        // wipe any decrypted temp/share files
        listOf(File(ctx.cacheDir, "play"), File(ctx.cacheDir, "share")).forEach { dir ->
            dir.listFiles()?.forEach { Crypto.shred(it) }
        }
        openItem = null; slideshow = null; pinFlow = null; tab = 0
        route = startRoute(ctx, real)
    }

    // auto-lock when the app leaves the foreground
    val owner = LocalLifecycleOwner.current
    var backgroundedAt by remember { mutableStateOf(0L) }
    DisposableEffect(owner, route) {
        val obs = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> backgroundedAt = System.currentTimeMillis()
                Lifecycle.Event.ON_START -> {
                    // Returning from the system file picker is not "leaving the
                    // app" — auto-locking here killed import (vault locked and
                    // the import coroutine was cancelled with the Home screen).
                    if (PickerGuard.active) { PickerGuard.end(); backgroundedAt = 0; return@LifecycleEventObserver }
                    if (route is Route.Home && backgroundedAt > 0 &&
                        System.currentTimeMillis() - backgroundedAt >=
                        prefs.autoLockSec * 1000L) lockNow()
                    backgroundedAt = 0
                }
                else -> { }
            }
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }

    // flip (face-down) / shake to lock
    DisposableEffect(route, prefs.flipShakeLock) {
        if (route !is Route.Home || !prefs.flipShakeLock) {
            onDispose { }
        } else {
        val sm = ctx.getSystemService(android.content.Context.SENSOR_SERVICE) as SensorManager
        val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        var lastShake = 0L
        val listener = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val (x, y, z) = Triple(e.values[0], e.values[1], e.values[2])
                if (z < -8.5f) { lockNow(); return } // face down
                val g = sqrt(x * x + y * y + z * z)
                val now = System.currentTimeMillis()
                if (g > 28f && now - lastShake > 800) { lastShake = now; lockNow() }
            }
            override fun onAccuracyChanged(s: Sensor?, a: Int) { }
        }
        if (accel != null) sm.registerListener(listener, accel, SensorManager.SENSOR_DELAY_UI)
        onDispose { sm.unregisterListener(listener) }
        }
    }

    ForceUpdateDialog(updateInfo)
    when (val r = route) {
        is Route.Folder -> FolderGateScreen(onReady = {
            route = startRoute(ctx, real); onThemeChanged(); refresh()
        })
        is Route.Setup -> PinSetupScreen(
            title = "Create PIN",
            subtitle = "Any number of digits — longer is safer.\nThis PIN encrypts your vault. There is no recovery.",
            onDone = { pin ->
                try {
                    real.setup(pin)
                    route = Route.Home(real); refresh()
                } catch (t: Throwable) {
                    AppLog.error("vault", "setup failed", t)
                    toast(ctx, "Could not create vault in .LockMyX: ${t.message}")
                }
            })
        is Route.Unlock -> UnlockScreen(real, fake, prefs) { store ->
            tab = 0; route = Route.Home(store); refresh()
        }
        is Route.Home -> {
            val store = r.store
            when {
                pinFlow == "change" -> {
                    BackHandler { pinFlow = null }
                    PinSetupScreen("New PIN", "Any number of digits — longer is safer.",
                        onDone = { pin ->
                            try {
                                store.changePin(pin); pinFlow = null
                                toast(ctx, "PIN changed")
                            } catch (t: Throwable) {
                                AppLog.error("vault", "change PIN failed", t)
                                toast(ctx, "PIN change failed, old PIN still works: ${t.message}")
                            }
                        }, onCancel = { pinFlow = null })
                }
                pinFlow == "fakeOld" -> {
                    BackHandler { pinFlow = null }
                    var err by remember { mutableStateOf<String?>(null) }
                    Column {
                        PinSetupScreen("Current fake PIN",
                            "Enter the current fake PIN to change it." +
                            (err?.let { "\n$it" } ?: ""),
                            onDone = { pin ->
                                if (fake.unlock(pin)) pinFlow = "fake"
                                else err = "Wrong fake PIN"
                            }, onCancel = { pinFlow = null }, confirm = false)
                    }
                }
                pinFlow == "fake" -> {
                    BackHandler { pinFlow = null }
                    PinSetupScreen("Fake vault PIN",
                        "This PIN opens a separate decoy vault.\nIt must be different from your real PIN.",
                        onDone = { pin ->
                            // refuse a fake PIN that also opens the real vault
                            val probe = VaultStore(ctx, "vault")
                            if (probe.unlock(pin)) {
                                probe.lock()
                                toast(ctx, "Fake PIN must differ from your real PIN")
                            } else {
                                if (!fake.isUnlocked) fake.setup(pin) else fake.changePin(pin)
                                fake.lock()
                                toast(ctx, "Fake vault ready")
                            }
                            pinFlow = null; refresh()
                        }, onCancel = { pinFlow = null })
                }
                slideshow != null -> {
                    BackHandler { slideshow = null }
                    SlideshowScreen(store, slideshow!!) { slideshow = null }
                }
                openItem != null -> {
                    val item = openItem!!
                    BackHandler { openItem = null }
                    when (item.kind) {
                        Kind.PHOTO -> PhotoViewerScreen(store,
                            store.items.filter { it.kind == Kind.PHOTO }
                                .let { sortedItems(store, it) },
                            item.id, onBack = { openItem = null }, refresh = refresh)
                        Kind.VIDEO, Kind.AUDIO -> MpvPlayerScreen(store,
                            sortedItems(store, store.items.filter { it.kind == item.kind }),
                            item.id) { openItem = null }
                        Kind.DOC, Kind.NOTE -> DocViewerScreen(store, item,
                            onBack = { openItem = null }, refresh = refresh)
                    }
                }
                else -> {
                    // Back: other tabs go to Vault tab; only Vault (home) back
                    // asks to lock. Player/viewer/album/settings handle their
                    // own back above/inside, so back never exits mid-vault.
                    BackHandler {
                        if (tab != 0) tab = 0 else confirmLock = true
                    }
                    if (confirmLock) AlertDialog(
                        onDismissRequest = { confirmLock = false },
                        title = { Text("Lock vault?") },
                        text = { Text("The vault will lock and need your PIN again.") },
                        confirmButton = { TextButton(onClick = {
                            confirmLock = false; lockNow()
                        }) { Text("Lock") } },
                        dismissButton = { TextButton(onClick = { confirmLock = false }) {
                            Text("Cancel") } })
                    Column(Modifier.fillMaxSize()) {
                    Box(Modifier.weight(1f)) {
                        when (tab) {
                            0 -> VaultScreen(store, refreshKey,
                                onOpen = { openItem = it },
                                onSlideshow = { slideshow = it }, refresh = refresh)
                            1 -> AlbumsScreen(store, refreshKey,
                                onOpen = { openItem = it }, refresh = refresh)
                            2 -> PrivateCameraScreen(store, refresh)
                            else -> SettingsScreen(store, fake, prefs,
                                onChangePin = { pinFlow = "change" },
                                onFakeSetup = { pinFlow = if (fake.isSetup) "fakeOld" else "fake" },
                                onLockNow = { lockNow() },
                                onThemeChanged = onThemeChanged,
                                onRestored = { lockNow() })
                        }
                    }
                    BottomNav(tab) { tab = it }
                    }
                }
            }
        }
    }
}
