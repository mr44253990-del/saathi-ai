package com.saathi.ai

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import com.saathi.ai.access.JimiAccessibilityService
import com.saathi.ai.bubble.BubbleService
import com.saathi.ai.capture.CameraController
import com.saathi.ai.capture.LiveSessionService
import com.saathi.ai.data.ChatStore
import com.saathi.ai.data.MemoryStore
import com.saathi.ai.data.SecurePrefs
import com.saathi.ai.hotword.HotwordService
import com.saathi.ai.live.Phase
import com.saathi.ai.live.SessionHub
import com.saathi.ai.ui.FilesScreen
import com.saathi.ai.ui.HomeScreen
import com.saathi.ai.ui.HubScreen
import com.saathi.ai.ui.MemoryScreen

import com.saathi.ai.ui.PermissionsScreen
import com.saathi.ai.ui.SettingsScreen
import com.saathi.ai.ui.SplashScreen
import com.saathi.ai.ui.ThemePickerScreen
import com.saathi.ai.ui.theme.JimiThemes
import com.saathi.ai.ui.theme.SaathiTheme
import com.saathi.ai.ui.theme.resolveTheme
import kotlinx.coroutines.delay

class MainActivity : ComponentActivity() {

    private lateinit var prefs: SecurePrefs
    private var cameraController: CameraController? = null
    private var previewView: PreviewView? = null

    // Compose state (not plain vars): Home's chips read these, so a toggle must
    // recompose immediately instead of waiting for the next onResume.
    private var accessibilityOn by mutableStateOf(false)
    private var bubbleOn by mutableStateOf(false)
    private var hotwordOn by mutableStateOf(false)

    /** True only while the user is leaving via minimize-to-bubble (see onPause). */
    private var isMinimizing = false

    /**
     * v5 Wave 4: a minimized wake (assistant / QS tile) asked for the bubble
     * dot instead of the full screen. Set from the "minimized" intent extra;
     * consumed in [onResume] so the dot is not auto-hidden the moment we
     * appear, and the delayed [minimizeToBubble] below does the actual move
     * to the background.
     */
    private var minimizedWake = false

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            LiveSessionService.startScreen(this, result.resultCode, result.data!!)
            SessionHub.update { it.copy(screenOn = true) }
        } else {
            SessionHub.update { it.copy(screenOn = false) }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        prefs = SecurePrefs(this)
        refreshSpecial()

        if (shouldWake(intent)) {
            wakeUp()
        }
        requestedScreen = intent?.getStringExtra("screen")
        // v5 Wave 4: minimized wake — the bubble dot, not the full screen.
        // The move itself happens after the first frame (see below), so the
        // bubble is up before the window animates away.
        if (intent?.getBooleanExtra("minimized", false) == true) {
            minimizedWake = true
            window.decorView.postDelayed({ minimizeToBubble(minimized = true) }, 150)
        }

        setContent {
            var themeSpec by remember { mutableStateOf(resolveTheme(prefs.themeId, prefs.accentOverride)) }
            SaathiTheme(spec = themeSpec) {
                JimiApp(
                    initialScreen = requestedScreen.also { requestedScreen = null },
                    prefs = prefs,
                    accessibilityOn = accessibilityOn,
                    bubbleOn = bubbleOn,
                    hotwordOn = hotwordOn,
                    onThemeChanged = { themeSpec = resolveTheme(it, prefs.accentOverride) },
                    onAccentChanged = { themeSpec = resolveTheme(prefs.themeId, it) },
                    onStartSession = { startSession() },
                    onEndSession = {
                        stopCamera()
                        LiveSessionService.stop(this)
                        SessionHub.update {
                            it.copy(phase = Phase.ENDED, cameraOn = false, screenOn = false)
                        }
                    },
                    onSetMic = { enabled ->
                        LiveSessionService.setMic(this, enabled)
                        SessionHub.update { it.copy(micOn = enabled) }
                    },
                    onSetCamera = { enabled -> if (enabled) startCamera() else stopCamera() },
                    onSwitchCamera = { startCamera(front = false) },
                    onSetScreen = { enabled ->
                        if (enabled) requestScreenCapture() else {
                            LiveSessionService.stopScreen(this)
                            SessionHub.update { it.copy(screenOn = false) }
                        }
                    },
                    onToggleBubble = {
                        if (Settings.canDrawOverlays(this)) {
                            if (bubbleOn) {
                                BubbleService.hide(this)
                                bubbleOn = false
                                prefs.bubbleEnabled = false
                            } else if (BubbleService.show(this)) {
                                bubbleOn = true
                                prefs.bubbleEnabled = true
                            } else {
                                Toast.makeText(this, "বাবল দেখানো যায়নি", Toast.LENGTH_LONG).show()
                            }
                        } else {
                            Toast.makeText(
                                this,
                                "বাবল দেখাতে Overlay অনুমতি দাও",
                                Toast.LENGTH_LONG
                            ).show()
                            openOverlaySettings()
                        }
                    },
                    onToggleHotword = {
                        if (hotwordOn) HotwordService.stop(this) else HotwordService.start(this)
                        hotwordOn = !hotwordOn
                        prefs.hotwordEnabled = hotwordOn
                    },
                    // v6 Wave 2 — minimize means the small bubble DOT, never the
                    // full screen and never the full bubble panel: a voice
                    // command ("মিনিমাইজ/ছোট করো/বাবলে যাও"), the header
                    // button or Back from home all go through
                    // minimizeToBubble(minimized = true) → BubbleService.show
                    // (minimized = true) + moveTaskToBack. Opening MainActivity
                    // full-screen from a minimize request was the old wrong
                    // route; it must not happen here.
                    onMinimize = { minimizeToBubble(minimized = true) },
                    onFinish = { finish() },
                    onSendText = { text -> LiveSessionService.sendText(this, text) },
                    getPreview = { previewView },
                    onRefreshSpecial = { refreshSpecial() }
                )
            }
        }
    }

    /** Invoked for the "Hey Jimi" notification tap / assist gesture / QS tile. */
    /**
     * One entry point for every "wake Jimi" path: hotword notification, digital
     * assistant gesture, Quick Settings tile, and the in-app button.
     * It starts the live session immediately (auto-connect) when the mic exists.
     */
    private fun wakeUp() {
        SessionHub.update { it.copy(phase = Phase.CONNECTING, error = null) }
        if (hasMic()) {
            LiveSessionService.start(this)
        } else {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 900)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (shouldWake(intent)) {
            wakeUp()
        }
        // v5 Wave 4: minimized wake while the app is already alive — same
        // dot-then-background path as the cold start in onCreate.
        if (intent.getBooleanExtra("minimized", false)) {
            minimizedWake = true
            window.decorView.postDelayed({ minimizeToBubble(minimized = true) }, 150)
        }
    }

    /**
     * Every way the user can summon Jimi, in one place.
     *
     * The bug this fixes: the digital-assistant session used to send an extra named
     * "wake" while this activity only looked for the hotword extra, so holding the
     * home button opened Jimi *without starting it*. Now the hotword, the assistant
     * session, the ASSIST / VOICE_COMMAND intents and the Quick Settings tile all
     * funnel through here and auto-connect.
     */
    /** Set from the task-runner notification so the app opens straight on that page. */
    private var requestedScreen: String? = null

    private fun shouldWake(intent: Intent?): Boolean {
        if (intent == null) return false
        if (intent.getBooleanExtra(HotwordService.EXTRA_WAKE, false)) return true
        if (intent.getBooleanExtra("wake", false)) return true
        if (intent.getBooleanExtra("forceStart", false)) return true
        return when (intent.action) {
            Intent.ACTION_ASSIST,
            Intent.ACTION_VOICE_COMMAND,
            "android.intent.action.VOICE_ASSIST" -> true
            else -> false
        }
    }

    override fun onResume() {
        super.onResume()
        // The minimize path has done its job once we are back in front.
        isMinimizing = false
        refreshSpecial()
        // v5 Wave 4: a minimized wake is about to show the bubble dot — do
        // NOT auto-hide it here, or the dot would vanish the moment it appears.
        // Otherwise the app is in front of the user, so the floating bubble
        // steps aside.
        if (minimizedWake) {
            minimizedWake = false
        } else if (bubbleOn) com.saathi.ai.bubble.BubbleService.autoHide(this)
        if (prefs.hotwordEnabled && !hotwordOn && hasMic()) {
            HotwordService.start(this)
            hotwordOn = true
        }
    }

    private fun refreshSpecial() {
        accessibilityOn = JimiAccessibilityService.isEnabled()
        bubbleOn = Settings.canDrawOverlays(this) && prefs.bubbleEnabled
        hotwordOn = prefs.hotwordEnabled && hasMic()
    }

    private fun startSession() {
        if (!hasMic()) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 900)
            return
        }
        SessionHub.update { it.copy(phase = Phase.CONNECTING, model = prefs.model, error = null) }
        LiveSessionService.start(this)
    }

    private fun hasMic(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    // v5 Wave 4: [minimized] shows the bubble as a small dot (minimized wake)
    // instead of the full panel.
    private fun minimizeToBubble(minimized: Boolean = false) {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(
                this,
                "বাবল দেখাতে Overlay অনুমতি দাও",
                Toast.LENGTH_LONG
            ).show()
            openOverlaySettings()
            return
        }
        prefs.bubbleEnabled = true
        // If the bubble cannot be shown, stay in the app and say so — never drop
        // to the background with no bubble (the old silent failure).
        if (!BubbleService.show(this, minimized = minimized)) {
            Toast.makeText(this, "বাবল দেখানো যায়নি", Toast.LENGTH_LONG).show()
            return
        }
        bubbleOn = true
        isMinimizing = true
        // a little delay so the bubble appears before the window animates away
        window.decorView.postDelayed({ moveTaskToBack(true) }, 120)
    }

    private fun openOverlaySettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    private fun startCamera(front: Boolean = true) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 901)
            return
        }
        stopCamera()

        val pv = PreviewView(this).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        previewView = pv

        val controller = CameraController(this, this)
        controller.onFrame = { jpeg -> SessionHub.sendCameraFrame(jpeg) }
        cameraController = controller
        controller.start(front = front, onError = {
            SessionHub.update { st -> st.copy(cameraOn = false) }
        })
        SessionHub.update { it.copy(cameraOn = true) }
    }

    private fun stopCamera() {
        cameraController?.stop()
        cameraController = null
        previewView = null
        SessionHub.update { it.copy(cameraOn = false) }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val granted = grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        when (requestCode) {
            900 -> if (granted) startSession()
            901 -> if (granted) startCamera()
        }
    }

    private fun requestScreenCapture() {
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val base = manager.createScreenCaptureIntent()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val custom = runCatching {
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
            }.getOrNull()
            screenCaptureLauncher.launch(custom ?: base)
            return
        }
        screenCaptureLauncher.launch(base)
    }

    override fun onPause() {
        super.onPause()
        // Leaving the app: the bubble comes back so background work stays visible —
        // but only on the real minimize path. A permission sheet or system prompt
        // also pauses the activity, and must NOT summon the bubble (flicker).
        if (isMinimizing && bubbleOn && prefs.bubbleEnabled) {
            com.saathi.ai.bubble.BubbleService.autoShow(this)
        }
    }

    override fun onDestroy() {
        stopCamera()
        super.onDestroy()
    }
}

@Composable
private fun JimiApp(
    prefs: SecurePrefs,
    accessibilityOn: Boolean,
    bubbleOn: Boolean,
    hotwordOn: Boolean,
    initialScreen: String? = null,
    onThemeChanged: (String) -> Unit,
    onAccentChanged: (Int) -> Unit = {},
    onStartSession: () -> Unit,
    onEndSession: () -> Unit,
    onSetMic: (Boolean) -> Unit,
    onSetCamera: (Boolean) -> Unit,
    onSwitchCamera: () -> Unit,
    onSetScreen: (Boolean) -> Unit,
    onToggleBubble: () -> Unit,
    onToggleHotword: () -> Unit,
    onMinimize: () -> Unit,
    onFinish: () -> Unit = {},
    onSendText: (String) -> Unit,
    getPreview: () -> PreviewView?,
    onRefreshSpecial: () -> Unit
) {
    val context = LocalContext.current

    // Backstack navigation (replaces the old one-level `returnTo`): every screen
    // change pushes, Back pops. The initial flow (splash/permissions) is replaced
    // in place, never pushed, so Back from home never lands on the splash.
    // A deep link lands on [home, initialScreen] so Back returns to home.
    val backstack = remember {
        mutableStateListOf<String>().apply {
            if (initialScreen != null && prefs.onboardingDone && initialScreen != "home") {
                add("home")
                add(initialScreen)
            } else if (initialScreen == "home" && prefs.onboardingDone) {
                add("home")
            } else {
                add("splash")
            }
        }
    }
    val screen = backstack.last()
    fun navigateTo(dest: String) {
        if (backstack.lastOrNull() != dest) backstack.add(dest)
    }
    fun replaceScreen(dest: String) {
        if (backstack.isNotEmpty()) backstack[backstack.lastIndex] = dest
        else backstack.add(dest)
    }
    fun goHome() {
        backstack.clear()
        backstack.add("home")
    }
    fun goBack(): Boolean {
        if (backstack.size > 1) {
            backstack.removeAt(backstack.lastIndex)
            return true
        }
        return false
    }
    // Home's text-input panel is hoisted here so the single root BackHandler can
    // close it before touching the backstack.
    var homeTextOpen by remember { mutableStateOf(false) }
    var configured by remember { mutableStateOf(prefs.isConfigured) }
    val state by SessionHub.state.collectAsState()

    // One root BackHandler (Android 16: onBackPressed override no longer works):
    // close the open panel → pop the backstack → home minimizes to the bubble →
    // only then leave the app.
    BackHandler {
        when {
            homeTextOpen -> homeTextOpen = false
            backstack.size > 1 -> backstack.removeAt(backstack.lastIndex)
            backstack.lastOrNull() == "home" -> onMinimize()
            else -> onFinish()
        }
    }

    // v3 bring-up: these must exist before the user asks for anything, so a task
    // survives a restart, errors are on record and the browser can be killed.
    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { com.saathi.ai.access.ShizukuBridge.attach(context) }
            runCatching { com.saathi.ai.core.ErrorCenter.load(context) }
            runCatching { com.saathi.ai.task.TaskEngine.init(context) }
            runCatching { com.saathi.ai.web.WebBrowser.registerKillSwitch() }
        }
    }

    LaunchedEffect(Unit) {
        delay(1400)
        if (!SessionHub.isServiceRunning) {
            SessionHub.update {
                if (it.phase == Phase.CONNECTING || it.phase == Phase.LISTENING ||
                    it.phase == Phase.SPEAKING || it.phase == Phase.THINKING
                ) {
                    it.copy(phase = Phase.IDLE, micOn = false, cameraOn = false)
                } else it
            }
        }
    }

    AnimatedContent(
        targetState = screen,
        transitionSpec = { fadeIn(tween(320)) togetherWith fadeOut(tween(220)) },
        label = "screen"
    ) { current ->
        when (current) {
            "splash" -> SplashScreen(onFinished = {
                replaceScreen(if (!prefs.onboardingDone) "permissions" else "home")
                onRefreshSpecial()
            })

            "permissions" -> PermissionsScreen(onDone = {
                prefs.onboardingDone = true
                onRefreshSpecial()
                replaceScreen("home")
            })

            "draw" -> com.saathi.ai.create.DrawingScreen(
                onBack = { goBack() },
                onShare = { bmp ->
                    runCatching {
                        val dir = java.io.File(context.cacheDir, "art")
                        dir.mkdirs()
                        val f = java.io.File(dir, "jimi-art-" + System.currentTimeMillis() + ".png")
                        f.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 96, it) }
                        com.saathi.ai.access.SmartTools(context).shareImage("file://" + f.absolutePath)
                    }
                }
            )

            "hub" -> HubScreen(
                accessibilityHealthy = accessibilityOn,
                orbIntensity = prefs.orbIntensity,
                onOpenMemory = { navigateTo("memory") },
                onOpenThemes = { navigateTo("themes") },
                onOpenDraw = { navigateTo("draw") },
                onOpenFiles = { navigateTo("files") },
                onOpenTasks = { navigateTo("tasks") },
                onOpenControl = { navigateTo("control") },
                onBack = { goBack() }
            )

            // The background worker's notification deep-links straight here.
            "tasks" -> com.saathi.ai.ui.TaskScreen(onBack = { goBack() })

            "control" -> com.saathi.ai.ui.ControlCenterScreen(onBack = { goBack() })

            "files" -> FilesScreen(onBack = { goBack() })

            "memory" -> MemoryScreen(
                memory = com.saathi.ai.data.MemoryStore(context),
                chats = com.saathi.ai.data.ChatStore(context),
                onBack = { goBack() }
            )

            "themes" -> ThemePickerScreen(
                current = prefs.themeId,
                onPick = {
                    prefs.themeId = it
                    onThemeChanged(it)
                },
                onBack = { goBack() }
            )

            "settings" -> SettingsScreen(
                prefs = prefs,
                onBack = {
                    configured = prefs.isConfigured
                    goBack()
                },
                onSaved = { configured = prefs.isConfigured },
                onOpenThemes = { navigateTo("themes") },
                onThemeChanged = onThemeChanged,
                onAccentChanged = onAccentChanged
            )

            else -> HomeScreen(
                state = state,
                configured = configured,
                hasMicPermission = ContextCompat.checkSelfPermission(
                    context, Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED,
                accessibilityOn = accessibilityOn,
                bubbleOn = bubbleOn,
                hotwordOn = hotwordOn,
                orbIntensity = prefs.orbIntensity,
                textOpen = homeTextOpen,
                onTextOpenChange = { homeTextOpen = it },
                cameraPreviewView = getPreview(),
                onStart = onStartSession,
                onEnd = onEndSession,
                onToggleMic = { onSetMic(!state.micOn) },
                onToggleCamera = { onSetCamera(!state.cameraOn) },
                onSwitchCamera = onSwitchCamera,
                onToggleScreen = { onSetScreen(!state.screenOn) },
                onToggleBubble = onToggleBubble,
                onToggleHotword = onToggleHotword,
                onSendText = onSendText,
                onOpenSettings = { navigateTo("settings") },
                onOpenMemory = { navigateTo("memory") },
                onOpenDraw = { navigateTo("draw") },
                onOpenHub = { navigateTo("hub") },
                onOpenTasks = { navigateTo("tasks") },
                onNewChat = {
                    com.saathi.ai.data.ChatStore(context).newChat()
                    SessionHub.update { it.copy(userText = "", modelText = "", lastTool = "", bubbleMsg = "", error = null) }
                },
                onMinimize = onMinimize
            )
        }
    }
}
