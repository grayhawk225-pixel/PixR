package com.pixr.app.ai

/**
 * Géométrie du découpage en tuiles pour le modèle d'agrandissement (entrée fixe 128×128, facteur 4).
 *
 * Chaque tuile est lue avec une marge de contexte de [MARGIN] pixels, prolongée par les bords de
 * l'image, puis seuls les [CORE] pixels centraux sont recopiés. On évite ainsi les coutures sans
 * avoir à mélanger deux prédictions, donc sans second tampon de la taille de la sortie.
 */
object AiTiling {
    const val TILE = 128
    const val MARGIN = 16
    const val CORE = TILE - 2 * MARGIN
    const val FACTOR = 4

    /** Au-delà, le traitement dure plusieurs dizaines de minutes : on refuse et on propose ×2 natif. */
    const val MAX_INPUT_PIXELS = 2_000_000L

    data class Tile(val x: Int, val y: Int, val coreW: Int, val coreH: Int)

    fun tiles(w: Int, h: Int): List<Tile> {
        require(w > 0 && h > 0) { "dimensions invalides" }
        val out = ArrayList<Tile>(((w + CORE - 1) / CORE) * ((h + CORE - 1) / CORE))
        var y = 0
        while (y < h) {
            val coreH = minOf(CORE, h - y)
            var x = 0
            while (x < w) {
                out += Tile(x, y, minOf(CORE, w - x), coreH)
                x += CORE
            }
            y += CORE
        }
        return out
    }

    /** Remplit [dst] (128×128 pixels ARGB) avec la tuile de centre ([x], [y]) et sa marge. */
    fun extract(px: IntArray, w: Int, h: Int, x: Int, y: Int, dst: IntArray) {
        require(dst.size >= TILE * TILE) { "tampon de tuile trop petit" }
        val ox = x - MARGIN
        val oy = y - MARGIN
        var i = 0
        for (ty in 0 until TILE) {
            val row = (oy + ty).coerceIn(0, h - 1) * w
            for (tx in 0 until TILE) {
                dst[i++] = px[row + (ox + tx).coerceIn(0, w - 1)]
            }
        }
    }

    /** Écrit la partie centrale d'une sortie de tuile (512×512) dans l'image agrandie. */
    fun paste(tileOut: IntArray, out: IntArray, outW: Int, x: Int, y: Int, coreW: Int, coreH: Int) {
        val srcStride = TILE * FACTOR
        for (ty in 0 until coreH) {
            for (dy in 0 until FACTOR) {
                val srcRow = ((MARGIN + ty) * FACTOR + dy) * srcStride + MARGIN * FACTOR
                val dstRow = ((y + ty) * FACTOR + dy) * outW + x * FACTOR
                for (tx in 0 until coreW * FACTOR) {
                    out[dstRow + tx] = tileOut[srcRow + tx]
                }
            }
        }
    }

    /**
     * Écart moyen (0..1) entre la source et la sortie redescendue à la taille source, sur les canaux
     * R, V et B. Sert de garde-fou : au-delà de [MAX_COHERENCE], la prédiction est rejetée.
     */
    fun meanAbsError(src: IntArray, out: IntArray, w: Int, h: Int, factor: Int = FACTOR): Float {
        val outW = w * factor
        var sum = 0L
        var n = 0L
        for (y in 0 until h) {
            for (x in 0 until w) {
                var r = 0; var g = 0; var b = 0
                for (dy in 0 until factor) {
                    val row = (y * factor + dy) * outW + x * factor
                    for (dx in 0 until factor) {
                        val p = out[row + dx]
                        r += (p shr 16) and 0xFF
                        g += (p shr 8) and 0xFF
                        b += p and 0xFF
                    }
                }
                val k = factor * factor
                val s = src[y * w + x]
                sum += kotlin.math.abs(r / k - ((s shr 16) and 0xFF)).toLong()
                sum += kotlin.math.abs(g / k - ((s shr 8) and 0xFF)).toLong()
                sum += kotlin.math.abs(b / k - (s and 0xFF)).toLong()
                n += 3
            }
        }
        return if (n == 0L) 0f else (sum.toFloat() / n) / 255f
    }

    /**
     * Écart mesuré sur cinq images : 0,14 à 0,46 % en flottant, jusqu'à 0,51 % en 8 bits.
     * Seuil fixé à 1 % : deux fois le maximum observé, et très en dessous d'un vrai défaut
     * (37 % mesurés sur une copie de tuiles erronée).
     */
    const val MAX_COHERENCE = 0.01f
}
