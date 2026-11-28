package com.saathi.ai.bubble

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.saathi.ai.MainActivity
import com.saathi.ai.data.SecurePrefs
import com.saathi.ai.live.Phase
import com.saathi.ai.live.SessionHub
import com.saathi.ai.live.SessionState
import com.saathi.ai.ui.theme.JimiThemes
import com.saathi.ai.ui.theme.withAccent
import com.saathi.ai.ui.toolLabel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.min

/**
 * The floating Jimi — completely redrawn, no emoji, no image assets.
 *
 * Every pixel here is drawn in code ([OrbView] uses gradients and arcs; the panel
 * is a clipped column), which is what makes it follow the active theme instantly
 * and stay crisp on any density.
 *
 * Behaviours the user asked for, one by one:
 *  • **Transcript rises inside the bubble.** Lines are added at the bottom of a
 *    fixed-height, clipped column; when the column is full the whole strip slides up
 *    by one line and the oldest line disappears *behind the clip* — text never
 *    escapes the bubble and never covers the screen.
 *  • **Draggable anywhere.** Move it with a finger; the exact position is stored in
 *    [SecurePrefs.bubbleX]/[bubbleY] and restored next time. A tap (no movement)
 *    still opens the app, so the gesture does not steal the shortcut.
 *  • **Auto show / auto hide.** [BubbleService.autoShow] is called when background
 *    work starts, [BubbleService.autoHide] when the app comes to the foreground, so
 *    the bubble is there while Jimi works and gone while you are looking at Jimi.
 *  • **Live task progress.** The outer arc is the to-do board percentage and the
 *    panel prints the runner's current step, so background work is visible.
 */
class JimiBubble(private val context: Context) {

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = SecurePrefs(context)
    private val palette = JimiThemes.get(prefs.themeId).withAccent(prefs.accentOverride).palette

    private var root: FrameLayout? = null
    private var params: WindowManager.LayoutParams? = null

    private lateinit var orb: OrbView
    private lateinit var panel: FrameLayout
    private lateinit var strip: LinearLayout
    private lateinit var orbColumn: LinearLayout
    private lateinit var minimizeBtn: View
    private lateinit var chevron: ChevronDownView
    private lateinit var minimizedLine: TextView

    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var collector: Job? = null
    private var collapseJob: Job? = null

    private var expanded = false
    /**
     * Minimized = orb-only small dot. Unlike Dismiss ("বন্ধ") this does NOT stop
     * the service or the session — a tap on the dot restores the full bubble.
     */
    private var minimized = false
    val isMinimized: Boolean get() = minimized
    private val lineHeight by lazy { dp(22) }
    private val maxLines = 3

    val isShowing: Boolean get() = root != null

    // ------------------------------------------------------------------ window

    /**
     * v5 Wave 4: [minimized] opens the bubble straight in its small-dot state
     * (orb only, panel hidden) — the minimized wake from the assistant / tile.
     * A tap on the dot restores the full bubble.
     */
    fun show(minimized: Boolean = false) {
        if (isShowing) {
            if (minimized) minimizeToDot()
            return
        }
        if (!android.provider.Settings.canDrawOverlays(context)) return
        // hide() cancels the scope; a re-shown instance needs a fresh one
        if (!scope.isActive) scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        orb = OrbView(context).apply {
            setColors(palette.glowA.toArgb(), palette.glowB.toArgb(), palette.accent.toArgb())
        }
        panel = FrameLayout(context).apply {
            clipChildren = true
            clipToPadding = true
            visibility = View.GONE
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xCC0A0D1C.toInt())
                setStroke(dp(1), 0x1CFFFFFF)
            }
        }
        strip = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            setPadding(dp(11), dp(7), dp(11), dp(7))
        }
        panel.addView(
            strip,
            FrameLayout.LayoutParams(dp(196), lineHeight * maxLines + dp(14))
        )

        // Minimize toggle under the orb: one small chevron (28dp) inside a 48dp
        // touch target, no label. Tap toggles minimize/maximize; it never stops
        // the service — that is Dismiss's job. While minimized the chevron flips
        // up (tap to restore) and the live-action line scrolls underneath.
        chevron = ChevronDownView(context)
        minimizeBtn = FrameLayout(context).apply {
            contentDescription = "ছোট করো"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0x660A0D1C.toInt())
                setStroke(dp(1), 0x33FFFFFF)
            }
            isClickable = true
            setOnClickListener { if (minimized) restore() else minimize() }
            addView(chevron, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.CENTER))
        }
        minimizedLine = TextView(context).apply {
            setTextColor(0xFFB9C4E8.toInt())
            // v6 Wave 4 — 11sp → 14sp (v5-র ≥14sp নিয়ম): এক লাইনের marquee,
            // তাই লেখা কাটে না — স্ক্রল করে দেখায়।
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 1
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.MARQUEE
            marqueeRepeatLimit = -1
            isSelected = true
            visibility = View.GONE
        }
        orbColumn = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        orbColumn.addView(orb, LinearLayout.LayoutParams(dp(50), dp(50)))
        orbColumn.addView(minimizeBtn, LinearLayout.LayoutParams(dp(48), dp(48)))
        orbColumn.addView(
            minimizedLine,
            LinearLayout.LayoutParams(dp(160), LinearLayout.LayoutParams.WRAP_CONTENT)
        )

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(orbColumn, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        row.addView(panel, LinearLayout.LayoutParams(dp(196), lineHeight * maxLines + dp(14)))

        val frame = FrameLayout(context).apply {
            addView(row, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT
            ))
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = restoredX()
            y = restoredY()
        }
        params = lp

        attachDrag(frame, lp)

        runCatching { wm.addView(frame, lp) }
        root = frame
        observe()
        orb.start()
        if (minimized) minimize()
    }

    fun hide() {
        minimized = false
        collector?.cancel()
        collector = null
        collapseJob?.cancel()
        collapseJob = null
        scope.cancel()
        runCatching { orb.stop() }
        runCatching { root?.let { wm.removeView(it) } }
        root = null
        params = null
    }

    private fun restoredX(): Int {
        val saved = prefs.bubbleX
        val w = context.resources.displayMetrics.widthPixels
        return if (saved in 0..w) saved else w - dp(66)
    }

    private fun restoredY(): Int {
        val saved = prefs.bubbleY
        val h = context.resources.displayMetrics.heightPixels
        return if (saved in 0..h) saved else (h * 0.38f).toInt()
    }

    // -------------------------------------------------------------------- drag

    private fun attachDrag(view: View, lp: WindowManager.LayoutParams) {
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false
        var downAt = 0L

        view.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startX = lp.x
                    startY = lp.y
                    moved = false
                    downAt = System.currentTimeMillis()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - downX).toInt()
                    val dy = (e.rawY - downY).toInt()
                    if (abs(dx) > dp(4) || abs(dy) > dp(4)) moved = true
                    if (moved) {
                        val maxX = context.resources.displayMetrics.widthPixels - dp(46)
                        val maxY = context.resources.displayMetrics.heightPixels - dp(60)
                        lp.x = (startX + dx).coerceIn(0, maxX)
                        lp.y = (startY + dy).coerceIn(dp(24), maxY)
                        runCatching { wm.updateViewLayout(view, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        // remember exactly where the user left it
                        prefs.bubbleX = lp.x
                        prefs.bubbleY = lp.y
                    } else if (System.currentTimeMillis() - downAt < 400) {
                        // A tap on the minimized dot restores the bubble;
                        // a tap on the full bubble opens the app.
                        if (minimized) restore() else openApp()
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun openApp() {
        runCatching {
            context.startActivity(
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
            )
        }
    }

    // ------------------------------------------------------------------- state

    private fun observe() {
        collector?.cancel()
        collector = scope.launch {
            SessionHub.state.collectLatest { render(it) }
        }
    }

    private fun render(st: SessionState) {
        if (root == null) return
        orb.phase = st.phase
        orb.level = st.level
        orb.progress = st.taskProgress

        val line = when {
            st.taskText.isNotBlank() -> st.taskText
            st.error != null -> st.error!!
            st.modelText.isNotBlank() -> st.modelText
            st.userText.isNotBlank() -> st.userText
            st.lastTool.isNotBlank() -> toolLabel(st.lastTool)
            else -> ""
        }
        if (minimized) updateMinimizedLine(liveActionText(st))
        if (line.isNotBlank() && line != lastLine) {
            lastLine = line
            val color = when {
                st.error != null -> 0xFFFF8A9C.toInt()
                st.taskText.isNotBlank() -> palette.secondary.toArgb()
                st.userText.isNotBlank() && st.modelText.isBlank() -> 0xFFB9C4E8.toInt()
                else -> 0xFFEDEFFB.toInt()
            }
            addLine(line, color)
        }
        if (st.phase == Phase.IDLE || st.phase == Phase.ENDED) scheduleCollapse()
    }

    private var lastLine = ""

    /**
     * The one live-action line, same source as the in-app NowBar
     * ([SessionState.currentAction]): the TaskBoard's current step first, then
     * what Jimi is saying/hearing/doing. A raw tool name is never shown.
     */
    private fun liveActionText(st: SessionState): String = when {
        st.taskText.isNotBlank() -> st.taskText
        st.phase == Phase.THINKING && st.lastTool.isNotBlank() -> toolLabel(st.lastTool)
        else -> st.currentAction
    }

    /** Minimized-dot line: "এখন এই অ্যাকশন হচ্ছে: …", scrolling; hidden when idle. */
    private fun updateMinimizedLine(action: String) {
        if (!minimized || root == null) return
        if (action.isBlank()) {
            minimizedLine.visibility = View.GONE
        } else {
            minimizedLine.text = "এখন এই অ্যাকশন হচ্ছে: ${action.take(200)}"
            minimizedLine.visibility = View.VISIBLE
        }
    }

    // ------------------------------------------------------- rising transcript

    /**
     * Adds one line at the bottom. When the column is full, the strip slides up by
     * exactly one line and the oldest view is dropped after the animation, so the
     * text visibly rises and vanishes *inside* the bubble.
     */
    private fun addLine(text: String, color: Int) {
        if (root == null) return
        if (prefs.bubbleStyle == "orb") return
        // Minimized: never pop the panel back open — the scrolling dot line
        // carries the update instead.
        if (minimized) {
            updateMinimizedLine(text)
            return
        }
        expand()

        val tv = TextView(context).apply {
            this.text = text.take(120)
            setTextColor(color)
            // v6 Wave 4 — 11sp → 14sp (v5-র ≥14sp নিয়ম)। প্যানেল না কাটার
            // জন্য lineHeight 19dp → 22dp করা হয়েছে, তাই ৩ লাইন (66dp) +
            // প্যাডিং (14dp) = 80dp প্যানেলে 14sp লেখা পুরো দেখায়।
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, lineHeight
            )
        }
        strip.addView(tv)

        while (strip.childCount > maxLines + 1) strip.removeViewAt(0)

        if (strip.childCount > maxLines) {
            strip.animate().cancel()
            strip.translationY = 0f
            strip.animate()
                .translationY(-lineHeight.toFloat())
                .setDuration(320)
                .withEndAction {
                    if (strip.childCount > 0) strip.removeViewAt(0)
                    strip.translationY = 0f
                }
                .start()
        }
        scheduleCollapse()
    }

    /** External caption entry point, kept for BubbleService compatibility. */
    fun setCaption(text: String) {
        if (text.isBlank()) return
        addLine(text, 0xFFEDEFFB.toInt())
    }

    /** Background task progress line + ring. */
    fun setTask(text: String, progress: Int) {
        orb.progress = progress.coerceIn(0, 100)
        if (text.isNotBlank()) addLine(text, palette.secondary.toArgb())
    }

    private fun expand() {
        if (expanded) return
        expanded = true
        panel.visibility = View.VISIBLE
        panel.alpha = 0f
        panel.animate().alpha(1f).setDuration(220).start()
    }

    /**
     * Shrink to an orb-only dot. The service and the session keep running —
     * unlike Dismiss, nothing is stopped. The chevron stays visible, flipped
     * up, and the scrolling live-action line appears underneath; a tap on the
     * chevron (or on the dot) calls [restore].
     */
    /** Public entry for an already-showing bubble: shrink it to the dot. */
    fun minimizeToDot() {
        minimize()
    }

    private fun minimize() {
        if (minimized || root == null) return
        minimized = true
        collapseJob?.cancel()
        collapseJob = null
        expanded = false
        panel.animate().cancel()
        panel.visibility = View.GONE
        chevron.rotation = 180f
        minimizeBtn.contentDescription = "বড় করো"
        orb.layoutParams = LinearLayout.LayoutParams(dp(28), dp(28))
        orb.requestLayout()
        updateMinimizedLine(liveActionText(SessionHub.state.value))
    }

    /** Bring the full bubble (orb + panel + minimize control) back. */
    private fun restore() {
        if (!minimized || root == null) return
        minimized = false
        orb.layoutParams = LinearLayout.LayoutParams(dp(50), dp(50))
        chevron.rotation = 0f
        minimizeBtn.contentDescription = "ছোট করো"
        minimizedLine.visibility = View.GONE
        orb.requestLayout()
    }

    private fun scheduleCollapse() {
        collapseJob?.cancel()
        collapseJob = scope.launch {
            kotlinx.coroutines.delay(7_000)
            if (!expanded) return@launch
            expanded = false
            panel.animate().alpha(0f).setDuration(260).withEndAction {
                panel.visibility = View.GONE
            }.start()
        }
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics
    ).toInt()

    // -------------------------------------------------------------------- orb

    /**
     * The orb, drawn entirely in code — no bitmaps, no emoji.
     *
     * v6 Wave 2: the orb is now Jimi's doll face (same face as [DollOrb] in
     * Compose, redrawn here for the overlay View): round face, hair cap,
     * eyes, brows, smile, pink cheeks. Expression follows the phase —
     * speaking opens the mouth with the mic level, listening widens the
     * eyes, thinking moves the pupils side to side, and the eyes blink
     * every ~4.2s. IDLE stays light: slow breathe + blink only.
     *
     * Layers, back to front: soft radial glow, a thin rotating sweep ring,
     * the doll face, the microphone level arc and the to-do progress ring.
     * Phase decides the colour pair and the pulse speed.
     */
    class OrbView(context: Context) : View(context) {

        private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val sweepPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val levelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        // Doll-face paints.
        private val facePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val hairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF4A2C1A.toInt()
        }
        private val blushPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x8CFF9FB2.toInt()
        }
        private val eyeWhitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
        }
        private val pupilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF2B1A12.toInt()
        }
        private val mouthPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF8E3B2F.toInt()
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val mouthFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF8E3B2F.toInt()
        }
        private val browPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF4A2C1A.toInt()
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x47FFFFFF
            style = Paint.Style.STROKE
        }
        private val rect = RectF()

        private var colorA = 0xFF7C5CFF.toInt()
        private var colorB = 0xFF35D6C8.toInt()
        private var colorAccent = 0xFFFF7AC6.toInt()

        var phase: Phase = Phase.IDLE
            set(value) {
                if (field != value) {
                    field = value
                    restartPulse()
                    invalidate()
                }
            }
        var level: Float = 0f
            set(value) {
                field = value.coerceIn(0f, 1f)
                invalidate()
            }
        var progress: Int = 0
            set(value) {
                field = value.coerceIn(0, 100)
                invalidate()
            }

        private var spin = 0f
        private var pulse = 0f
        private var animator: ValueAnimator? = null

        // Gradient cache (P2): RadialGradient/SweepGradient are expensive to build,
        // so they are built once per size/colour and reused every frame. Only the
        // sweep rotation (a single reused Matrix) changes per frame. The gradients
        // are keyed on the full radius r, not the pulsing core radius, so a pulse
        // never forces a rebuild.
        private var cachedGlow: RadialGradient? = null
        private var cachedGlowCx = Float.NaN
        private var cachedGlowCy = Float.NaN
        private var cachedGlowR = Float.NaN
        private var cachedGlowA = 0
        private var cachedGlowB = 0
        private var cachedSweep: SweepGradient? = null
        private var cachedSweepCx = Float.NaN
        private var cachedSweepCy = Float.NaN
        private var cachedSweepA = 0
        private var cachedSweepB = 0
        // Doll face: skin gradient (light top-left → warm edge), keyed on the
        // full radius like the old core gradient so a pulse never rebuilds it.
        private var cachedFace: RadialGradient? = null
        private var cachedFaceCx = Float.NaN
        private var cachedFaceCy = Float.NaN
        private var cachedFaceR = Float.NaN
        private val sweepMatrix = android.graphics.Matrix()

        fun setColors(a: Int, b: Int, accent: Int) {
            colorA = a
            colorB = b
            colorAccent = accent
            // colours changed: drop the cached gradients so they rebuild once
            // (the doll face uses fixed skin tones, so it needs no rebuild)
            cachedGlowA = -1
            cachedSweepA = -1
            invalidate()
        }

        fun start() {
            if (animator?.isRunning == true) return
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                // IDLE starts slow (see restartPulse): no busy pulsing while waiting
                duration = pulseDurationFor(phase)
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    val f = it.animatedFraction
                    spin = f * 360f
                    pulse = (1f - abs(f * 2f - 1f))
                    invalidate()
                }
                start()
            }
        }

        fun stop() {
            animator?.cancel()
            animator = null
        }

        /** Pulse period per phase — IDLE/ENDED deliberately slow (5.2s). */
        private fun pulseDurationFor(phase: Phase): Long = when (phase) {
            Phase.LISTENING -> 1500
            Phase.THINKING -> 900
            Phase.SPEAKING -> 1100
            Phase.CONNECTING, Phase.RECONNECTING -> 700
            Phase.ERROR -> 2200
            else -> 5200
        }

        private fun restartPulse() {
            val a = animator ?: return
            a.duration = pulseDurationFor(phase)
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w / 2f
            val cy = h / 2f
            val r = min(w, h) / 2f

            val breathe = when (phase) {
                Phase.IDLE, Phase.ENDED -> 0.90f + pulse * 0.03f
                Phase.LISTENING -> 0.92f + pulse * 0.06f + level * 0.10f
                Phase.THINKING -> 0.93f + pulse * 0.05f
                Phase.SPEAKING -> 0.94f + pulse * 0.07f
                Phase.CONNECTING, Phase.RECONNECTING -> 0.90f + pulse * 0.08f
                Phase.ERROR -> 0.88f + pulse * 0.04f
            }
            val coreR = r * breathe

            // outer glow — cached gradient, rebuilt only when size/colour changes
            if (cachedGlow == null || cachedGlowCx != cx || cachedGlowCy != cy ||
                cachedGlowR != r || cachedGlowA != colorA || cachedGlowB != colorB
            ) {
                cachedGlow = RadialGradient(
                    cx, cy, r,
                    intArrayOf(withAlpha(colorA, 120), withAlpha(colorB, 40), Color.TRANSPARENT),
                    floatArrayOf(0.25f, 0.62f, 1f),
                    Shader.TileMode.CLAMP
                )
                cachedGlowCx = cx
                cachedGlowCy = cy
                cachedGlowR = r
                cachedGlowA = colorA
                cachedGlowB = colorB
            }
            glowPaint.shader = cachedGlow
            canvas.drawCircle(cx, cy, r, glowPaint)

            // rotating sweep — cached gradient; only the reused matrix rotates.
            // A thin ring now (stroke), so the doll face stays visible inside it.
            if (cachedSweep == null || cachedSweepCx != cx || cachedSweepCy != cy ||
                cachedSweepA != colorA || cachedSweepB != colorB
            ) {
                cachedSweep = SweepGradient(
                    cx, cy,
                    intArrayOf(withAlpha(colorA, 0), colorA, colorB, withAlpha(colorB, 0)),
                    floatArrayOf(0f, 0.28f, 0.62f, 1f)
                )
                cachedSweepCx = cx
                cachedSweepCy = cy
                cachedSweepA = colorA
                cachedSweepB = colorB
            }
            sweepMatrix.reset()
            sweepMatrix.postRotate(spin * (if (phase == Phase.THINKING) 2f else 1f), cx, cy)
            cachedSweep?.setLocalMatrix(sweepMatrix)
            sweepPaint.shader = cachedSweep
            sweepPaint.strokeWidth = r * 0.05f
            canvas.drawCircle(cx, cy, coreR * 0.86f, sweepPaint)

            // doll face — cached skin gradient keyed on the full radius
            val fr = coreR * 0.62f
            if (cachedFace == null || cachedFaceCx != cx - r * 0.25f || cachedFaceCy != cy - r * 0.3f ||
                cachedFaceR != r
            ) {
                cachedFace = RadialGradient(
                    cx - r * 0.25f, cy - r * 0.3f, r,
                    intArrayOf(0xFFFFE7C4.toInt(), 0xFFF6BE8C.toInt()),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP
                )
                cachedFaceCx = cx - r * 0.25f
                cachedFaceCy = cy - r * 0.3f
                cachedFaceR = r
            }
            facePaint.shader = cachedFace
            canvas.drawCircle(cx, cy, fr, facePaint)
            drawDollFace(canvas, cx, cy, fr)

            // microphone level arc
            if (level > 0.02f) {
                levelPaint.strokeWidth = r * 0.09f
                levelPaint.color = colorAccent
                val inset = r * 0.20f
                rect.set(cx - coreR + inset, cy - coreR + inset, cx + coreR - inset, cy + coreR - inset)
                canvas.drawArc(rect, -90f, 360f * level, false, levelPaint)
            }

            // to-do progress ring
            if (progress > 0) {
                progressPaint.strokeWidth = r * 0.075f
                progressPaint.color = withAlpha(colorB, 235)
                val inset = r * 0.06f
                rect.set(cx - r + inset, cy - r + inset, cx + r - inset, cy + r - inset)
                canvas.drawArc(rect, -90f, 3.6f * progress, false, progressPaint)
            }

            // error tint
            if (phase == Phase.ERROR) {
                corePaint.shader = null
                corePaint.color = withAlpha(0xFFFF5C7A.toInt(), 40)
                canvas.drawCircle(cx, cy, fr, corePaint)
            }
        }

        /** Blink: mostly open, ~150ms closed every ~4.2s (same timing as DollOrb). */
        private fun blinkScale(): Float {
            val t = android.os.SystemClock.elapsedRealtime() % 4200
            return when {
                t < 3600 -> 1f
                t < 3750 -> 1f - (t - 3600) / 150f * 0.92f
                t < 3900 -> 0.08f + (t - 3750) / 150f * 0.92f
                else -> 1f
            }
        }

        /**
         * The doll face itself: hair cap, blush, brows, eyes (bigger while
         * listening, pupils drifting while thinking, half-closed on error)
         * and a mouth that opens with the mic level while speaking, smiles
         * otherwise, goes flat while thinking and frowns on error.
         */
        private fun drawDollFace(canvas: Canvas, cx: Float, cy: Float, fr: Float) {
            // hair cap with a curved fringe
            val hair = android.graphics.Path().apply {
                moveTo(cx - fr, cy - fr * 0.05f)
                cubicTo(
                    cx - fr * 0.9f, cy - fr * 1.05f,
                    cx + fr * 0.9f, cy - fr * 1.05f,
                    cx + fr, cy - fr * 0.05f
                )
                cubicTo(
                    cx + fr * 0.55f, cy - fr * 0.42f,
                    cx - fr * 0.55f, cy - fr * 0.42f,
                    cx - fr, cy - fr * 0.05f
                )
                close()
            }
            canvas.drawPath(hair, hairPaint)
            canvas.drawCircle(cx - fr * 0.94f, cy + fr * 0.12f, fr * 0.11f, hairPaint)
            canvas.drawCircle(cx + fr * 0.94f, cy + fr * 0.12f, fr * 0.11f, hairPaint)

            // cheeks
            canvas.drawCircle(cx - fr * 0.46f, cy + fr * 0.20f, fr * 0.10f, blushPaint)
            canvas.drawCircle(cx + fr * 0.46f, cy + fr * 0.20f, fr * 0.10f, blushPaint)

            val eyeOpen = if (phase == Phase.ERROR) minOf(blinkScale(), 0.55f) else blinkScale()
            val eyeScale = if (phase == Phase.LISTENING) 1.22f else 1f
            // thinking: pupils drift side to side with the spin
            val lookX = if (phase == Phase.THINKING) {
                kotlin.math.sin(Math.toRadians(spin.toDouble() * 2.0)).toFloat() * fr * 0.045f
            } else 0f
            val eyeY = cy - fr * 0.02f
            val browLift = if (phase == Phase.LISTENING) fr * 0.05f else 0f
            val browY = cy - fr * 0.24f - browLift

            mouthPaint.strokeWidth = fr * 0.035f
            browPaint.strokeWidth = fr * 0.035f
            for (side in floatArrayOf(-1f, 1f)) {
                val ex = cx + side * fr * 0.30f
                // brow arc
                rect.set(
                    ex - fr * 0.11f, browY - fr * 0.07f,
                    ex + fr * 0.11f, browY + fr * 0.07f
                )
                canvas.drawArc(rect, 200f, 140f, false, browPaint)
                // eye white, squashed by the blink
                rect.set(
                    ex - fr * 0.13f, eyeY - fr * 0.15f * eyeScale * eyeOpen,
                    ex + fr * 0.13f, eyeY + fr * 0.15f * eyeScale * eyeOpen
                )
                canvas.drawOval(rect, eyeWhitePaint)
                if (eyeOpen > 0.25f) {
                    canvas.drawCircle(
                        ex + lookX, eyeY + fr * 0.01f,
                        fr * 0.065f * eyeScale, pupilPaint
                    )
                    canvas.drawCircle(
                        ex + lookX - fr * 0.025f, eyeY - fr * 0.025f,
                        fr * 0.022f, eyeWhitePaint
                    )
                }
            }

            // mouth
            val mouthY = cy + fr * 0.32f
            when {
                phase == Phase.ERROR -> {
                    rect.set(cx - fr * 0.13f, mouthY - fr * 0.06f, cx + fr * 0.13f, mouthY + fr * 0.10f)
                    canvas.drawArc(rect, 195f, 150f, false, mouthPaint)
                }
                phase == Phase.THINKING -> {
                    canvas.drawLine(cx - fr * 0.07f, mouthY, cx + fr * 0.07f, mouthY, mouthPaint)
                }
                phase == Phase.SPEAKING && level > 0.05f -> {
                    rect.set(
                        cx - fr * 0.09f, mouthY - fr * (0.03f + 0.11f * level),
                        cx + fr * 0.09f, mouthY + fr * (0.03f + 0.11f * level)
                    )
                    canvas.drawOval(rect, mouthFillPaint)
                }
                else -> {
                    rect.set(cx - fr * 0.14f, mouthY - fr * 0.10f, cx + fr * 0.14f, mouthY + fr * 0.10f)
                    canvas.drawArc(rect, 15f, 150f, false, mouthPaint)
                }
            }

            // thin glass rim
            rimPaint.strokeWidth = fr * 0.03f
            canvas.drawCircle(cx, cy, fr, rimPaint)
        }

        private fun withAlpha(color: Int, alpha: Int): Int =
            Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))
    }
}

/**
 * Chevron-down drawn in code (no emoji, no image asset) — the bubble's minimize
 * button. 48dp touch target, set by the caller.
 */
class ChevronDownView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val s = min(width, height) * 0.26f
        paint.strokeWidth = min(width, height) * 0.09f
        canvas.drawLine(cx - s, cy - s * 0.45f, cx, cy + s * 0.45f, paint)
        canvas.drawLine(cx + s, cy - s * 0.45f, cx, cy + s * 0.45f, paint)
    }
}

/** Compose Color → ARGB int, so the bubble can follow the active theme. */
private fun androidx.compose.ui.graphics.Color.toArgb(): Int =
    Color.argb(
        (alpha * 255).toInt().coerceIn(0, 255),
        (red * 255).toInt().coerceIn(0, 255),
        (green * 255).toInt().coerceIn(0, 255),
        (blue * 255).toInt().coerceIn(0, 255)
    )
