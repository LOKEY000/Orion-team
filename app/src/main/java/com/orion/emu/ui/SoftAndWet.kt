package com.orion.emu.ui

import android.provider.Settings
import android.view.View
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.orion.emu.R
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * "Soft & Wet" visual theme engine inspired by JoJolion:
 * - High-contrast Obsidian or Coastal Stand wallpaper behind frosted sea-teal UI surfaces
 * - Glacier-aqua primary accents with Joestar gold focal stars and porcelain typography
 * - Gently drifting optical soap bubbles with intensity scaling, touch-to-pop liquid acoustics, and swipe trails
 */

internal object SoftWetPalette {
    val Night = Color(0xFF040B12)
    val CoastalNight = Color(0xFF061923)
    val Porcelain = Color(0xFFF2F8FA)
    val Aqua = Color(0xFF9EE6F4)
    val AquaLight = Color(0xFFD6F6FC)
    val AquaDeep = Color(0xFF72CBE0)
    val Gold = Color(0xFFF4CD56)
    val SoapRose = Color(0xFFF4C6E4)
    val DeepInk = Color(0xFF071A24)
    val Ink = Color(0xFFF2F8FA)
    val InkSoft = Color(0xCCCBE2EA)
    val InkFaint = Color(0x8893B9C7)
    val CardBase = Color(0xAE071622)
    val SheetFill = Color(0xEE071622)
    val ThinFill = Color(0xA6071622)
    val GlassFill = Brush.verticalGradient(listOf(Color(0x1EE8FAFF), Color(0x077CD2E6)))
    val Edge = Brush.verticalGradient(listOf(Color(0x4EE0F5FB), Color(0x168AD6E8), Color(0x2AE0F5FB)))
    val AccentBrush = Brush.horizontalGradient(listOf(Aqua, AquaDeep))
}

internal val LocalSoftAndWet = compositionLocalOf<SoftAndWetState?> { null }

internal const val SOFT_WET_MAX_BUBBLES = 28
internal const val SOFT_WET_MAX_BURSTS = 16
internal const val SOFT_WET_MAX_SPARKS = 72
internal const val SOFT_WET_AMBIENT_COUNT = 11

internal fun softWetTargetAmbientCount(intensity: Float): Int =
    (SOFT_WET_AMBIENT_COUNT * intensity.coerceIn(BUBBLE_INTENSITY_MIN, BUBBLE_INTENSITY_MAX)).roundToInt().coerceIn(3, 24)

internal data class SoapBubble(
    var x: Float,
    var y: Float,
    var vx: Float,
    var vy: Float,
    var radius: Float,
    var fusedRatio: Float,
    var fusedAngle: Float,
    var starPhase: Float,
    var starSpin: Float,
    var wobblePhase: Float,
    var alpha: Float,
    var life: Float,
    var maxLife: Float,
    var ambient: Boolean,
    val hasStar: Boolean,
)

internal data class PlunderBurst(
    val x: Float,
    val y: Float,
    val maxRadius: Float,
    var age: Float,
    val duration: Float,
)

internal data class SoapMist(
    var x: Float,
    var y: Float,
    var vx: Float,
    var vy: Float,
    var size: Float,
    var age: Float,
    val duration: Float,
    val color: Color,
)

@Stable
internal class SoftAndWetState {
    val bubbles = mutableListOf<SoapBubble>()
    val bursts = mutableListOf<PlunderBurst>()
    val sparks = mutableListOf<SoapMist>()

    var width = 0f
    var height = 0f
    var density = 2.5f
    var intensity by mutableFloatStateOf(BUBBLE_INTENSITY_DEFAULT)
    var pointerX = 0.5f
    var pointerY = 0.5f
    var smoothParallaxX by mutableFloatStateOf(0f)
    var smoothParallaxY by mutableFloatStateOf(0f)

    var pressing = false
    var pressDownX = 0f
    var pressDownY = 0f
    var pressLastX = 0f
    var pressLastY = 0f
    var pressMoved = false

    private var seedCounter = 0x5A3F19
    private var trailDistance = 0f

    fun nextRng(): Random {
        seedCounter = seedCounter * 1664525 + 1013904223
        return Random(seedCounter)
    }

    fun syncIntensity(value: Float) {
        val clamped = clampBubbleIntensity(value)
        intensity = clamped
        if (width <= 1f || height <= 1f) return
        val target = softWetTargetAmbientCount(clamped)
        var current = bubbles.count { it.ambient }
        if (current < target) {
            val rng = nextRng()
            val needed = target - current
            repeat(needed) { idx ->
                bubbles += createAmbientBubble(
                    width = width,
                    height = height,
                    rng = rng,
                    randomY = needed > 3,
                    initialFraction = 0.35f + 0.60f * (idx.toFloat() / needed.coerceAtLeast(1)),
                    density = density,
                )
            }
        } else if (current > target) {
            var toFade = current - target
            for (i in bubbles.indices) {
                if (toFade <= 0) break
                val b = bubbles[i]
                if (b.ambient) {
                    b.ambient = false
                    b.maxLife = b.life + 0.38f
                    toFade--
                }
            }
        }
    }

    fun ensureInitialized(w: Float, h: Float, screenDensity: Float = 2.5f, initialIntensity: Float = intensity) {
        if (w <= 1f || h <= 1f) return
        val firstInit = width <= 1f || height <= 1f
        width = w
        height = h
        density = screenDensity.coerceIn(1f, 4f)
        intensity = clampBubbleIntensity(initialIntensity)
        if (firstInit && bubbles.isEmpty()) {
            val count = softWetTargetAmbientCount(intensity)
            val rng = nextRng()
            repeat(count) { idx ->
                bubbles += createAmbientBubble(
                    width = w,
                    height = h,
                    rng = rng,
                    randomY = true,
                    initialFraction = idx.toFloat() / count.coerceAtLeast(1),
                    density = density,
                )
            }
        }
    }

    fun advance(dtRaw: Float) {
        val dt = dtRaw.coerceIn(0.001f, 0.05f)
        val targetPx = (pointerX - 0.5f) * 2f
        val targetPy = (pointerY - 0.5f) * 2f
        val lerpRate = min(1f, dt * 4.5f)
        smoothParallaxX += (targetPx - smoothParallaxX) * lerpRate
        smoothParallaxY += (targetPy - smoothParallaxY) * lerpRate

        stepSoftAndWet(
            bubbles = bubbles,
            bursts = bursts,
            sparks = sparks,
            width = width,
            height = height,
            dt = dt,
            rngProvider = ::nextRng,
            density = density,
            intensity = intensity,
        )
    }

    fun onPointerDown(x: Float, y: Float) {
        pressing = true
        pressDownX = x
        pressDownY = y
        pressLastX = x
        pressLastY = y
        pressMoved = false
        trailDistance = 0f
        if (width > 1f && height > 1f) {
            pointerX = (x / width).coerceIn(0f, 1f)
            pointerY = (y / height).coerceIn(0f, 1f)
        }
    }

    fun onPointerMove(x: Float, y: Float) {
        if (width > 1f && height > 1f) {
            pointerX = (x / width).coerceIn(0f, 1f)
            pointerY = (y / height).coerceIn(0f, 1f)
        }
        val dx = x - pressLastX
        val dy = y - pressLastY
        val dist = hypot(dx, dy)
        if (hypot(x - pressDownX, y - pressDownY) > 10f * density) {
            pressMoved = true
        }
        trailDistance += dist
        val stepThreshold = (15f / intensity.coerceIn(0.55f, 1.85f)) * density
        if (trailDistance >= stepThreshold) {
            trailDistance = 0f
            spawnTrailBubble(bubbles, sparks, x, y, dx, dy, nextRng(), density, intensity)
        }
        pressLastX = x
        pressLastY = y
    }

    fun onPointerUp(x: Float, y: Float, consumed: Boolean = false, popCue: ((Feel.Cue, Int) -> Unit)? = null) {
        pressing = false
        if (!pressMoved) {
            val hitIndex = hitTestBubble(bubbles, x, y, density)
            if (hitIndex >= 0) {
                val popped = bubbles.removeAt(hitIndex)
                val pitchVariant = when {
                    popped.radius >= 17f * density -> 0
                    popped.radius >= 11.5f * density -> 1
                    else -> 2
                }
                bursts += PlunderBurst(
                    x = popped.x,
                    y = popped.y,
                    maxRadius = max(24f * density, popped.radius * 2.2f),
                    age = 0f,
                    duration = 0.46f,
                )
                val mistCount = (7 + 3 * intensity).roundToInt().coerceIn(5, 14)
                spawnBurstMist(sparks, popped.x, popped.y, count = mistCount, rng = nextRng(), density = density, intensity = intensity)
                if (popped.ambient && width > 1f && height > 1f && bubbles.count { it.ambient } < softWetTargetAmbientCount(intensity)) {
                    bubbles += createAmbientBubble(width, height, nextRng(), randomY = false, density = density)
                }
                if (!consumed) popCue?.invoke(Feel.Cue.BUBBLE_POP, pitchVariant)
            } else if (!consumed) {
                spawnBurstForTap(bubbles, bursts, sparks, x, y, nextRng(), density, intensity)
                popCue?.invoke(Feel.Cue.BUBBLE_SPAWN, 0)
            }
        }
    }

    fun onPointerCancel() {
        pressing = false
    }
}

internal fun createAmbientBubble(
    width: Float,
    height: Float,
    rng: Random,
    randomY: Boolean = false,
    initialFraction: Float = 0.5f,
    density: Float = 1f,
): SoapBubble {
    val radius = (rng.nextFloat() * 14f + 9f) * density
    val x = rng.nextFloat() * width
    val y = if (randomY) height * (0.06f + 0.90f * initialFraction) else height + radius * 2.4f
    return SoapBubble(
        x = x,
        y = y,
        vx = (rng.nextFloat() - 0.5f) * 6f * density,
        vy = -(rng.nextFloat() * 10f + 9f) * density,
        radius = radius,
        fusedRatio = if (rng.nextFloat() < 0.36f) (rng.nextFloat() * 0.16f + 0.44f) else 0f,
        fusedAngle = rng.nextFloat() * (PI * 2.0).toFloat(),
        starPhase = rng.nextFloat() * (PI * 2.0).toFloat(),
        starSpin = (rng.nextFloat() - 0.5f) * 0.7f,
        wobblePhase = rng.nextFloat() * (PI * 2.0).toFloat(),
        alpha = rng.nextFloat() * 0.24f + 0.62f,
        life = 0f,
        maxLife = 999f,
        ambient = true,
        hasStar = rng.nextFloat() < 0.42f,
    )
}

internal fun hitTestBubble(bubbles: List<SoapBubble>, x: Float, y: Float, density: Float = 1f): Int {
    var bestIdx = -1
    var bestDist = Float.MAX_VALUE
    for (i in bubbles.indices.reversed()) {
        val b = bubbles[i]
        val hitRadius = max(16f * density, b.radius * 1.45f)
        val dist = hypot(x - b.x, y - b.y)
        if (dist <= hitRadius && dist < bestDist) {
            bestDist = dist
            bestIdx = i
        }
    }
    return bestIdx
}

internal fun spawnBurstForTap(
    bubbles: MutableList<SoapBubble>,
    bursts: MutableList<PlunderBurst>,
    sparks: MutableList<SoapMist>,
    x: Float,
    y: Float,
    rng: Random,
    density: Float = 1f,
    intensity: Float = BUBBLE_INTENSITY_DEFAULT,
) {
    bursts += PlunderBurst(x = x, y = y, maxRadius = 22f * density, age = 0f, duration = 0.38f)
    val mistCount = (4 + 2 * intensity).roundToInt().coerceIn(3, 10)
    spawnBurstMist(sparks, x, y, count = mistCount, rng = rng, density = density, intensity = intensity)
    val radius = (rng.nextFloat() * 6f + 7f) * density
    bubbles += SoapBubble(
        x = x + (rng.nextFloat() - 0.5f) * 8f * density,
        y = y - 4f * density,
        vx = (rng.nextFloat() - 0.5f) * 14f * density,
        vy = -(rng.nextFloat() * 14f + 14f) * density,
        radius = radius,
        fusedRatio = if (rng.nextFloat() < 0.4f) 0.50f else 0f,
        fusedAngle = rng.nextFloat() * (PI * 2.0).toFloat(),
        starPhase = rng.nextFloat() * (PI * 2.0).toFloat(),
        starSpin = (rng.nextFloat() - 0.5f) * 1.4f,
        wobblePhase = rng.nextFloat() * (PI * 2.0).toFloat(),
        alpha = 0.84f,
        life = 0f,
        maxLife = rng.nextFloat() * 1.8f + 2.6f,
        ambient = false,
        hasStar = rng.nextFloat() < 0.5f,
    )
    if (intensity >= 1.5f) {
        bubbles += SoapBubble(
            x = x + (rng.nextFloat() - 0.5f) * 18f * density,
            y = y - 10f * density,
            vx = (rng.nextFloat() - 0.5f) * 18f * density,
            vy = -(rng.nextFloat() * 12f + 12f) * density,
            radius = (rng.nextFloat() * 3.5f + 4.5f) * density,
            fusedRatio = 0f,
            fusedAngle = rng.nextFloat() * (PI * 2.0).toFloat(),
            starPhase = rng.nextFloat() * (PI * 2.0).toFloat(),
            starSpin = 0.9f,
            wobblePhase = rng.nextFloat() * (PI * 2.0).toFloat(),
            alpha = 0.72f,
            life = 0f,
            maxLife = rng.nextFloat() * 1.2f + 1.8f,
            ambient = false,
            hasStar = false,
        )
    }
    clampSoftWetParticles(bubbles, bursts, sparks, intensity)
}

internal fun spawnTrailBubble(
    bubbles: MutableList<SoapBubble>,
    sparks: MutableList<SoapMist>,
    x: Float,
    y: Float,
    dx: Float,
    dy: Float,
    rng: Random,
    density: Float = 1f,
    intensity: Float = BUBBLE_INTENSITY_DEFAULT,
) {
    val speed = hypot(dx, dy).coerceAtLeast(1f)
    val orthoX = -(dy / speed)
    val orthoY = dx / speed
    val kick = (rng.nextFloat() - 0.5f) * 14f * density
    bubbles += SoapBubble(
        x = x + (rng.nextFloat() - 0.5f) * 5f * density,
        y = y + (rng.nextFloat() - 0.5f) * 5f * density,
        vx = orthoX * kick,
        vy = orthoY * kick - (12f + rng.nextFloat() * 9f) * density,
        radius = (rng.nextFloat() * 4.0f + 3.8f) * density,
        fusedRatio = 0f,
        fusedAngle = rng.nextFloat() * (PI * 2.0).toFloat(),
        starPhase = rng.nextFloat() * (PI * 2.0).toFloat(),
        starSpin = 0.8f,
        wobblePhase = rng.nextFloat() * (PI * 2.0).toFloat(),
        alpha = 0.72f,
        life = 0f,
        maxLife = rng.nextFloat() * 1.0f + 1.2f,
        ambient = false,
        hasStar = false,
    )
    sparks += SoapMist(
        x = x,
        y = y,
        vx = (rng.nextFloat() - 0.5f) * 10f * density,
        vy = ((rng.nextFloat() - 0.5f) * 10f - 4f) * density,
        size = (rng.nextFloat() * 1.3f + 1.2f) * density,
        age = 0f,
        duration = 0.36f,
        color = SoftWetPalette.Aqua,
    )
    clampSoftWetParticles(bubbles, null, sparks, intensity)
}

internal fun spawnBurstMist(
    sparks: MutableList<SoapMist>,
    x: Float,
    y: Float,
    count: Int,
    rng: Random,
    density: Float = 1f,
    intensity: Float = BUBBLE_INTENSITY_DEFAULT,
) {
    val palette = listOf(SoftWetPalette.Aqua, SoftWetPalette.Porcelain, SoftWetPalette.Gold, SoftWetPalette.SoapRose)
    repeat(count) { idx ->
        val angle = (idx.toFloat() / count) * (PI * 2.0).toFloat() + (rng.nextFloat() - 0.5f) * 0.4f
        val speed = 48f * density * (0.45f + rng.nextFloat() * 0.75f)
        sparks += SoapMist(
            x = x,
            y = y,
            vx = cos(angle) * speed,
            vy = sin(angle) * speed,
            size = (rng.nextFloat() * 1.4f + 1.1f) * density,
            age = 0f,
            duration = 0.44f * (0.85f + rng.nextFloat() * 0.3f),
            color = palette[idx % palette.size],
        )
    }
    clampSoftWetParticles(null, null, sparks, intensity)
}

internal fun clampSoftWetParticles(
    bubbles: MutableList<SoapBubble>?,
    bursts: MutableList<PlunderBurst>?,
    sparks: MutableList<SoapMist>?,
    intensity: Float = BUBBLE_INTENSITY_DEFAULT,
) {
    val scale = max(0.6f, intensity)
    val maxBubbles = (SOFT_WET_MAX_BUBBLES * scale).roundToInt().coerceIn(14, 52)
    val maxBursts = (SOFT_WET_MAX_BURSTS * scale).roundToInt().coerceIn(8, 28)
    val maxSparks = (SOFT_WET_MAX_SPARKS * scale).roundToInt().coerceIn(32, 128)
    if (bubbles != null) {
        while (bubbles.size > maxBubbles) {
            val nonAmbient = bubbles.indexOfFirst { !it.ambient }
            bubbles.removeAt(if (nonAmbient >= 0) nonAmbient else 0)
        }
    }
    if (bursts != null) {
        while (bursts.size > maxBursts) bursts.removeAt(0)
    }
    if (sparks != null) {
        while (sparks.size > maxSparks) sparks.removeAt(0)
    }
}

internal fun stepSoftAndWet(
    bubbles: MutableList<SoapBubble>,
    bursts: MutableList<PlunderBurst>,
    sparks: MutableList<SoapMist>,
    width: Float,
    height: Float,
    dt: Float,
    rngProvider: () -> Random,
    density: Float = 1f,
    intensity: Float = BUBBLE_INTENSITY_DEFAULT,
) {
    val speedScale = 0.78f + 0.32f * clampBubbleIntensity(intensity)
    val targetAmbient = softWetTargetAmbientCount(intensity)
    var ambientCount = bubbles.count { it.ambient }

    var i = bubbles.lastIndex
    while (i >= 0) {
        val b = bubbles[i]
        b.life += dt
        b.wobblePhase += dt * 1.6f * speedScale
        b.starPhase += b.starSpin * dt * speedScale
        b.x += (b.vx + sin(b.wobblePhase) * 5f * density) * dt * speedScale
        b.y += b.vy * dt * speedScale
        if (!b.ambient) {
            b.vx *= (1f - min(0.9f, dt * 1.4f))
        }
        val offscreenTop = height > 1f && b.y < -b.radius * 3f
        val expired = !b.ambient && b.life >= b.maxLife
        if (offscreenTop || expired) {
            if (b.ambient && width > 1f && height > 1f && ambientCount <= targetAmbient) {
                bubbles[i] = createAmbientBubble(width, height, rngProvider(), randomY = false, density = density)
            } else {
                if (b.ambient) ambientCount--
                if (expired && !offscreenTop && !b.ambient) {
                    bursts += PlunderBurst(b.x, b.y, b.radius * 1.8f, age = 0f, duration = 0.34f)
                }
                bubbles.removeAt(i)
            }
        } else if (width > 1f) {
            if (b.x < -b.radius * 2f) b.x = width + b.radius * 1.5f
            if (b.x > width + b.radius * 2f) b.x = -b.radius * 1.5f
        }
        i--
    }

    var j = bursts.lastIndex
    while (j >= 0) {
        val burst = bursts[j]
        burst.age += dt
        if (burst.age >= burst.duration) bursts.removeAt(j)
        j--
    }

    var k = sparks.lastIndex
    while (k >= 0) {
        val s = sparks[k]
        s.age += dt
        s.x += s.vx * dt
        s.y += s.vy * dt
        s.vx *= (1f - min(0.9f, dt * 3.0f))
        s.vy *= (1f - min(0.9f, dt * 3.0f))
        if (s.age >= s.duration) sparks.removeAt(k)
        k--
    }
    clampSoftWetParticles(bubbles, bursts, sparks, intensity)
}

internal fun starPathPoints(centerX: Float, centerY: Float, outerR: Float, innerR: Float, rotationRad: Float): List<Offset> {
    val pts = ArrayList<Offset>(10)
    val step = (PI / 5.0).toFloat()
    var angle = (-PI / 2.0).toFloat() + rotationRad
    for (idx in 0 until 10) {
        val r = if (idx % 2 == 0) outerR else innerR
        pts += Offset(centerX + cos(angle) * r, centerY + sin(angle) * r)
        angle += step
    }
    return pts
}

private fun DrawScope.drawJoestarStar(
    path: Path,
    center: Offset,
    outerRadius: Float,
    rotationRad: Float,
    fillColor: Color,
    strokeColor: Color? = null,
    strokeWidth: Float = 1.2f,
) {
    path.reset()
    val pts = starPathPoints(center.x, center.y, outerRadius, outerRadius * 0.37f, rotationRad)
    path.moveTo(pts[0].x, pts[0].y)
    for (i in 1 until pts.size) path.lineTo(pts[i].x, pts[i].y)
    path.close()
    drawPath(path, fillColor)
    if (strokeColor != null) {
        drawPath(path, strokeColor, style = Stroke(width = strokeWidth, join = StrokeJoin.Round))
    }
}

private fun DrawScope.drawOpticalBubble(
    path: Path,
    center: Offset,
    radius: Float,
    alpha: Float,
    starRotation: Float,
    hasStar: Boolean,
) {
    if (radius <= 1f || alpha <= 0.01f) return
    val a = alpha.coerceIn(0f, 1f)

    // Refractive dark optical glass interior (subtle light center -> thin cyan & soap-rose rim)
    drawCircle(
        brush = Brush.radialGradient(
            0f to Color.White.copy(alpha = 0.03f * a),
            0.66f to SoftWetPalette.AquaDeep.copy(alpha = 0.06f * a),
            0.90f to SoftWetPalette.Aqua.copy(alpha = 0.16f * a),
            1f to SoftWetPalette.SoapRose.copy(alpha = 0.21f * a),
            center = Offset(center.x - radius * 0.22f, center.y - radius * 0.22f),
            radius = radius,
        ),
        radius = radius,
        center = center,
    )

    // Subtle delicate Joestar star reflection inside select bubbles
    if (hasStar && radius >= 10f) {
        drawJoestarStar(
            path = path,
            center = Offset(center.x + radius * 0.05f, center.y + radius * 0.05f),
            outerRadius = radius * 0.27f,
            rotationRad = starRotation,
            fillColor = SoftWetPalette.Gold.copy(alpha = 0.48f * a),
        )
    }

    // Crisp Fresnel rim stroke (porcelain pearl -> aqua -> faint soap rose -> sky)
    drawCircle(
        brush = Brush.linearGradient(
            0f to SoftWetPalette.Porcelain.copy(alpha = 0.85f * a),
            0.40f to SoftWetPalette.Aqua.copy(alpha = 0.58f * a),
            0.72f to SoftWetPalette.SoapRose.copy(alpha = 0.42f * a),
            1f to SoftWetPalette.Aqua.copy(alpha = 0.68f * a),
            start = Offset(center.x - radius, center.y - radius),
            end = Offset(center.x + radius, center.y + radius),
        ),
        radius = radius,
        center = center,
        style = Stroke(width = max(1.0f, radius * 0.044f)),
    )

    // Soft windowpane specular highlight arc + crisp upper-left catchlight dot
    val inset = radius * 0.22f
    val arcRect = Rect(
        center.x - radius + inset,
        center.y - radius + inset,
        center.x + radius - inset,
        center.y + radius - inset,
    )
    drawArc(
        color = Color.White.copy(alpha = 0.84f * a),
        startAngle = 207f,
        sweepAngle = 54f,
        useCenter = false,
        topLeft = arcRect.topLeft,
        size = arcRect.size,
        style = Stroke(width = max(1.1f, radius * 0.072f), cap = StrokeCap.Round),
    )
    drawCircle(
        color = Color.White.copy(alpha = 0.90f * a),
        radius = max(1.2f, radius * 0.06f),
        center = Offset(center.x - radius * 0.42f, center.y - radius * 0.42f),
    )
}

@Composable
internal fun rememberSoftAndWetState(): SoftAndWetState = remember { SoftAndWetState() }

internal fun Modifier.softAndWetPointer(state: SoftAndWetState, view: View?): Modifier = pointerInput(state) {
    awaitPointerEventScope {
        var activeId: Long? = null
        var sawConsumed = false
        while (true) {
            // Final pass runs after interactive buttons/cards handle clicks in Main pass so UI clicks never play conflicting bubble sounds.
            val event = awaitPointerEvent(PointerEventPass.Final)
            val tracked = activeId?.let { id -> event.changes.firstOrNull { it.id.value == id } } ?: event.changes.firstOrNull()
            if (tracked == null) continue
            when (event.type) {
                PointerEventType.Press -> if (tracked.pressed && !tracked.previousPressed) {
                    activeId = tracked.id.value
                    sawConsumed = tracked.isConsumed
                    state.onPointerDown(tracked.position.x, tracked.position.y)
                }
                PointerEventType.Move -> if (tracked.pressed) {
                    if (tracked.isConsumed) sawConsumed = true
                    state.onPointerMove(tracked.position.x, tracked.position.y)
                }
                PointerEventType.Release -> if (!tracked.pressed && event.changes.none { it.pressed }) {
                    val consumed = sawConsumed || tracked.isConsumed
                    activeId = null
                    sawConsumed = false
                    state.onPointerUp(tracked.position.x, tracked.position.y, consumed = consumed) { cue, pitch ->
                        view?.let { v -> Feel.play(v, cue, pitch) }
                    }
                }
                PointerEventType.Exit -> if (event.changes.none { it.pressed }) {
                    activeId = null
                    sawConsumed = false
                    state.onPointerCancel()
                }
            }
        }
    }
}

@Composable
internal fun SoftAndWetBackdrop(
    state: SoftAndWetState?,
    wallpaper: SoftWetWallpaper,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val still = remember {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    LaunchedEffect(still, state) {
        if (still || state == null) return@LaunchedEffect
        var last = 0L
        while (true) {
            withFrameNanos { now ->
                val dt = if (last == 0L) 0.016f else (now - last) / 1e9f
                last = now
                state.advance(dt)
            }
        }
    }

    val drawableRes = when (wallpaper) {
        SoftWetWallpaper.OBSIDIAN -> R.drawable.soft_wet_obsidian
        SoftWetWallpaper.COASTAL -> R.drawable.soft_wet_coastal
    }
    val px = (state?.smoothParallaxX ?: 0f) * 10f
    val py = (state?.smoothParallaxY ?: 0f) * 8f

    Box(modifier.fillMaxSize().background(if (wallpaper == SoftWetWallpaper.COASTAL) SoftWetPalette.CoastalNight else SoftWetPalette.Night)) {
        Image(
            painter = painterResource(drawableRes),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            alignment = Alignment.TopCenter,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = 1.04f
                    scaleY = 1.04f
                    translationX = px
                    translationY = py
                }
                .then(if (wallpaper == SoftWetWallpaper.COASTAL) Modifier.blur(2.dp) else Modifier.blur(1.dp)),
        )
        Box(
            Modifier
                .fillMaxSize()
                .drawWithCache {
                    val scrim = if (wallpaper == SoftWetWallpaper.COASTAL) {
                        Brush.verticalGradient(
                            0f to Color(0x30051822),
                            0.40f to Color(0x88051822),
                            0.78f to Color(0xDB04121B),
                            1f to Color(0xF0041018),
                        )
                    } else {
                        Brush.verticalGradient(
                            0f to Color(0x28040B12),
                            0.38f to Color(0x8E040D15),
                            0.76f to Color(0xD6040B12),
                            1f to Color(0xF003090F),
                        )
                    }
                    onDrawBehind { drawRect(scrim) }
                },
        )
    }
}

@Composable
internal fun SoftAndWetForeground(
    state: SoftAndWetState,
    bubblesEnabled: Boolean,
    intensity: Float = BUBBLE_INTENSITY_DEFAULT,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val still = remember {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    LaunchedEffect(state, intensity) {
        state.syncIntensity(intensity)
    }
    if (!bubblesEnabled || still) return
    val frame = remember { mutableLongStateOf(0L) }
    LaunchedEffect(state) {
        while (true) {
            withFrameNanos { frame.longValue = it }
        }
    }

    val starPath = remember { Path() }
    val alphaScale = (0.76f + 0.24f * min(1.3f, intensity)).coerceIn(0.68f, 1.04f)

    Canvas(modifier.fillMaxSize()) {
        val tick = frame.longValue
        @Suppress("UNUSED_VARIABLE")
        val keepAlive = tick
        state.ensureInitialized(size.width, size.height, density, intensity)

        // Gently floating ambient & interaction bubbles
        for (b in state.bubbles) {
            val enter = (b.life / 0.35f).coerceIn(0f, 1f)
            val exit = if (b.ambient) 1f else ((b.maxLife - b.life) / 0.35f).coerceIn(0f, 1f)
            val alpha = (b.alpha * min(enter, exit) * alphaScale).coerceIn(0f, 1f)
            val center = Offset(b.x, b.y)
            drawOpticalBubble(starPath, center, b.radius, alpha, b.starPhase, b.hasStar)
            if (b.fusedRatio > 0f) {
                val fRadius = b.radius * b.fusedRatio
                val offsetDist = b.radius * 0.72f
                val fAngle = b.fusedAngle + b.starPhase * 0.25f
                drawOpticalBubble(
                    path = starPath,
                    center = Offset(center.x + cos(fAngle) * offsetDist, center.y + sin(fAngle) * offsetDist),
                    radius = fRadius,
                    alpha = alpha * 0.88f,
                    starRotation = -b.starPhase,
                    hasStar = false,
                )
            }
        }

        // Quiet optical tap shockwave ring
        for (burst in state.bursts) {
            val t = (burst.age / burst.duration).coerceIn(0f, 1f)
            val ease = 1f - (1f - t) * (1f - t) * (1f - t)
            val fade = 1f - t
            drawCircle(
                color = SoftWetPalette.Aqua.copy(alpha = 0.78f * fade),
                radius = burst.maxRadius * (0.22f + 0.78f * ease),
                center = Offset(burst.x, burst.y),
                style = Stroke(width = 1.4.dp.toPx() * fade),
            )
        }

        // Fine fading soap mist droplets
        for (s in state.sparks) {
            val t = (s.age / s.duration).coerceIn(0f, 1f)
            drawCircle(
                color = s.color.copy(alpha = (1f - t) * 0.82f),
                radius = s.size * (1f - 0.38f * t),
                center = Offset(s.x, s.y),
            )
        }
    }
}

/** Crisp 5-pointed Joestar Star crest used beside Soft & Wet section headers. */
@Composable
internal fun SoftWetStarMark(modifier: Modifier = Modifier) {
    val starPath = remember { Path() }
    Canvas(modifier) {
        val c = Offset(size.width * 0.5f, size.height * 0.5f)
        val r = min(size.width, size.height) * 0.45f
        drawJoestarStar(
            path = starPath,
            center = c,
            outerRadius = r,
            rotationRad = 0f,
            fillColor = SoftWetPalette.Gold.copy(alpha = 0.90f),
        )
    }
}

/** Lightweight static Stand backdrop for secondary activities like LaunchScreen & ControlsEditor. */
internal fun DrawScope.drawSoftWetNightSky(wallpaper: SoftWetWallpaper) {
    val topColor = if (wallpaper == SoftWetWallpaper.COASTAL) SoftWetPalette.CoastalNight else SoftWetPalette.Night
    val glowColor = if (wallpaper == SoftWetWallpaper.COASTAL) SoftWetPalette.AquaDeep else SoftWetPalette.Aqua
    drawRect(
        Brush.verticalGradient(
            0f to topColor,
            0.55f to Color(0xFF081B29),
            1f to Color(0xFF040D15),
        ),
    )
    val c = Offset(size.width * 0.5f, size.height * 0.30f)
    val minDim = min(size.width, size.height)
    drawCircle(
        Brush.radialGradient(
            0f to glowColor.copy(alpha = 0.16f),
            0.6f to Color.Transparent,
            center = c,
            radius = minDim * 0.65f,
        ),
        radius = minDim * 0.65f,
        center = c,
    )
    val p = Path()
    drawOpticalBubble(p, Offset(size.width * 0.78f, size.height * 0.25f), 20.dp.toPx(), 0.55f, 0.2f, true)
    drawOpticalBubble(p, Offset(size.width * 0.22f, size.height * 0.72f), 14.dp.toPx(), 0.46f, -0.3f, false)
}
