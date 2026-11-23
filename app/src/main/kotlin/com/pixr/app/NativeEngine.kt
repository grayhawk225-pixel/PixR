package com.pixr.app

object NativeEngine {
    val available: Boolean = try {
        System.loadLibrary("pixr_engine")
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    }

    /** Retourne les pixels ARGB agrandis (w*factor × h*factor), ou null en cas d'échec. */
    external fun upscale(
        src: IntArray, w: Int, h: Int, factor: Int, mode: Int, grainPercent: Int, tileSize: Int
    ): IntArray?

    /**
     * Fusion multi-photos (« rafale a posteriori ») : [frames] = 2 à 8 images ARGB de même taille w×h,
     * la première sert de référence. Retourne l'image fusionnée ×2 (2w × 2h), ou null en cas d'échec.
     */
    external fun fuse(frames: Array<IntArray>, w: Int, h: Int, grainPercent: Int): IntArray?

    /**
     * Fusion d'une rafale RAW_SENSOR (2 à 8 trames 16 bits, motif Bayer [cfa] : 0 RGGB, 1 GRBG, 2 GBRG, 3 BGGR).
     * [blackLevels] : 4 niveaux de noir (ordre raster du motif 2×2) ; [gains] : [R, Gr, Gb, B] ;
     * [ccm] : matrice 3×3 (ligne par ligne) caméra -> sRGB linéaire ; [factor] : 1 ou 2 ;
     * [cropRect] : (x0, y0, x1, y1) en pixels dans les trames ; [textMode] : accentuation douce fidèle ;
     * [tone] : [gain d'exposition numérique, contraste 0..1, saturation] après exposition automatique douce.
     * Retourne les pixels ARGB sRGB ((x1-x0)*factor × (y1-y0)*factor), ou null en cas d'échec.
     */
    external fun fuseRawBurst(
        frames: Array<ShortArray>, w: Int, h: Int, cfa: Int, blackLevels: IntArray, whiteLevel: Int,
        gains: FloatArray, ccm: FloatArray, factor: Int, cropRect: IntArray, textMode: Boolean,
        tone: FloatArray
    ): IntArray?

    /** Progression 0..1 de la fusion RAW en cours (alignement puis tuiles). */
    external fun rawProgress(): Float

    /**
     * Aperçu instantané d'une seule trame RAW (sans fusion), réduit d'un facteur 2×[step] :
     * retourne des pixels ARGB de taille (w / (2·step)) × (h / (2·step)), ou null.
     */
    external fun rawPreview(
        frame: ShortArray, w: Int, h: Int, cfa: Int, blackLevels: IntArray, whiteLevel: Int,
        gains: FloatArray, ccm: FloatArray, tone: FloatArray, step: Int
    ): IntArray?

    /**
     * Fusion d'une rafale de photos ARGB (2 à 12, même taille w×h, la première = référence), sortie ×[factor] (1 ou 2).
     * [params] : [σ du bruit (0 = estimé), accentuation, débruitage 0..1 (négatif = automatique)].
     */
    external fun fuseBurst(frames: Array<IntArray>, w: Int, h: Int, factor: Int, params: FloatArray): IntArray?

    /**
     * Amélioration d'une photo seule à sa résolution d'origine. [params] : [σ bruit, déblocage, débruitage, noir, blanc,
     * contraste, saturation, accentuation, garde-fou k]. Le garde-fou borne toute modification locale à ±k·σ.
     */
    external fun autoEnhance(src: IntArray, w: Int, h: Int, params: FloatArray): IntArray?

    /** Analyse : [bruit σ, blocs JPEG, noir 0,5 %, blanc 99,5 %, saturation moyenne, fond clair, encre sombre, part texturée]. */
    external fun analyzeImage(src: IntArray, w: Int, h: Int): FloatArray?
}
