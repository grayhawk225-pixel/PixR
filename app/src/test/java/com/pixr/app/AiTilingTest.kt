package com.pixr.app

import com.pixr.app.ai.AiTiling
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AiTilingTest {

    @Test
    fun `les tuiles couvrent exactement l'image`() {
        val w = 300
        val h = 200
        val covered = BooleanArray(w * h)
        for (t in AiTiling.tiles(w, h)) {
            for (y in t.y until t.y + t.coreH) {
                for (x in t.x until t.x + t.coreW) {
                    covered[y * w + x] = true
                }
            }
        }
        assertTrue("chaque pixel doit être traité une seule fois", covered.all { it })
    }

    @Test
    fun `une petite image tient dans une tuile`() {
        assertEquals(1, AiTiling.tiles(1, 1).size)
        assertEquals(1, AiTiling.tiles(96, 96).size)
        assertEquals(4, AiTiling.tiles(97, 97).size)
    }

    @Test
    fun `extrait une tuile en prolongeant les bords`() {
        val w = 5
        val h = 5
        val px = IntArray(w * h) { 0xFF000000.toInt() or (it * 0x010101) }
        val tile = IntArray(AiTiling.TILE * AiTiling.TILE)
        AiTiling.extract(px, w, h, 0, 0, tile)
        // coin supérieur gauche : bord prolongé, donc le pixel (0,0) de l'image
        assertEquals(px[0], tile[0])
        // centre de la tuile (64,64) correspond au pixel (48,48) hors image -> bord droit/bas
        assertEquals(px[4 * w + 4], tile[64 * AiTiling.TILE + 64])
    }

    @Test
    fun `ecart nul quand la sortie est un agrandissement exact`() {
        val w = 8
        val h = 6
        val src = IntArray(w * h) { 0xFF336699.toInt() }
        val out = IntArray(w * 4 * h * 4) { 0xFF336699.toInt() }
        assertEquals(0f, AiTiling.meanAbsError(src, out, w, h), 1e-6f)
    }

    @Test
    fun `paste recopie les quatre lignes de chaque pixel`() {
        val core = 2
        val outW = 8
        val out = IntArray(8 * 8)
        // tuile de sortie 512x512 : on remplit la zone utile avec des valeurs distinctes
        val tile = IntArray(AiTiling.TILE * AiTiling.FACTOR * AiTiling.TILE * AiTiling.FACTOR)
        val stride = AiTiling.TILE * AiTiling.FACTOR
        for (ty in 0 until core * AiTiling.FACTOR) {
            for (tx in 0 until core * AiTiling.FACTOR) {
                tile[(AiTiling.MARGIN * AiTiling.FACTOR + ty) * stride + AiTiling.MARGIN * AiTiling.FACTOR + tx] = ty * 100 + tx + 1
            }
        }
        AiTiling.paste(tile, out, outW, 0, 0, core, core)
        for (i in out.indices) assertTrue("pixel $i non écrit", out[i] != 0)
        // la ligne 4 doit contenir la deuxième ligne de sortie du pixel source (ty = 4)
        assertEquals(4 * 100 + 1, out[4 * outW + 0])
        assertEquals(7 * 100 + 8, out[7 * outW + 7])
    }

    @Test
    fun `ecart faible sur un degrade replique`() {
        val w = 96
        val h = 96
        val src = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val r = x * 255 / w
            val g = y * 255 / h
            val b = (x + y) * 255 / (w + h)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val out = IntArray(w * 4 * h * 4) { i ->
            val x = (i % (w * 4)) / 4
            val y = (i / (w * 4)) / 4
            src[y * w + x]
        }
        val mae = AiTiling.meanAbsError(src, out, w, h)
        assertTrue("ecart inattendu : $mae", mae < 0.002f)
    }

    @Test
    fun `ecart detecte une sortie trop differente`() {
        val w = 8
        val h = 6
        val src = IntArray(w * h) { 0xFF000000.toInt() }
        val out = IntArray(w * 4 * h * 4) { 0xFFFFFFFF.toInt() }
        assertTrue(AiTiling.meanAbsError(src, out, w, h) > AiTiling.MAX_COHERENCE)
    }
}
