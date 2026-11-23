package com.pixr.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoEnhanceTest {
    private fun a(
        noise: Float = 0.5f, blocks: Float = 1f, black: Float = 3f, white: Float = 252f, sat: Float = 0.35f,
        bright: Float = 0.3f, dark: Float = 0.3f, textured: Float = 0.3f
    ) = ImageAnalysis(noise, blocks, black, white, sat, bright, dark, textured)

    @Test
    fun goodPhotoGetsOnlyLightTouches() {
        val p = AutoEnhance.plan(a())
        assertEquals(listOf("Déjà bonne : retouches légères"), p.labels)
        assertEquals(0f, p.deblock, 0f)
        assertEquals(0f, p.denoise, 0f)
        assertEquals(0f, p.black, 0f)
        assertEquals(255f, p.white, 0f)
        assertEquals(AutoEnhance.GUARD_K, p.guardK, 0f)
    }

    @Test
    fun compressedNoisyAndDullAreDetected() {
        val p = AutoEnhance.plan(a(noise = 4f, blocks = 1.3f, black = 30f, white = 200f, sat = 0.2f))
        assertTrue("Photo compressée" in p.labels)
        assertTrue("Bruit" in p.labels)
        assertTrue("Terne" in p.labels)
        assertTrue(p.deblock > 0.5f)
        assertTrue(p.denoise > 0.4f)
        // Amplitude 28..202 trop faible : l'étirement est plafonné à ×1,35, centré sur le milieu.
        assertEquals(115f - 255f / 1.35f / 2f, p.black, 1e-3f)
        assertEquals(115f + 255f / 1.35f / 2f, p.white, 1e-3f)
        assertEquals(1.08f, p.saturation, 1e-6f)
    }

    @Test
    fun levelStretchIsLimited() {
        // Très faible amplitude : on n'étire pas plus que ×1,35 pour rester naturel.
        val p = AutoEnhance.plan(a(black = 100f, white = 140f))
        assertTrue(255f / (p.white - p.black) <= 1.351f)
    }

    @Test
    fun textDocumentGetsCrispSettings() {
        val p = AutoEnhance.plan(a(sat = 0.05f, bright = 0.7f, dark = 0.15f))
        assertEquals("Texte / document", p.labels.first())
        assertEquals(0.6f, p.sharpen, 0f)
        assertEquals(1f, p.saturation, 0f)
    }

    @Test
    fun paramsOrderMatchesNativeEngine() {
        val p = AutoEnhance.plan(a(noise = 3f))
        val arr = p.params(3f)
        assertEquals(9, arr.size)
        assertEquals(3f, arr[0], 0f)
        assertEquals(p.guardK, arr[8], 0f)
    }

    @Test
    fun analysisRejectsBadInput() {
        assertNull(ImageAnalysis.of(null))
        assertNull(ImageAnalysis.of(FloatArray(3)))
        assertNull(ImageAnalysis.of(floatArrayOf(Float.NaN, 1f, 0f, 255f, 0f, 0f, 0f, 0f)))
    }

    @Test
    fun burstMemoryAndSharpness() {
        assertEquals(6_000_000L, BurstPlan.maxInputPixels(4, 2))
        assertEquals(4_000_000L, BurstPlan.maxInputPixels(12, 1))
        assertEquals(24_000_000L, BurstPlan.maxInputPixels(2, 1))
        assertEquals(0.3f, BurstPlan.sharpen(1), 0f)
        assertEquals(0.5f, BurstPlan.sharpen(2), 0f)
        val w = 32
        val h = 32
        val flat = IntArray(w * h) { 0xFF808080.toInt() }
        val edges = IntArray(w * h) { i -> if (((i % w) + (i / w)) % 2 == 0) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
        assertTrue(BurstPlan.sharpness(edges, w, h) > BurstPlan.sharpness(flat, w, h))
    }

    @Test
    fun laboMetaKeepsKindAndStaysCompatible() {
        val i = LaboItem("p1", 1L, LaboStatus.PENDING, 5, kind = LaboKind.BURST, factor = 2, summary = "Fusion de 5 photos")
        assertEquals(i, LaboMeta.decode(LaboMeta.encode(i)))
        // Fiche d'une ancienne version (sans kind/factor) : rafale RAW ×1.
        val old = LaboMeta.decode("id=p2\nstatus=DONE\nframes=9\n")!!
        assertEquals(LaboKind.RAW, old.kind)
        assertEquals(1, old.factor)
        assertEquals(2, LaboMeta.decode("id=p3\nfactor=7\n")!!.factor)
    }
}
