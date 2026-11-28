package com.saathi.ai.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.rotate
import com.saathi.ai.live.Phase
import kotlinx.coroutines.launch
import com.saathi.ai.ui.theme.JimiPalette
import com.saathi.ai.ui.theme.LocalJimi
import com.saathi.ai.ui.theme.OrbStyle
import com.saathi.ai.ui.theme.jimi
import kotlin.math.cos
import kotlin.math.sin

/**
 * Jimi's orb.
 *
 * Everything here is **circular geometry only** — an earlier version drew a wave
 * sheet with straight left/right edges, which read as an ugly box sitting in the
 * middle of the screen. Now the liquid layer is clipped to the nucleus oval, so
 * whatever the phase, the silhouette stays a clean sphere.
 *
 * Layers, back → front: bloom haze → counter-rotating comet rings → 48-bar
 * spectrum → clipped liquid core → glass rim → specular highlight → satellites.
 *
 * Perf: in IDLE/ENDED only the breathe animation runs — spin, spinBack and wave
 * are driven by [Animatable]s whose loops start only while the orb is active, so
 * an idle orb stops paying for rotation. The spectrum bars and the liquid core
 * are not even drawn while idle (static geometry would still cost a full Canvas
 * pass every frame); only the bloom, rings, rim and highlight remain.
 * `intensity` is the user's orb-intensity setting ([SecurePrefs.orbIntensity])
 * and scales the orb's amplitude.
 */
@Composable
fun JimiOrb(
    phase: Phase,
    level: Float,
    modifier: Modifier = Modifier,
    intensity: Float = 1f
) {
    val spec = LocalJimi.current
    val p = jimi

    // IDLE/ENDED: breathe only. The other loops are started on demand below.
    val active = phase != Phase.IDLE && phase != Phase.ENDED
    val t = rememberInfiniteTransition(label = "orb")
    val breathe by t.animateFloat(
        0.97f, 1.03f, infiniteRepeatable(tween(2800, easing = LinearEasing), RepeatMode.Reverse),
        label = "breathe"
    )

    val spinAnim = remember { Animatable(0f) }
    val spinBackAnim = remember { Animatable(0f) }
    val waveAnim = remember { Animatable(0f) }
    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        spinAnim.snapTo(0f)
        spinBackAnim.snapTo(0f)
        waveAnim.snapTo(0f)
        launch {
            spinAnim.animateTo(360f, infiniteRepeatable(tween(16000, easing = LinearEasing)))
        }
        launch {
            spinBackAnim.animateTo(-360f, infiniteRepeatable(tween(24000, easing = LinearEasing)))
        }
        waveAnim.animateTo(6.2831f, infiniteRepeatable(tween(6000, easing = LinearEasing)))
    }
    val spin = if (active) spinAnim.value else 0f
    val spinBack = if (active) spinBackAnim.value else 0f
    val wave = if (active) waveAnim.value else 0f

    val mood = when (phase) {
        Phase.LISTENING, Phase.SPEAKING -> 1f
        Phase.THINKING -> 0.75f
        Phase.CONNECTING, Phase.RECONNECTING -> 0.5f
        Phase.ERROR -> 0.2f
        else -> 0.42f
    }
    val amp = ((level.coerceIn(0f, 1f) * 0.7f) + 0.3f) * mood *
        intensity.coerceIn(0.2f, 2f)

    Box(modifier) {
        Canvas(Modifier.fillMaxSize()) {
            val cx = size.width / 2f
            val cy = size.height / 2f
            val r = size.minDimension / 2f * 0.92f

            drawBloom(cx, cy, r, p, amp, breathe)
            drawRings(cx, cy, r, p, spin, spinBack, mood)
            // IDLE/ENDED: no spectrum bars, no liquid — breathe only.
            if (active) drawSpectrum(cx, cy, r, p, amp, level, spin)
            drawCore(cx, cy, r * 0.70f, p, breathe, wave, amp, phase, drawLiquid = active)
            drawRim(cx, cy, r * 0.70f, p, amp)
            drawSpecular(cx, cy, r * 0.70f)
            if (spec.orbStyle == OrbStyle.PRISM || spec.orbStyle == OrbStyle.NEBULA) {
                drawSatellites(cx, cy, r, p, spin, mood)
            }
        }
    }
}

// ---------------------------------------------------------------- layers

private fun DrawScope.drawBloom(cx: Float, cy: Float, r: Float, p: JimiPalette, amp: Float, breathe: Float) {
    val radius = r * (1.08f + 0.06f * breathe + 0.05f * amp)
    drawCircle(
        brush = Brush.radialGradient(
            0f to p.glowA.copy(alpha = 0.34f * amp + 0.12f),
            0.5f to p.glowB.copy(alpha = 0.16f * amp),
            1f to Color.Transparent,
            center = Offset(cx, cy),
            radius = radius
        ),
        radius = radius,
        center = Offset(cx, cy)
    )
}

private fun DrawScope.drawRings(
    cx: Float, cy: Float, r: Float, p: JimiPalette,
    spin: Float, spinBack: Float, mood: Float
) {
    rotate(spin, Offset(cx, cy)) {
        drawArc(
            brush = Brush.sweepGradient(
                listOf(
                    Color.Transparent,
                    p.secondary.copy(alpha = 0.05f),
                    p.secondary.copy(alpha = 0.55f * mood + 0.15f),
                    p.primary.copy(alpha = 0.85f * mood + 0.10f),
                    Color.Transparent
                ),
                center = Offset(cx, cy)
            ),
            startAngle = 0f, sweepAngle = 360f, useCenter = false,
            topLeft = Offset(cx - r * 0.94f, cy - r * 0.94f),
            size = Size(r * 1.88f, r * 1.88f),
            style = Stroke(width = r * 0.05f)
        )
    }
    rotate(spinBack, Offset(cx, cy)) {
        drawArc(
            color = p.accent.copy(alpha = 0.30f * mood + 0.06f),
            startAngle = 0f, sweepAngle = 240f, useCenter = false,
            topLeft = Offset(cx - r * 0.80f, cy - r * 0.80f),
            size = Size(r * 1.60f, r * 1.60f),
            style = Stroke(width = r * 0.016f)
        )
    }
}

private fun DrawScope.drawSpectrum(
    cx: Float, cy: Float, r: Float, p: JimiPalette,
    amp: Float, level: Float, spin: Float
) {
    val bars = 48
    val base = r * 0.755f
    for (i in 0 until bars) {
        val frac = i.toFloat() / bars
        val ang = frac * 6.2831f
        val noise = (sin(i * 1.63f + spin * 0.02f) * 0.5f + 0.5f) *
            (sin(i * 0.41f - spin * 0.01f) * 0.5f + 0.5f)
        val h = r * (0.02f + 0.16f * amp * noise + 0.06f * level * noise)
        drawLine(
            color = (if (frac < 0.5f) p.secondary else p.primary).copy(alpha = 0.42f * amp + 0.08f),
            start = Offset(cx + cos(ang) * base, cy + sin(ang) * base),
            end = Offset(cx + cos(ang) * (base + h), cy + sin(ang) * (base + h)),
            strokeWidth = r * 0.010f
        )
    }
}

/** Liquid core, strictly clipped to the nucleus circle — no straight edges. */
private fun DrawScope.drawCore(
    cx: Float, cy: Float, r: Float, p: JimiPalette,
    breathe: Float, wave: Float, amp: Float, phase: Phase, drawLiquid: Boolean
) {
    val rr = r * breathe
    val oval = Path().apply { addOval(Rect(cx - rr, cy - rr, cx + rr, cy + rr)) }

    drawCircle(
        brush = Brush.radialGradient(
            0f to p.bgMid,
            1f to p.bgTop,
            center = Offset(cx - rr * 0.25f, cy - rr * 0.3f),
            radius = rr * 1.6f
        ),
        radius = rr, center = Offset(cx, cy)
    )

    // Idle orb: no liquid wave at all — just the still core above.
    if (!drawLiquid) {
        if (phase == Phase.ERROR) {
            drawCircle(
                color = Color(0xFFFF6B81).copy(alpha = 0.22f),
                radius = rr, center = Offset(cx, cy)
            )
        }
        return
    }

    clipPath(oval) {
        val steps = 36
        val liquid = Path()
        val top = cy - rr
        liquid.moveTo(cx - rr, cy + rr)
        for (i in 0..steps) {
            val x = cx - rr + (2 * rr) * (i.toFloat() / steps)
            val y = top + rr * (1.05f - 0.22f * amp) +
                sin((i.toFloat() / steps) * 6.2831f * 1.3f + wave) * rr * 0.085f * amp +
                sin((i.toFloat() / steps) * 6.2831f * 2.9f - wave * 0.8f) * rr * 0.045f * amp
            liquid.lineTo(x, y)
        }
        liquid.lineTo(cx + rr, cy + rr)
        liquid.close()

        drawPath(
            path = liquid,
            brush = Brush.verticalGradient(
                listOf(
                    p.secondary.copy(alpha = 0.50f + 0.35f * amp),
                    p.primary.copy(alpha = 0.70f + 0.25f * amp),
                    p.accent.copy(alpha = 0.55f + 0.30f * amp)
                ),
                startY = top, endY = cy + rr
            )
        )
    }

    if (phase == Phase.ERROR) {
        drawCircle(
            color = Color(0xFFFF6B81).copy(alpha = 0.22f),
            radius = rr, center = Offset(cx, cy)
        )
    }
}

private fun DrawScope.drawRim(cx: Float, cy: Float, r: Float, p: JimiPalette, amp: Float) {
    drawCircle(
        brush = Brush.verticalGradient(
            listOf(
                Color.White.copy(alpha = 0.34f),
                Color.Transparent,
                p.accent.copy(alpha = 0.25f * amp)
            ),
            startY = cy - r, endY = cy + r
        ),
        radius = r, center = Offset(cx, cy),
        style = Stroke(width = r * 0.035f)
    )
}

private fun DrawScope.drawSpecular(cx: Float, cy: Float, r: Float) {
    drawCircle(
        brush = Brush.radialGradient(
            0f to Color.White.copy(alpha = 0.48f),
            1f to Color.Transparent,
            center = Offset(cx - r * 0.34f, cy - r * 0.40f),
            radius = r * 0.52f
        ),
        radius = r * 0.52f,
        center = Offset(cx - r * 0.34f, cy - r * 0.40f)
    )
}

private fun DrawScope.drawSatellites(
    cx: Float, cy: Float, r: Float, p: JimiPalette, spin: Float, mood: Float
) {
    if (mood < 0.6f) return
    val count = 8
    for (i in 0 until count) {
        val a = (spin * 1.3f + i * (360f / count)) * 0.0174533f
        val orbit = r * (1.0f + 0.04f * sin(a * 2f))
        drawCircle(
            color = (if (i % 2 == 0) p.accent else p.secondary).copy(alpha = 0.8f),
            radius = r * 0.013f,
            center = Offset(cx + cos(a) * orbit, cy + sin(a) * orbit)
        )
    }
}

// ---------------------------------------------------------------- doll orb
// v6 Wave 2: Jimi-র পুতুল-মুখ। কোনো ছবি/বিটম্যাপ নয় — Canvas-এ আঁকা গোল মুখ,
// চোখ, ভ্রু, হাসি, গালের গোলাপি আভা। expression state অনুযায়ী বদলায়:
//  • SPEAKING — মুখ খোলে/বন্ধ হয় mic level অনুযায়ী
//  • LISTENING — চোখ বড় হয়, ভ্রু ওপরে ওঠে
//  • THINKING / CONNECTING / RECONNECTING — চোখ এদিক-ওদিক ঘোরে
//  • ERROR — চোখ আধা-বন্ধ, মুখ উল্টো (frown)
//  • IDLE / ENDED — শুধু breathe + blink, আর কিছু চলে না (হালকা রাখার জন্য
//    চোখ-ঘোরার loop শুধু thinking-এই চালু হয়)

private val DollSkinLight = Color(0xFFFFE7C4)
private val DollSkin = Color(0xFFF6BE8C)
private val DollHair = Color(0xFF4A2C1A)
private val DollBlush = Color(0xFFFF9FB2)
private val DollEyeDark = Color(0xFF2B1A12)
private val DollMouthDark = Color(0xFF8E3B2F)

@Composable
fun DollOrb(
    phase: Phase,
    level: Float,
    modifier: Modifier = Modifier,
    intensity: Float = 1f
) {
    val p = jimi

    // Breathe + blink: সবসময় চলে, একটাই সস্তা infinite transition।
    val t = rememberInfiniteTransition(label = "doll")
    val breathe by t.animateFloat(
        0.98f, 1.02f,
        infiniteRepeatable(tween(2800, easing = LinearEasing), RepeatMode.Reverse),
        label = "breathe"
    )
    // পলক: ~৪.২ সেকেন্ডে একবার, মাত্র ~১৫০ মিলিসেকেন্ড বন্ধ থাকে।
    val blink by t.animateFloat(
        1f, 1f,
        infiniteRepeatable(
            keyframes {
                durationMillis = 4200
                1f at 0
                1f at 3600
                0.08f at 3750
                1f at 3900
                1f at 4200
            }
        ),
        label = "blink"
    )

    // চোখ ঘোরা: শুধু ভাবার সময় চালু হয়, নইলে থেমে থাকে (IDLE হালকা)।
    val thinking = phase == Phase.THINKING ||
        phase == Phase.CONNECTING || phase == Phase.RECONNECTING
    val lookAnim = remember { Animatable(0f) }
    LaunchedEffect(thinking) {
        if (!thinking) {
            lookAnim.snapTo(0f)
            return@LaunchedEffect
        }
        while (true) {
            lookAnim.animateTo(1f, tween(900))
            lookAnim.animateTo(-1f, tween(900))
        }
    }

    val eyeScale by animateFloatAsState(
        targetValue = if (phase == Phase.LISTENING) 1.22f else 1f,
        animationSpec = tween(250),
        label = "eyeScale"
    )
    val browLift by animateFloatAsState(
        targetValue = if (phase == Phase.LISTENING) 1f else 0f,
        animationSpec = tween(250),
        label = "browLift"
    )
    val mouthOpen by animateFloatAsState(
        targetValue = if (phase == Phase.SPEAKING) level.coerceIn(0f, 1f) else 0f,
        animationSpec = tween(120),
        label = "mouthOpen"
    )
    // ERROR-তে চোখ আধা-বন্ধ থাকে।
    val eyeOpen = if (phase == Phase.ERROR) minOf(blink, 0.55f) else blink
    val glowAmp = intensity.coerceIn(0.2f, 2f)

    Box(modifier) {
        Canvas(Modifier.fillMaxSize()) {
            val cx = size.width / 2f
            val cy = size.height / 2f
            val r = size.minDimension / 2f * 0.92f
            val fr = r * 0.86f * breathe // face radius

            // বাইরের হালকা আভা (থিমের রঙে)
            drawCircle(
                brush = Brush.radialGradient(
                    0f to p.glowA.copy(alpha = 0.20f * glowAmp + 0.06f),
                    1f to Color.Transparent,
                    center = Offset(cx, cy),
                    radius = r * 1.12f
                ),
                radius = r * 1.12f,
                center = Offset(cx, cy)
            )

            // মুখ
            drawCircle(
                brush = Brush.radialGradient(
                    0f to DollSkinLight,
                    1f to DollSkin,
                    center = Offset(cx - fr * 0.25f, cy - fr * 0.30f),
                    radius = fr * 1.6f
                ),
                radius = fr, center = Offset(cx, cy)
            )

            // চুল: ওপরের ঢাকনা + কপালের দিকে হালকা বাঁকা fringe
            val hair = Path().apply {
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
            drawPath(hair, DollHair)
            // পাশের চুলের গোছা
            drawCircle(DollHair, fr * 0.11f, Offset(cx - fr * 0.94f, cy + fr * 0.12f))
            drawCircle(DollHair, fr * 0.11f, Offset(cx + fr * 0.94f, cy + fr * 0.12f))

            // গালের গোলাপি আভা
            drawCircle(DollBlush.copy(alpha = 0.55f), fr * 0.10f, Offset(cx - fr * 0.46f, cy + fr * 0.20f))
            drawCircle(DollBlush.copy(alpha = 0.55f), fr * 0.10f, Offset(cx + fr * 0.46f, cy + fr * 0.20f))

            val lookX = lookAnim.value * fr * 0.045f
            val eyeY = cy - fr * 0.02f
            val browY = cy - fr * 0.24f - browLift * fr * 0.05f

            // ভ্রু
            for (side in listOf(-1f, 1f)) {
                val bx = cx + side * fr * 0.30f
                drawArc(
                    color = DollHair,
                    startAngle = 200f, sweepAngle = 140f, useCenter = false,
                    topLeft = Offset(bx - fr * 0.11f, browY - fr * 0.07f),
                    size = Size(fr * 0.22f, fr * 0.14f),
                    style = Stroke(width = fr * 0.035f)
                )
            }

            // চোখ: সাদা + মণি + আলোর বিন্দু; পলকে উচ্চতা কমে
            for (side in listOf(-1f, 1f)) {
                val ex = cx + side * fr * 0.30f
                drawOval(
                    color = Color.White,
                    topLeft = Offset(ex - fr * 0.13f, eyeY - fr * 0.15f * eyeScale * eyeOpen),
                    size = Size(fr * 0.26f, fr * 0.30f * eyeScale * eyeOpen)
                )
                if (eyeOpen > 0.25f) {
                    drawCircle(
                        color = DollEyeDark,
                        radius = fr * 0.065f * eyeScale,
                        center = Offset(ex + lookX, eyeY + fr * 0.01f)
                    )
                    drawCircle(
                        color = Color.White,
                        radius = fr * 0.022f,
                        center = Offset(ex + lookX - fr * 0.025f, eyeY - fr * 0.025f)
                    )
                }
            }

            // নাক: ছোট বিন্দু
            drawCircle(DollSkin.copy(alpha = 0.9f), fr * 0.018f, Offset(cx, cy + fr * 0.14f))

            // মুখ
            val mouthY = cy + fr * 0.32f
            when {
                phase == Phase.ERROR -> {
                    // উল্টো হাসি (frown)
                    drawArc(
                        color = DollMouthDark,
                        startAngle = 195f, sweepAngle = 150f, useCenter = false,
                        topLeft = Offset(cx - fr * 0.13f, mouthY - fr * 0.06f),
                        size = Size(fr * 0.26f, fr * 0.16f),
                        style = Stroke(width = fr * 0.035f)
                    )
                }
                phase == Phase.THINKING -> {
                    // ভাবনার সময় ছোট সোজা দাগ
                    drawLine(
                        color = DollMouthDark,
                        start = Offset(cx - fr * 0.07f, mouthY),
                        end = Offset(cx + fr * 0.07f, mouthY),
                        strokeWidth = fr * 0.035f
                    )
                }
                mouthOpen > 0.05f -> {
                    // কথা বলার সময় খোলা মুখ — level অনুযায়ী বড়/ছোট হয়
                    drawOval(
                        color = DollMouthDark,
                        topLeft = Offset(
                            cx - fr * 0.09f,
                            mouthY - fr * (0.03f + 0.11f * mouthOpen)
                        ),
                        size = Size(fr * 0.18f, fr * (0.06f + 0.22f * mouthOpen))
                    )
                }
                else -> {
                    // হাসি
                    drawArc(
                        color = DollMouthDark,
                        startAngle = 15f, sweepAngle = 150f, useCenter = false,
                        topLeft = Offset(cx - fr * 0.14f, mouthY - fr * 0.10f),
                        size = Size(fr * 0.28f, fr * 0.20f),
                        style = Stroke(width = fr * 0.035f)
                    )
                }
            }

            // ERROR-তে হালকা লাল আভা
            if (phase == Phase.ERROR) {
                drawCircle(
                    color = Color(0xFFFF6B81).copy(alpha = 0.16f),
                    radius = fr, center = Offset(cx, cy)
                )
            }

            // কাচের কিনারা
            drawCircle(
                color = Color.White.copy(alpha = 0.28f),
                radius = fr,
                center = Offset(cx, cy),
                style = Stroke(width = fr * 0.03f)
            )
        }
    }
}
