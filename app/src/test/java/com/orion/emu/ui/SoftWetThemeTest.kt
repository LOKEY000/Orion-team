package com.orion.emu.ui

import com.orion.emu.widget.GlassPainter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SoftWetThemeTest {
    @Test
    fun lookWallpaperAndIntensityKeysResolveAndClampCleanly() {
        assertEquals(OrionLook.ORION, OrionLook.fromKey("orion"))
        assertEquals(OrionLook.M3_EXPRESSIVE, OrionLook.fromKey("m3_expressive"))
        assertEquals(OrionLook.SOFT_AND_WET, OrionLook.fromKey("soft_wet"))
        assertEquals(OrionLook.ORION, OrionLook.fromKey("unknown"))
        assertEquals(OrionLook.ORION, OrionLook.fromKey(null))

        assertEquals(SoftWetWallpaper.OBSIDIAN, SoftWetWallpaper.fromKey("obsidian"))
        assertEquals(SoftWetWallpaper.COASTAL, SoftWetWallpaper.fromKey("coastal"))
        assertEquals(SoftWetWallpaper.OBSIDIAN, SoftWetWallpaper.fromKey("other"))
        assertEquals(SoftWetWallpaper.OBSIDIAN, SoftWetWallpaper.fromKey(null))

        assertEquals(BUBBLE_INTENSITY_MIN, clampBubbleIntensity(0.0f), 0.0001f)
        assertEquals(BUBBLE_INTENSITY_MAX, clampBubbleIntensity(4.0f), 0.0001f)
        assertEquals(BUBBLE_INTENSITY_DEFAULT, clampBubbleIntensity(1.0f), 0.0001f)
        assertTrue(softWetTargetAmbientCount(0.25f) < softWetTargetAmbientCount(1.0f))
        assertTrue(softWetTargetAmbientCount(1.0f) < softWetTargetAmbientCount(2.0f))
    }

    @Test
    fun softAndWetBubblesScaleWithIntensityRespectConsumedTouchesAndStayBounded() {
        val state = SoftAndWetState()
        state.ensureInitialized(1080f, 2400f, screenDensity = 3f, initialIntensity = 1.0f)
        assertEquals(SOFT_WET_AMBIENT_COUNT, state.bubbles.size)

        // Increasing intensity live adds ambient bubbles immediately; lowering fades them gently
        state.syncIntensity(2.0f)
        assertEquals(softWetTargetAmbientCount(2.0f), state.bubbles.count { it.ambient })
        state.syncIntensity(0.5f)
        assertEquals(softWetTargetAmbientCount(0.5f), state.bubbles.count { it.ambient })
        state.syncIntensity(1.0f)
        repeat(30) { state.advance(0.03f) }

        // Tapping an existing bubble pops it with size-matched liquid cue
        var lastCue: Feel.Cue? = null
        val bubble = state.bubbles.first()
        state.onPointerDown(bubble.x, bubble.y)
        state.onPointerUp(bubble.x, bubble.y, consumed = false) { cue, _ -> lastCue = cue }
        assertEquals(Feel.Cue.BUBBLE_POP, lastCue)
        assertTrue(state.bursts.isNotEmpty())
        assertTrue(state.sparks.isNotEmpty())

        // Consumed button/row clicks must not emit conflicting bubble spawn sounds or ripples
        var blockedCue: Feel.Cue? = null
        val beforeBursts = state.bursts.size
        state.onPointerDown(1f, 1f)
        state.onPointerUp(1f, 1f, consumed = true) { cue, _ -> blockedCue = cue }
        assertEquals(null, blockedCue)
        assertEquals(beforeBursts, state.bursts.size)

        // Tapping open sky plays liquid bubble release cue and spawns a bubble
        state.onPointerDown(1f, 1f)
        state.onPointerUp(1f, 1f, consumed = false) { cue, _ -> lastCue = cue }
        assertEquals(Feel.Cue.BUBBLE_SPAWN, lastCue)

        // Dragging emits trail bubbles and caps particle budgets safely
        state.onPointerDown(100f, 500f)
        for (stepIdx in 1..40) {
            state.onPointerMove(100f + stepIdx * 12f, 500f + stepIdx * 4f)
            state.advance(0.016f)
        }
        state.onPointerUp(580f, 660f)
        assertTrue(state.bubbles.size <= 52)
        assertTrue(state.bursts.size <= 28)
        assertTrue(state.sparks.size <= 128)

        val starPts = starPathPoints(50f, 50f, 20f, 7.4f, 0f)
        assertEquals(10, starPts.size)
    }

    @Test
    fun bubbleWavSynthesisHasValidHeadersAndCleanSamples() {
        val waves = listOf(Feel.bubblePopWav(0), Feel.bubblePopWav(1), Feel.bubblePopWav(2), Feel.bubbleSpawnWav())
        for (wav in waves) {
            assertTrue(wav.size > 44)
            assertEquals("RIFF", String(wav, 0, 4))
            assertEquals("WAVE", String(wav, 8, 4))
            assertEquals("fmt ", String(wav, 12, 4))
            assertEquals("data", String(wav, 36, 4))
            // Last 16-bit PCM sample ends near zero to avoid click artifacts
            val lastLo = wav[wav.size - 2].toInt() and 0xFF
            val lastHi = wav[wav.size - 1].toInt() shl 8
            val lastSample = (lastHi or lastLo).toShort().toInt()
            assertTrue(kotlin.math.abs(lastSample) <= 64)
        }
    }

    @Test
    fun glassPainterSoftWetRespectsToggleAndExpressivePrecedence() {
        try {
            GlassPainter.setExpressiveTheme(false, 0xFFE59838.toInt(), 0xFFFFB556.toInt(), 0xFF1A1D24.toInt())
            GlassPainter.setSoftWetTheme(false)
            assertFalse(GlassPainter.isSoftWetTheme())

            val before = GlassPainter.appearanceVersion()
            GlassPainter.setSoftWetTheme(true)
            assertTrue(GlassPainter.isSoftWetTheme())
            assertTrue(GlassPainter.appearanceVersion() > before)

            val steadyVersion = GlassPainter.appearanceVersion()
            GlassPainter.setSoftWetTheme(true)
            assertEquals(steadyVersion, GlassPainter.appearanceVersion())

            GlassPainter.setExpressiveTheme(true, 0xFFE59838.toInt(), 0xFFFFB556.toInt(), 0xFF1A1D24.toInt())
            assertFalse(GlassPainter.isSoftWetTheme())

            val aTint = GlassPainter.softWetFaceTint(0xFF5CC24D.toInt())
            val bTint = GlassPainter.softWetFaceTint(0xFFE0473D.toInt())
            val xTint = GlassPainter.softWetFaceTint(0xFF3D87EB.toInt())
            val yTint = GlassPainter.softWetFaceTint(0xFFF5C229.toInt())
            assertEquals(4, setOf(aTint, bTint, xTint, yTint).size)
            assertEquals(0xFF57E2AC.toInt(), aTint)
            assertEquals(0xFFF4879E.toInt(), bTint)
            assertEquals(0xFF7AD9FF.toInt(), xTint)
            assertEquals(0, GlassPainter.softWetFaceTint(0))
            assertEquals(0xFF123456.toInt(), GlassPainter.softWetFaceTint(0xFF123456.toInt()))
        } finally {
            GlassPainter.setSoftWetTheme(false)
            GlassPainter.setExpressiveTheme(false, 0, 0, 0)
        }
    }
}
