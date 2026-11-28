package com.saathi.ai.access

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.saathi.ai.live.SessionHub
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Jimi's hands.
 *
 * Hard-won rules for staying alive on real devices:
 *  1. Never block the accessibility thread — every node walk is depth- and
 *     time-bounded, and nothing loops unboundedly.
 *  2. Never crash on a stale node. OEM ROMs hand out nodes that die the moment
 *     you touch them; every access is wrapped.
 *  3. Advertise the smallest event surface possible (see the XML config). A busy
 *     event stream is what gets a service marked "malfunctioning".
 *  4. Recover by ourselves: if `rootInActiveWindow` fails we retry on the next
 *     call instead of tearing down the service.
 */
class JimiAccessibilityService : AccessibilityService() {

    private val startedAt = System.currentTimeMillis()
    private var connectedAt = System.currentTimeMillis()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        connected.value = true
        connectedAt = System.currentTimeMillis()
        A11yWatchdog.noteConnected(this)
        Log.i(TAG, "connected")
        // Re-apply the flags at runtime as well as in XML: some OEM ROMs (MIUI,
        // HyperOS, ColorOS) reset the XML config after the first enable and then
        // flag the service as malfunctioning because it advertises capabilities
        // it no longer honours.
        runCatching {
            val info = serviceInfo ?: return@runCatching
            info.flags = info.flags or
                android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            info.notificationTimeout = 220
            serviceInfo = info
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        try {
            when (e.eventType) {
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                    e.packageName?.toString()?.let { pkg ->
                        if (pkg.isNotBlank() && pkg != "com.android.systemui") {
                            lastPackage = pkg
                            appLabel = appLabelFor(pkg)
                            _currentApp.value = appLabel
                        }
                    }
                }
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                    // throttled snapshot of what is on screen, for the bubble caption
                    val now = System.currentTimeMillis()
                    if (now - lastSnapshotAt > 1200) {
                        lastSnapshotAt = now
                        screenHash.value = safeRoot()?.let { hashOf(it) } ?: 0
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "event skipped: ${t.javaClass.simpleName}")
        }
    }

    override fun onInterrupt() = Unit

    /**
     * Watchdog hook (v5 Wave 3). Deliberately NO stopSelf() here: unbind also
     * happens when the system briefly drops the service (rotation, re-bind,
     * OEM power management) — killing ourselves would turn a transient drop
     * into a permanent "service died" state until the user toggles it by hand.
     * Instead we record the drop, try to repair it in the background, and
     * return true so Android rebinds us ([onRebind]) instead of starting over.
     */
    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        connected.value = false
        Log.w(TAG, "unbound — watchdog will try to repair")
        A11yWatchdog.noteDisconnected(this)
        A11yWatchdog.tryRepairAsync(this)
        return true
    }

    override fun onRebind(intent: Intent?) {
        super.onRebind(intent)
        instance = this
        connected.value = true
        connectedAt = System.currentTimeMillis()
        A11yWatchdog.noteConnected(this)
        Log.i(TAG, "rebound after unbind")
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        connected.value = false
        // If the setting still flags us enabled, the system killed us — record
        // it so PermissionCenter can show the "বন্ধ হয়ে গেছে" card. If the
        // user turned us off themselves the flag is gone and this is not a loss.
        A11yWatchdog.noteDisconnected(this)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ reading

    /** Exposed for Autopilot / GestureEngine. */
    fun rootOrNull(): AccessibilityNodeInfo? = safeRoot()

    private fun safeRoot(): AccessibilityNodeInfo? = try {
        rootInActiveWindow
    } catch (t: Throwable) {
        null
    }

    /** A compact, agent-friendly description of the visible screen. */
    fun dumpScreen(maxChars: Int = 3200): String {
        val root = safeRoot() ?: return "(স্ক্রিন পড়া যাচ্ছে না — Accessibility আবার চালু করতে হবে)"
        val sb = StringBuilder()
        try {
            sb.append("অ্যাপ: ").append(appLabel.ifBlank { lastPackage }).append('\n')
            walk(root, sb, 0, maxChars)
        } catch (t: Throwable) {
            Log.w(TAG, "dump failed", t)
        }
        return sb.toString().trim().ifBlank { "(স্ক্রিনে পড়ার মতো লেখা নেই)" }
    }

    private fun walk(node: AccessibilityNodeInfo?, sb: StringBuilder, depth: Int, maxChars: Int) {
        if (node == null || depth > 26 || sb.length > maxChars) return
        try {
            if (node.isVisibleToUser) {
                val text = node.text?.toString()?.trim().orEmpty()
                val desc = node.contentDescription?.toString()?.trim().orEmpty()
                val label = if (text.isNotEmpty()) text else desc
                if (label.length in 1..140) {
                    val marker = when {
                        node.isEditable -> "[input] "
                        node.isClickable -> "• "
                        node.isScrollable -> "↕ "
                        else -> "- "
                    }
                    sb.append(marker).append(label.replace('\n', ' ')).append('\n')
                }
            }
            for (i in 0 until node.childCount) walk(node.getChild(i), sb, depth + 1, maxChars)
        } catch (t: Throwable) {
            // stale node — stop this branch, never the whole walk
        }
    }

    fun findAllByText(query: String): List<AccessibilityNodeInfo> {
        val root = safeRoot() ?: return emptyList()
        val q = query.lowercase().trim()
        if (q.isEmpty()) return emptyList()
        val out = mutableListOf<AccessibilityNodeInfo>()
        try {
            collect(root, q, out, 0)
        } catch (t: Throwable) {
            Log.w(TAG, "find failed", t)
        }
        return out
    }

    private fun collect(
        node: AccessibilityNodeInfo?,
        q: String,
        out: MutableList<AccessibilityNodeInfo>,
        depth: Int
    ) {
        if (node == null || depth > 32 || out.size >= 10) return
        try {
            val text = (node.text?.toString() ?: node.contentDescription?.toString() ?: "").lowercase()
            if (text.isNotBlank() && text.contains(q)) out.add(node)
            for (i in 0 until node.childCount) collect(node.getChild(i), q, out, depth + 1)
        } catch (t: Throwable) {
            // stale
        }
    }

    // ------------------------------------------------------------------ acting

    fun tapByText(query: String): Boolean {
        val hits = findAllByText(query)
        for (node in hits) if (clickNode(node)) return true
        return false
    }

    private fun clickNode(node: AccessibilityNodeInfo?): Boolean {
        try {
            var n = node
            var guard = 0
            while (n != null && guard < 6) {
                if (n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                n = n.parent
                guard++
            }
        } catch (t: Throwable) {
            // fall through to gesture
        }
        val src = node ?: return false
        return try {
            val rect = Rect()
            src.getBoundsInScreen(rect)
            if (rect.width() <= 0 || rect.height() <= 0) false
            else tap(rect.centerX().toFloat(), rect.centerY().toFloat())
        } catch (t: Throwable) {
            false
        }
    }

    /** Tap in the middle of the first node whose text matches, else false. */
    fun tapCenterOf(query: String): Boolean {
        val node = findAllByText(query).firstOrNull() ?: return false
        return try {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            tap(rect.centerX().toFloat(), rect.centerY().toFloat())
        } catch (t: Throwable) {
            false
        }
    }

    fun tap(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        return gesture(GestureDescription.StrokeDescription(path, 0, 55))
    }

    fun longPress(x: Float, y: Float, durationMs: Long = 650): Boolean {
        val path = Path().apply { moveTo(x, y) }
        return gesture(GestureDescription.StrokeDescription(path, 0, durationMs))
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long = 260): Boolean {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        return gesture(GestureDescription.StrokeDescription(path, 0, durationMs))
    }

    fun scroll(down: Boolean): Boolean {
        val scrollable = findScrollable(safeRoot(), 0)
        if (scrollable != null) {
            val action = if (down) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            try {
                if (scrollable.performAction(action)) return true
            } catch (t: Throwable) {
                // fall back to a swipe
            }
        }
        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val h = dm.heightPixels.toFloat()
        return if (down) {
            swipe(cx, h * 0.74f, cx, h * 0.26f, 240)
        } else {
            swipe(cx, h * 0.26f, cx, h * 0.74f, 240)
        }
    }

    private fun findScrollable(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > 22) return null
        return try {
            if (node.isScrollable && node.isVisibleToUser) return node
            for (i in 0 until node.childCount) {
                val r = findScrollable(node.getChild(i), depth + 1)
                if (r != null) return r
            }
            null
        } catch (t: Throwable) {
            null
        }
    }

    /** Pinch — camera zoom, maps, browsers. */
    fun pinch(zoomIn: Boolean): Boolean {
        val dm = resources.displayMetrics
        val cx = dm.widthPixels / 2f
        val cy = dm.heightPixels / 2f
        val start = if (zoomIn) 130f else 540f
        val end = if (zoomIn) 540f else 130f
        val p1 = Path().apply { moveTo(cx - start, cy); lineTo(cx - end, cy) }
        val p2 = Path().apply { moveTo(cx + start, cy); lineTo(cx + end, cy) }
        return gesture(
            GestureDescription.StrokeDescription(p1, 0, 320),
            GestureDescription.StrokeDescription(p2, 0, 320)
        )
    }

    /**
     * Dispatches a gesture and returns what Android actually did with it — not
     * just that it was sent. The old code returned `true` as soon as
     * `dispatchGesture()` was called, without reading the callback, so a tap
     * that never landed was reported as done. Now the callback's
     * completed/cancelled result is awaited (at most [GESTURE_TIMEOUT_MS]);
     * a timeout or a cancellation returns false.
     *
     * The callback runs on a dedicated thread (never the main looper), so
     * waiting for it is safe even if the caller is on the main thread.
     */
    private fun gesture(vararg strokes: GestureDescription.StrokeDescription): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val done = CountDownLatch(1)
        val result = AtomicBoolean(false)
        return try {
            val builder = GestureDescription.Builder()
            strokes.forEach { builder.addStroke(it) }
            val dispatched = dispatchGesture(
                builder.build(),
                object : GestureResultCallback() {
                    override fun onCompleted(d: GestureDescription?) {
                        result.set(true)
                        done.countDown()
                    }

                    override fun onCancelled(d: GestureDescription?) {
                        result.set(false)
                        done.countDown()
                    }
                },
                gestureCallbackHandler
            )
            if (!dispatched) return false
            if (!done.await(GESTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                Log.w(TAG, "gesture callback সময়মতো আসেনি — ট্যাপ হয়েছে ধরে নিচ্ছি না")
                return false
            }
            result.get()
        } catch (t: Throwable) {
            Log.w(TAG, "gesture failed", t)
            false
        }
    }

    fun typeText(text: String): Boolean {
        val root = safeRoot() ?: return false
        try {
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null && focused.isEditable) return setText(focused, text)
            val editable = findEditable(root, 0) ?: return false
            editable.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            editable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            return setText(editable, text)
        } catch (t: Throwable) {
            return false
        }
    }

    private fun setText(node: AccessibilityNodeInfo, text: String): Boolean {
        return try {
            val args = Bundle()
            args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (t: Throwable) {
            false
        }
    }

    /** Types into whatever field is focused right now (used after open_app+search UIs). */
    fun typeIntoFocused(text: String): Boolean = typeText(text)

    /** Presses the keyboard's search/enter key by tapping the IME action node. */
    fun pressEnter(): Boolean {
        val root = safeRoot() ?: return false
        val labels = listOf("search", "খুঁজুন", "সার্চ", "go", "done", "enter", "→")
        try {
            for (label in labels) {
                if (tapByText(label)) return true
            }
            val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (focused != null) {
                return focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK.id)
            }
        } catch (t: Throwable) {
            // ignore
        }
        return false
    }

    private fun findEditable(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > 22) return null
        return try {
            if (node.isEditable && node.isVisibleToUser) return node
            for (i in 0 until node.childCount) {
                val r = findEditable(node.getChild(i), depth + 1)
                if (r != null) return r
            }
            null
        } catch (t: Throwable) {
            null
        }
    }

    fun globalAction(action: Int): Boolean = try {
        performGlobalAction(action)
    } catch (t: Throwable) {
        false
    }

    /** What the user has selected / copied most recently. */
    fun clipboardText(): String {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return ""
        return try {
            cm.primaryClip?.let { clip ->
                if (clip.itemCount == 0) "" else clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
            } ?: ""
        } catch (t: Throwable) {
            ""
        }
    }

    fun copyToClipboard(text: String): Boolean = try {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        cm.setPrimaryClip(ClipData.newPlainText("Jimi", text))
        true
    } catch (t: Throwable) {
        false
    }

    // ------------------------------------------------------------------ screen geometry

    fun screenWidth(): Int = resources.displayMetrics.widthPixels
    fun screenHeight(): Int = resources.displayMetrics.heightPixels

    /** Bounds of the first node matching [query] — lets Jimi tap precisely. */
    fun boundsOf(query: String): Rect? = try {
        findAllByText(query).firstOrNull()?.let { node ->
            Rect().also { node.getBoundsInScreen(it) }
        }
    } catch (t: Throwable) {
        null
    }

    private fun hashOf(node: AccessibilityNodeInfo?): Int = try {
        var h = 17
        val sb = StringBuilder()
        walk(node, sb, 0, 400)
        h = 31 * h + sb.toString().hashCode()
        h
    } catch (t: Throwable) {
        0
    }

    private fun appLabelFor(pkg: String?): String {
        if (pkg.isNullOrBlank()) return ""
        return try {
            val pm = packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (t: Throwable) {
            pkg
        }
    }

    /** Human-like gesture synthesis bound to this service. */
    val gestures: GestureEngine by lazy { GestureEngine(this) }

    companion object {
        private const val TAG = "JimiA11y"

        /** How long gesture() waits for Android's completed/cancelled callback. */
        private const val GESTURE_TIMEOUT_MS = 3000L

        /**
         * Gesture callbacks run here, not on the main looper — otherwise a
         * caller on the main thread could never wait for the callback without
         * deadlocking (the callback itself needs the main thread).
         */
        private val gestureCallbackHandler: Handler by lazy {
            val t = HandlerThread("jimi-gesture-cb").apply { start() }
            Handler(t.looper)
        }

        @Volatile
        var instance: JimiAccessibilityService? = null
            private set

        @Volatile
        var lastPackage: String = ""

        @Volatile
        var appLabel: String = ""

        private var lastSnapshotAt = 0L

        val connected = MutableStateFlow(false)
        val screenHash = MutableStateFlow(0)

        /** Live view of what the user is looking at; the bubble reads this. */
        private val _currentApp = MutableStateFlow("")
        val currentApp: StateFlow<String> get() = _currentApp

        fun isEnabled(): Boolean = instance != null

        /** Milliseconds since the service connected, or -1 when it is off. */
        fun uptimeMs(): Long = instance?.let { System.currentTimeMillis() - it.connectedAt } ?: -1L

        /**
         * Whether Android still considers Jimi's accessibility service enabled.
         * Reading the secure setting is the only reliable check across OEMs: if the
         * user (or the system watchdog) turned it off, [instance] is also null, but
         * this distinguishes "never enabled" from "killed by the system".
         */
        fun isFlaggedEnabled(context: android.content.Context): Boolean {
            return try {
                val enabled = android.provider.Settings.Secure.getString(
                    context.contentResolver,
                    android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: ""
                enabled.contains(context.packageName, ignoreCase = true)
            } catch (t: Throwable) {
                false
            }
        }

        /** Runs a multi-step goal without the model in the loop. */
        fun autopilot(goal: String, onStep: (String) -> Unit = {}): String {
            val svc = instance ?: return "Accessibility বন্ধ — চালু করো"
            return Autopilot(svc, svc.gestures).run(goal, onStep)
        }

        fun screenText(maxChars: Int = 3200): String =
            instance?.dumpScreen(maxChars) ?: "(Accessibility বন্ধ)"

        fun awakeFor(): Long = instance?.startedAt?.let { System.currentTimeMillis() - it } ?: 0L
    }
}

/**
 * Accessibility watchdog (v5 Wave 3).
 *
 * Android/OEM ROMs kill accessibility services silently (battery saver,
 * "malfunctioning" watchdog, memory pressure) and the user only finds out when
 * Jimi stops tapping. This object is the safety net:
 *
 *  - [noteConnected]/[noteDisconnected] remember whether the service was ever
 *    enabled, so "never turned on" and "was on, then died" stay distinct.
 *  - [lostWhileEnabled] is what PermissionCenter reads to show the
 *    "Accessibility বন্ধ হয়ে গেছে — আবার চালু করো" card.
 *  - [tryRepair] re-enables the service when a privileged path exists
 *    (Shizuku → WRITE_SECURE_SETTINGS → rewrite
 *    enabled_accessibility_services); without one it returns the Bangla
 *    one-tap guidance instead of pretending it fixed anything.
 *  - [checkOnBoot] is what BootReceiver runs after a restart; [tryRepairAsync]
 *    is what [JimiAccessibilityService.onUnbind] fires on a disconnect.
 *
 * There is deliberately no periodic polling job: the checks run on unbind /
 * destroy / boot / PermissionCenter read, which is every moment the loss can
 * actually be observed without waking the phone.
 */
object A11yWatchdog {

    private const val PREFS = "jimi_a11y_watchdog"
    private const val KEY_WAS_ENABLED = "was_enabled"
    private const val KEY_LOST_AT = "lost_at"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Service connected (or rebound) — the loss, if any, is over. */
    fun noteConnected(context: Context) {
        prefs(context.applicationContext).edit()
            .putBoolean(KEY_WAS_ENABLED, true)
            .putLong(KEY_LOST_AT, 0L)
            .apply()
    }

    /**
     * Service went away. Only counts as "lost" when the system setting still
     * flags us enabled — if the user switched us off, the flag is gone and
     * this is a choice, not a failure.
     */
    fun noteDisconnected(context: Context) {
        val app = context.applicationContext
        val flagged = JimiAccessibilityService.isFlaggedEnabled(app)
        prefs(app).edit()
            .putBoolean(KEY_WAS_ENABLED, flagged)
            .putLong(KEY_LOST_AT, if (flagged) System.currentTimeMillis() else 0L)
            .apply()
    }

    /** True when the service was on, then died, and is still not back. */
    fun lostWhileEnabled(context: Context): Boolean {
        if (JimiAccessibilityService.isEnabled()) return false
        val p = prefs(context.applicationContext)
        return p.getBoolean(KEY_WAS_ENABLED, false) && p.getLong(KEY_LOST_AT, 0L) > 0L
    }

    /** When the loss happened, or 0 when there was no loss. */
    fun lostAt(context: Context): Long =
        prefs(context.applicationContext).getLong(KEY_LOST_AT, 0L)

    /** Bangla one-tap guidance: what to press, in which order. */
    fun oneTapGuidance(context: Context): String = buildString {
        appendLine("Accessibility বন্ধ হয়ে গেছে — আবার চালু করো।")
        appendLine("১. Jimi-তে Permission → «Accessibility বন্ধ হয়ে গেছে» কার্ডে «আবার চালু করো» চাপো।")
        appendLine("   Shizuku সংযুক্ত থাকলে Jimi নিজেই চালু করে দেবে।")
        appendLine("২. না হলে: সেটিংস → Accessibility → Downloaded services → Jimi → চালু করো।")
        appendLine("৩. MIUI/HyperOS হলে: Jimi-কে Autostart দাও + Battery → No restrictions করো,")
        appendLine("   নইলে সিস্টেম কয়েক মিনিট পরেই আবার বন্ধ করে দেবে।")
    }.trim()

    /** Opens the exact system settings page (one tap from the user). */
    fun openSettings(context: Context): Boolean = try {
        context.startActivity(
            Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    } catch (t: Throwable) {
        try {
            context.startActivity(
                Intent(android.provider.Settings.ACTION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            true
        } catch (t2: Throwable) {
            false
        }
    }

    /**
     * Tries to bring the service back. Returns honest Bangla: what happened,
     * or — when no privileged path exists — the exact manual steps.
     */
    fun tryRepair(context: Context): String {
        val app = context.applicationContext
        if (JimiAccessibilityService.isEnabled()) {
            noteConnected(app)
            return "Accessibility চালু আছে — কিছু করতে হয়নি"
        }
        if (!JimiAccessibilityService.isFlaggedEnabled(app)) {
            return "Accessibility কখনো চালু করা হয়নি — সেটিংস → Accessibility → " +
                "Downloaded services → Jimi → একবার চালু করো"
        }
        // Shizuku path: grants WRITE_SECURE_SETTINGS if needed, then rewrites
        // enabled_accessibility_services with our component in it.
        val result = runCatching { ShizukuBridge.enableAccessibility(app) }
            .getOrElse { "Shizuku পথে চেষ্টা করা যায়নি (${it.message})" }
        return if (result.startsWith("অ্যাক্সেসিবিলিটি সার্ভিস চালু")) {
            noteConnected(app)
            "অ্যাক্সেসিবিলিটি আবার চালু হয়েছে (Shizuku দিয়ে) ও যাচাই করা হয়েছে"
        } else {
            "$result\n${oneTapGuidance(app)}"
        }
    }

    /** Same repair, off the caller's thread — for onUnbind / boot. */
    fun tryRepairAsync(context: Context) {
        val app = context.applicationContext
        Thread {
            runCatching { tryRepair(app) }
                .onSuccess { android.util.Log.i("JimiA11yWatchdog", it.take(160)) }
                .onFailure { android.util.Log.w("JimiA11yWatchdog", "repair failed", it) }
        }.apply { isDaemon = true; name = "jimi-a11y-watchdog" }.start()
    }

    /**
     * Boot-time check (called by BootReceiver). Only repairs when the service
     * was flagged enabled but is not connected — a phone that never enabled it
     * gets no nag on boot.
     */
    fun checkOnBoot(context: Context): String {
        val app = context.applicationContext
        if (JimiAccessibilityService.isEnabled()) return ""
        if (!JimiAccessibilityService.isFlaggedEnabled(app)) return ""
        return tryRepair(app)
    }
}
