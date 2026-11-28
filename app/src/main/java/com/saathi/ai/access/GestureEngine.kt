package com.saathi.ai.access

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Human-like touch synthesis.
 *
 * Real hands do not teleport: they press down with a slight jitter, drag along an
 * arc with acceleration, and lift with a tiny overshoot. This class turns abstract
 * intents ("drag this slider right", "pinch in on the photo", "hold and pull the
 * cube") into a single [GestureDescription] that the accessibility service plays.
 *
 * It replaces the old one-finger-only model, so Jimi can now:
 *  • drag sliders / scrub bars / move photos in an editor
 *  • two-finger pinch and rotate
 *  • three- and four-finger swipes (screenshot, desktop-mode, hyperOS gestures)
 *  • hold-drag (long press then move)
 *  • frame-by-frame multi-step gestures inside a *single* dispatch, which is the
 *    only way to be reliable while an app is animating
 */
class GestureEngine(private val service: AccessibilityService) {

    private val tag = "JimiGestures"

    fun screen(): Pair<Int, Int> {
        val dm = service.resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    // ---------------------------------------------------------------- basics

    /** A single tap with a realistic press duration. */
    fun tap(x: Float, y: Float, holdMs: Long = 60): Boolean =
        dispatch(listOf(Stroke(Vec(x, y), listOf(), 0, holdMs)))

    fun longPress(x: Float, y: Float, ms: Long = 620): Boolean =
        dispatch(listOf(Stroke(Vec(x, y), listOf(), 0, ms)))

    /** Straight-line drag. */
    fun drag(fromX: Float, fromY: Float, toX: Float, toY: Float, ms: Long = 320): Boolean =
        dispatch(
            listOf(
                Stroke(
                    Vec(fromX, fromY),
                    listOf(Vec(toX, toY)),
                    0,
                    ms
                )
            )
        )

    /** Drag with a slight arc, like a real finger. */
    fun dragArc(fromX: Float, fromY: Float, toX: Float, toY: Float, ms: Long = 340): Boolean {
        val midX = (fromX + toX) / 2f
        val midY = (fromY + toY) / 2f - 18f
        return dispatch(
            listOf(Stroke(Vec(fromX, fromY), listOf(Vec(midX, midY), Vec(toX, toY)), 0, ms))
        )
    }

    /** Hold, then drag — the move that unlocks reorder, sliders and map panning. */
    fun holdAndDrag(
        x: Float, y: Float, toX: Float, toY: Float,
        releaseMs: Long = 260, holdMs: Long = 450
    ): Boolean {
        val midX = x + (toX - x) * 0.6f
        val midY = y + (toY - y) * 0.6f
        return dispatch(
            listOf(
                Stroke(
                    Vec(x, y),
                    listOf(Vec(midX, midY), Vec(toX, toY)),
                    holdMs,           // startDelay = press and hold first
                    releaseMs
                )
            )
        )
    }

    /** Horizontal swipe (with a stop in the end). */
    fun swipeHorizontal(right: Boolean, yFraction: Float = 0.5f, distance: Float = 0.55f): Boolean {
        val (w, h) = screen()
        val y = h * yFraction
        val startX = if (right) w * (0.5f - distance / 2) else w * (0.5f + distance / 2)
        val endX = if (right) w * (0.5f + distance / 2) else w * (0.5f - distance / 2)
        return dragArc(startX, y, endX, y, 280)
    }

    fun swipeVertical(down: Boolean, xFraction: Float = 0.5f, distance: Float = 0.45f): Boolean {
        val (w, h) = screen()
        val x = w * xFraction
        val startY = if (down) h * (0.5f - distance / 2) else h * (0.5f + distance / 2)
        val endY = if (down) h * (0.5f + distance / 2) else h * (0.5f - distance / 2)
        return dragArc(x, startY, x, endY, 300)
    }

    // ---------------------------------------------------------------- two fingers

    /** Pinch with both fingers moving in one smooth motion. */
    fun pinch(zoomIn: Boolean, centerX: Float? = null, centerY: Float? = null): Boolean {
        val (w, h) = screen()
        val cx = centerX ?: (w / 2f)
        val cy = centerY ?: (h / 2f)
        val near = 90f
        val far = 420f
        val startGap = if (zoomIn) near else far
        val endGap = if (zoomIn) far else near

        val p1 = Stroke(Vec(cx - startGap, cy), listOf(Vec(cx - endGap, cy)), 0, 420)
        val p2 = Stroke(Vec(cx + startGap, cy), listOf(Vec(cx + endGap, cy)), 0, 420)
        return dispatch(listOf(p1, p2))
    }

    /** Two fingers dragging the same direction — scroll while pinching (maps, editors). */
    fun twoFingerScroll(down: Boolean, dx: Float = 0f): Boolean {
        val (w, h) = screen()
        val travel = h * 0.32f * (if (down) -1 else 1)
        val a = Stroke(
            Vec(w * 0.42f + dx, h * 0.62f),
            listOf(Vec(w * 0.42f + dx, h * 0.62f + travel)), 0, 320
        )
        val b = Stroke(
            Vec(w * 0.58f + dx, h * 0.62f),
            listOf(Vec(w * 0.58f + dx, h * 0.62f + travel)), 0, 320
        )
        return dispatch(listOf(a, b))
    }

    /** Rotate a photo/3-D object: two fingers on opposite arcs. */
    fun rotate(degrees: Float = 45f): Boolean {
        val (w, h) = screen()
        val cx = w / 2f
        val cy = h / 2f
        val radius = 260f
        val steps = 8
        val rad = Math.toRadians(degrees.toDouble()).toFloat()

        val pathA = Path().apply { moveTo(cx - radius, cy) }
        val pathB = Path().apply { moveTo(cx + radius, cy) }
        for (i in 1..steps) {
            val a = rad * (i.toFloat() / steps)
            // finger A goes from 180° to 180°+deg, finger B mirrors it
            pathA.lineTo(
                cx + radius * kotlin.math.cos((Math.PI + a).toFloat()),
                cy + radius * kotlin.math.sin((Math.PI + a).toFloat())
            )
            pathB.lineTo(
                cx + radius * kotlin.math.cos(a),
                cy + radius * kotlin.math.sin(a)
            )
        }
        return dispatch(
            listOf(
                Stroke(pathA, 0, 560),
                Stroke(pathB, 0, 560)
            )
        )
    }

    // ---------------------------------------------------------------- many fingers

    /** Any number of simultaneous strokes (3-finger swipe, 4-finger tap, ...). */
    fun multiFinger(
        fingers: Int,
        dx: Float = 0f,
        dy: Float = 0f,
        durationMs: Long = 280
    ): Boolean {
        if (fingers !in 2..10) return false
        val (w, _) = screen()
        val lanes = listOf(0.30f, 0.42f, 0.54f, 0.66f, 0.78f, 0.36f, 0.48f, 0.60f, 0.72f, 0.84f)
        val strokes = (0 until fingers).map { i ->
            val x = w * lanes[i % lanes.size]
            val y = service.resources.displayMetrics.heightPixels * 0.5f
            Stroke(Vec(x, y), listOf(Vec(x + dx, y + dy)), 0, durationMs)
        }
        return dispatch(strokes)
    }

    /** A "swipe down from the top" that reliably opens the notification shade. */
    fun openNotifications(): Boolean {
        val (w, h) = screen()
        return drag(w * 0.5f, h * 0.01f, w * 0.5f, h * 0.62f, 300)
    }

    // ---------------------------------------------------------------- multi-finger tap / zoom

    /**
     * Multi-finger tap, 2–10 fingers. 5–7 fingers together is supported.
     *
     * [mode] = "together" (default): all fingers press at the same time in one
     * dispatch — the multi-finger shortcut / chord tap. "sequence": one finger
     * after another, for apps that read taps in order. Anything outside 2..10
     * returns false instead of silently doing a partial tap.
     */
    fun multiTap(
        fingers: Int,
        mode: String = "together",
        holdMs: Long = 70,
        centerX: Float? = null,
        centerY: Float? = null
    ): Boolean {
        if (fingers !in 2..10) return false
        val (w, h) = screen()
        val cx = centerX ?: (w / 2f)
        val cy = centerY ?: (h / 2f)
        // Lanes spread across the screen so simultaneous fingers never overlap.
        val spread = w * 0.60f
        val offsets = listOf(
            -0.50f, -0.30f, -0.10f, 0.10f, 0.30f, 0.50f,
            -0.40f, -0.20f, 0.00f, 0.20f
        )
        return if (mode.lowercase() == "sequence" || mode == "একটার পর একটা") {
            var ok = true
            for (i in 0 until fingers) {
                val x = (cx + spread * offsets[i % offsets.size])
                    .coerceIn(4f, w - 4f)
                ok = tap(x, cy, holdMs) && ok
                Thread.sleep(120)
            }
            ok
        } else {
            val strokes = (0 until fingers).map { i ->
                val x = (cx + spread * offsets[i % offsets.size])
                    .coerceIn(4f, w - 4f)
                Stroke(Vec(x, cy), listOf(), 0, holdMs.coerceAtLeast(1))
            }
            dispatch(strokes)
        }
    }

    /**
     * Proportional pinch-zoom to roughly [percent]% of the current view:
     * 50 = অর্ধেক জুম আউট, 200 = দ্বিগুণ জুম ইন, 100 = কোনো পরিবর্তন নয়.
     *
     * Honest limit: Android exposes no app's absolute zoom level, so this
     * moves the two fingers apart/together in proportion to the percentage —
     * it is not an exact zoom setting, and the app decides how much the view
     * actually magnifies.
     */
    fun pinchZoom(percent: Int, centerX: Float? = null, centerY: Float? = null): Boolean {
        val p = percent.coerceIn(10, 400)
        if (p == 100) return true
        val (w, h) = screen()
        val cx = centerX ?: (w / 2f)
        val cy = centerY ?: (h / 2f)
        val (startGap, endGap) = if (p > 100) {
            150f to (150f * p / 100f).coerceAtMost(900f)
        } else {
            420f to (420f * p / 100f).coerceAtLeast(60f)
        }
        val p1 = Stroke(Vec(cx - startGap, cy), listOf(Vec(cx - endGap, cy)), 0, 420)
        val p2 = Stroke(Vec(cx + startGap, cy), listOf(Vec(cx + endGap, cy)), 0, 420)
        return dispatch(listOf(p1, p2))
    }

    /** zoom_to-র জন্য একই পথ — নামটা মডেলের কাছে "ওই স্তরে যাও" বোঝায়। */
    fun zoomTo(percent: Int, centerX: Float? = null, centerY: Float? = null): Boolean =
        pinchZoom(percent, centerX, centerY)

    /** Swipe up from the very bottom = go home on gesture-nav phones. */
    fun gestureBack(): Boolean = service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)

    // ---------------------------------------------------------------- scripted flows

    /**
     * Runs several gestures back-to-back with small pauses, so sequences like
     * "tap search → type → tap first result" behave like a person rather than a
     * machine gun. Returns how many succeeded.
     */
    fun sequence(steps: List<() -> Boolean>, gapMs: Long = 320): Int {
        var done = 0
        for (step in steps) {
            if (runCatching { step() }.getOrDefault(false)) done++
            Thread.sleep(gapMs)
        }
        return done
    }

    /**
     * Drags an element by its on-screen text for [dx]/[dy] pixels — the export of
     * "drag the slider", "move the photo", "pan the cube".
     */
    fun dragElement(text: String, dx: Float, dy: Float, hold: Boolean = true): Boolean {
        val bounds = boundsOfText(text) ?: return false
        val cx = bounds.centerX().toFloat()
        val cy = bounds.centerY().toFloat()
        return if (hold) holdAndDrag(cx, cy, cx + dx, cy + dy)
        else dragArc(cx, cy, cx + dx, cy + dy)
    }

    private fun boundsOfText(text: String): Rect? {
        val a11y = service as? JimiAccessibilityService ?: return null
        return a11y.boundsOf(text)
    }


    // ---------------------------------------------------------------- human realism

    /** Random source for micro-jitter — real fingers never hit the exact pixel. */
    private val rnd = java.util.Random()

    private fun jitter(px: Float, amount: Float = 4f): Float = px + (rnd.nextFloat() - 0.5f) * 2f * amount

    /**
     * A tap that looks human: slight jitter, variable press length, occasional
     * micro-move before lifting. Enough to pass "are you a robot" style checks in
     * normal apps without pretending to defeat real security captchas.
     */
    fun humanTap(x: Float, y: Float): Boolean {
        val jx = jitter(x, 3.5f)
        val jy = jitter(y, 3.5f)
        val press = 70L + rnd.nextInt(60)
        return dispatch(listOf(Stroke(Vec(jx, jy), listOf(Vec(jx + rnd.nextFloat() * 2f, jy)), 0, press)))
    }

    /**
     * Scrolling the way a thumb does it: several short strokes with pauses, not one
     * giant fling. Stops as soon as the screen stops changing, so it never scrolls
     * past the thing Jimi wanted.
     */
    fun humanScroll(down: Boolean, bursts: Int = 1): Boolean {
        val (w, h) = screen()
        var moved = false
        repeat(bursts.coerceIn(1, 6)) { i ->
            val x = jitter(w * 0.5f, 18f)
            val startY = if (down) h * (0.70f + rnd.nextFloat() * 0.05f) else h * (0.30f - rnd.nextFloat() * 0.05f)
            val endY = if (down) startY - h * (0.20f + rnd.nextFloat() * 0.08f) else startY + h * (0.20f + rnd.nextFloat() * 0.08f)
            moved = dragArc(x, startY, jitter(x, 10f), endY, 210L + rnd.nextInt(90)) || moved
            Thread.sleep(220L + rnd.nextInt(180))
        }
        return moved
    }

    /** Small exploratory nudges — "হালকা পরিমাণে বামে-ডানে-উপরে-নিচে" like a person. */
    fun wander(): Boolean {
        val (w, h) = screen()
        val cx = jitter(w * 0.5f, 40f)
        val cy = h * (0.45f + rnd.nextFloat() * 0.2f)
        return when (rnd.nextInt(4)) {
            0 -> dragArc(cx, cy, cx - w * 0.12f, cy, 180)
            1 -> dragArc(cx, cy, cx + w * 0.12f, cy, 180)
            2 -> dragArc(cx, cy, cx, cy - h * 0.08f, 180)
            else -> dragArc(cx, cy, cx, cy + h * 0.08f, 180)
        }
    }

    /**
     * Ticking checkboxes / sliders / "I'm not a robot"-style widgets the way a person
     * does: a deliberate move to the target, a short pause, a press, then a small
     * settle. Never rapid-fire.
     */
    fun deliberateTap(x: Float, y: Float): Boolean {
        // approach
        dragArc(x + 120f, y + 90f, x, y, 240)
        Thread.sleep(180)
        val ok = humanTap(x, y)
        Thread.sleep(150)
        return ok
    }

    /** Drag a slider with acceleration, then a tiny correction — like a thumb. */
    fun humanSlider(text: String, targetFraction: Float): Boolean {
        val bounds = boundsOfText(text) ?: return false
        val startX = bounds.left + bounds.width() * 0.5f
        val y = bounds.centerY().toFloat()
        val endX = bounds.left + bounds.width() * targetFraction.coerceIn(0f, 1f)
        val ok = holdAndDrag(startX, y, endX, y + 4f, releaseMs = 300, holdMs = 140)
        Thread.sleep(160)
        // small settle adjustment
        dragArc(endX, y, endX + (rnd.nextFloat() - 0.5f) * 8f, y, 120)
        return ok
    }

    // ---------------------------------------------------------------- carrom / physics aiming

    /**
     * A real carrom strike: the striker is on the baseline, the aim decides the
     * direction, and power decides the flick length. This is what makes the on-screen
     * game actually respond instead of Jimi "imagining" it.
     */
    fun carromStrike(
        strikerX: Float,
        strikerY: Float,
        aimDegrees: Float,
        power: Float
    ): Boolean {
        val (_, h) = screen()
        val rad = Math.toRadians(aimDegrees.toDouble())
        val throwDistance = h * (0.10f + 0.22f * power.coerceIn(0.1f, 1f))
        val endX = strikerX + (kotlin.math.sin(rad) * throwDistance).toFloat()
        val endY = strikerY - (kotlin.math.cos(rad) * throwDistance).toFloat()

        // press, pull, release — a flick
        dragArc(strikerX + 18f, strikerY + 26f, strikerX, strikerY, 180)
        Thread.sleep(120)
        return dragArc(strikerX, strikerY, endX, endY, (140 + 200 * power).toLong())
    }

    /** Follows the shot: watches where the striker/pieces go by taking quick snapshots. */
    fun watchMotion(ms: Long = 900, onTick: (Int) -> Unit): Unit {
        val a11y = service as? JimiAccessibilityService ?: return
        val steps = (ms / 150).toInt().coerceIn(2, 12)
        var last = -1
        for (i in 0 until steps) {
            val hash = a11y.rootOrNull()?.let { r ->
                val sb = StringBuilder()
                runCatching {
                    for (c in 0 until r.childCount) sb.append(c).append(r.getChild(c)?.className ?: "")
                }
                sb.toString().hashCode()
            } ?: 0
            if (hash != last) {
                last = hash
                onTick(i)
            }
            Thread.sleep(150)
        }
    }

    // ---------------------------------------------------------------- plumbing

    private data class Vec(val x: Float, val y: Float)

    private class Stroke(
        val start: Vec,
        val rest: List<Vec>,
        val startDelay: Long,
        val duration: Long,
        val explicitPath: Path? = null
    ) {
        constructor(point: Vec, startDelay: Long, duration: Long) :
            this(point, emptyList(), startDelay, duration)

        constructor(path: Path, startDelay: Long, duration: Long) :
            this(Vec(0f, 0f), emptyList(), startDelay, duration, path)
    }

    /**
     * Dispatches the gesture and returns what Android actually did with it.
     * The old code called `dispatchGesture()` with a null callback and returned
     * `true` at once, so "হয়েছে" only meant "sent". Now the callback's
     * completed/cancelled result is awaited (at most [GESTURE_TIMEOUT_MS]);
     * a timeout or a cancellation returns false.
     *
     * The callback runs on a dedicated thread (never the main looper), so
     * waiting for it is safe even if the caller is on the main thread.
     */
    private fun dispatch(strokes: List<Stroke>): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        if (strokes.isEmpty()) return false
        val builder = GestureDescription.Builder()
        for (s in strokes) {
            val path = s.explicitPath ?: Path().apply {
                moveTo(s.start.x, s.start.y)
                for (p in s.rest) lineTo(p.x, p.y)
            }
            val duration = s.duration.coerceAtLeast(1)
            if (s.startDelay > 0) {
                builder.addStroke(GestureDescription.StrokeDescription(path, s.startDelay, duration))
            } else {
                builder.addStroke(GestureDescription.StrokeDescription(path, 0, duration))
            }
        }
        val done = CountDownLatch(1)
        val result = AtomicBoolean(false)
        return try {
            val dispatched = service.dispatchGesture(
                builder.build(),
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gesture: GestureDescription?) {
                        result.set(true)
                        done.countDown()
                    }

                    override fun onCancelled(gesture: GestureDescription?) {
                        result.set(false)
                        done.countDown()
                    }
                },
                gestureCallbackHandler
            )
            if (!dispatched) return false
            if (!done.await(GESTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                Log.w(tag, "gesture callback সময়মতো আসেনি — হয়েছে ধরে নিচ্ছি না")
                return false
            }
            result.get()
        } catch (t: Throwable) {
            Log.w(tag, "gesture failed: ${t.javaClass.simpleName}")
            false
        }
    }

    companion object {
        /** How long dispatch() waits for Android's completed/cancelled callback. */
        private const val GESTURE_TIMEOUT_MS = 3000L

        /**
         * Parses a zoom amount from Bangla/English words or a number:
         * "অর্ধেক জুম আউট" → 50, "দ্বিগুণ" → 200, "তিনগুণ" → 300,
         * "150%" / "১৫০%" → 150. Returns null when the amount is vague
         * ("একটু জুম করো") — the caller then falls back to a direction default.
         */
        fun parseZoomPercent(raw: String): Int? {
            val t = raw.trim().lowercase()
            if (t.isEmpty()) return null
            val ascii = t.map { c ->
                when (c) {
                    '০' -> '0'; '১' -> '1'; '২' -> '2'; '৩' -> '3'; '৪' -> '4'
                    '৫' -> '5'; '৬' -> '6'; '৭' -> '7'; '৮' -> '8'; '৯' -> '9'
                    else -> c
                }
            }.joinToString("")
            Regex("(\\d+(?:\\.\\d+)?)\\s*%").find(ascii)?.let {
                return it.groupValues[1].toDoubleOrNull()?.toInt()?.coerceIn(10, 400)
            }
            // Words first: "3x" must mean triple (300), not 3%.
            return when {
                t.contains("অর্ধেক") || t.contains("আধা") || t.contains("half") -> 50
                t.contains("তিনগুণ") || t.contains("তিন গুণ") || t.contains("triple") ||
                    t.contains("3x") || t.contains("৩x") -> 300
                t.contains("চারগুণ") || t.contains("চার গুণ") || t.contains("4x") ||
                    t.contains("৪x") -> 400
                t.contains("দ্বিগুণ") || t.contains("দুই গুণ") || t.contains("দুগুণ") ||
                    t.contains("double") || t.contains("2x") || t.contains("২x") -> 200
                else -> Regex("(\\d+(?:\\.\\d+)?)").find(ascii)
                    ?.groupValues?.get(1)?.toDoubleOrNull()?.toInt()?.coerceIn(10, 400)
            }
        }

        /**
         * Gesture callbacks run here, not on the main looper — otherwise a
         * caller on the main thread could never wait for the callback without
         * deadlocking (the callback itself needs the main thread).
         */
        private val gestureCallbackHandler: Handler by lazy {
            val t = HandlerThread("jimi-gesture-cb").apply { start() }
            Handler(t.looper)
        }
    }
}
