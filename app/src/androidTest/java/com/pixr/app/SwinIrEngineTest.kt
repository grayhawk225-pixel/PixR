package com.pixr.app

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pixr.app.ai.AiTiling
import com.pixr.app.ai.SwinIrEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Vérifie le chemin complet sur l'appareil : asset, session ONNX, tuilage, garde-fou. */
@RunWith(AndroidJUnit4::class)
class SwinIrEngineTest {

    @Test
    fun agrandit_une_petite_image_et_respecte_le_garde_fou() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val w = 96
        val h = 96
        val px = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val r = x * 255 / w
            val g = y * 255 / h
            val b = (x + y) * 255 / (w + h)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        assertTrue("modèle non chargé", SwinIrEngine.ensureLoaded(ctx))
        val res = SwinIrEngine.upscale(ctx, px, w, h)
        assertNotNull("modèle non exécuté", res)
        res!!
        Log.i("SwinIrTest", "écart=${res.coherence} tuiles=${res.tiles} durée=${res.millis} ms")

        assertEquals(w * AiTiling.FACTOR * h * AiTiling.FACTOR, res.pixels.size)
        assertTrue("garde-fou dépassé : ${res.coherence}", res.accepted)
        assertTrue("pixels non opaques", res.pixels.all { (it ushr 24) == 0xFF })
        assertTrue("durée non mesurée", res.millis > 0)
    }
}
