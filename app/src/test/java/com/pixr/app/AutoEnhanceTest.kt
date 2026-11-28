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
        val p = AutoEnhance.plan(a(), EnhanceLevel.LIGHT)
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
        assertEquals(1.08f + 0.04f, p.saturation, 1e-6f)
    }

    @Test
    fun strongerLevelsAllowMoreVisibleChange() {
        val good = a()
        val light = AutoEnhance.plan(good, EnhanceLevel.LIGHT)
        val normal = AutoEnhance.plan(good, EnhanceLevel.NORMAL)
        val strong = AutoEnhance.plan(good, EnhanceLevel.STRONG)
        assertTrue(light.guardK < normal.guardK && normal.guardK < strong.guardK)
        assertTrue(light.guardFloor < normal.guardFloor && normal.guardFloor < strong.guardFloor)
        assertTrue(light.sharpen < normal.sharpen && normal.sharpen < strong.sharpen)
        assertEquals(0f, light.clarity, 0f)
        assertTrue(normal.clarity > 0f && strong.clarity > normal.clarity)
        assertTrue(strong.shadows > normal.shadows && normal.shadows > light.shadows)
        assertTrue(strong.whiteBalance > normal.whiteBalance)
        assertEquals(EnhanceLevel.NORMAL, EnhanceLevel.of(null))
        assertEquals(EnhanceLevel.STRONG, EnhanceLevel.of("STRONG"))
    }

    @Test
    fun textDocumentIsNeverRecolouredOrLifted() {
        val p = AutoEnhance.plan(a(sat = 0.05f, bright = 0.7f, dark = 0.15f), EnhanceLevel.STRONG)
        assertEquals(0f, p.shadows, 0f)
        assertEquals(0f, p.highlights, 0f)
        assertEquals(0f, p.whiteBalance, 0f)
    }

    @Test
    fun reportTellsWhenNothingChanged() {
        val same = EnhanceReport.of(floatArrayOf(0.3f, 0.01f, 4f))!!
        assertTrue(same.barelyChanged)
        assertTrue(same.text.startsWith("Photo déjà très bonne"))
        val changed = EnhanceReport.of(floatArrayOf(3.4f, 0.62f, 30f))!!
        assertTrue(!changed.barelyChanged)
        assertTrue(changed.text.startsWith("62 % des pixels modifiés"))
        assertNull(EnhanceReport.of(floatArrayOf(Float.NaN, 0f, 0f)))
        assertNull(EnhanceReport.of(null))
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
        assertEquals(0.6f * EnhanceLevel.NORMAL.sharpenMul, p.sharpen, 1e-6f)
        assertEquals(1f, p.saturation, 0f)
    }

    @Test
    fun paramsOrderMatchesNativeEngine() {
        val p = AutoEnhance.plan(a(noise = 3f))
        val arr = p.params(3f)
        assertEquals(14, arr.size)
        assertEquals(3f, arr[0], 0f)
        assertEquals(p.guardK, arr[8], 0f)
        assertEquals(p.guardFloor, arr[9], 0f)
        assertEquals(p.shadows, arr[10], 0f)
        assertEquals(p.highlights, arr[11], 0f)
        assertEquals(p.clarity, arr[12], 0f)
        assertEquals(p.whiteBalance, arr[13], 0f)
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
        val i = LaboItem("p1", 1L, LaboStatus.PENDING, 5, kind = LaboKind.BURST, factor = 2, summary = "Fusion de 5 photos", level = EnhanceLevel.STRONG)
        assertEquals(i, LaboMeta.decode(LaboMeta.encode(i)))
        // Fiche d'une ancienne version (sans kind/factor) : photo seule ×1.
        val old = LaboMeta.decode("id=p2\nstatus=DONE\nframes=9\n")!!
        assertEquals(LaboKind.SINGLE, old.kind)
        assertEquals(1, old.factor)
        assertEquals(2, LaboMeta.decode("id=p3\nfactor=7\n")!!.factor)
    }
}
