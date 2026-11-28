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

    /** Progression 0..1 du traitement natif en cours (alignement puis tuiles). */
    external fun progress(): Float

    /**
     * Fusion d'une rafale de photos ARGB (2 à 12, même taille w×h, la première = référence), sortie ×[factor] (1 ou 2).
     * [params] : [σ du bruit (0 = estimé), accentuation, débruitage 0..1 (négatif = automatique)].
     */
    external fun fuseBurst(frames: Array<IntArray>, w: Int, h: Int, factor: Int, params: FloatArray): IntArray?

    /**
     * Amélioration d'une photo seule à sa résolution d'origine. [params] (14 valeurs) : [σ bruit, déblocage, débruitage,
     * noir, blanc, contraste, saturation, accentuation, garde-fou k, plancher du garde-fou, ombres, hautes lumières,
     * clarté, balance des blancs]. Le garde-fou borne toute modification locale à ±max(k·σ, plancher).
     */
    external fun autoEnhance(src: IntArray, w: Int, h: Int, params: FloatArray): IntArray?

    /** Analyse : [bruit σ, blocs JPEG, noir 0,5 %, blanc 99,5 %, saturation moyenne, fond clair, encre sombre, part texturée]. */
    external fun analyzeImage(src: IntArray, w: Int, h: Int): FloatArray?

    /** Écart de la dernière amélioration avec l'original : [écart moyen 0..255, part de pixels changés, écart max]. */
    external fun lastDiff(): FloatArray?
}
