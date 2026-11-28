package com.pixr.app

/** Résultat de l'analyse d'une photo (voir NativeEngine.analyzeImage). */
data class ImageAnalysis(
    val noise: Float,
    val blockiness: Float,
    val black: Float,
    val white: Float,
    val saturation: Float,
    val brightShare: Float,
    val darkShare: Float,
    val textured: Float
) {
    companion object {
        fun of(a: FloatArray?): ImageAnalysis? =
            if (a == null || a.size < 8 || a.any { !it.isFinite() }) null
            else ImageAnalysis(a[0], a[1], a[2], a[3], a[4], a[5], a[6], a[7])
    }
}

/** Intensité de l'amélioration : plus elle est forte, plus le garde-fou de fidélité autorise de changement visible. */
enum class EnhanceLevel(
    val label: String,
    val guardK: Float,        // multiple du bruit mesuré autorisé
    val guardFloor: Float,    // changement local minimal toujours autorisé (niveaux 0..255)
    val sharpenMul: Float,
    val toneMul: Float,       // ombres, hautes lumières, clarté, contraste, saturation
    val whiteBalance: Float
) {
    LIGHT("Léger", 3f, 2f, 1.0f, 0.0f, 0.0f),
    NORMAL("Normal", 5f, 5f, 1.8f, 1.0f, 0.6f),
    STRONG("Fort", 8f, 8f, 2.6f, 1.6f, 1.0f);

    companion object {
        fun of(name: String?): EnhanceLevel = entries.firstOrNull { it.name == name } ?: NORMAL
    }
}

/** Réglages automatiques d'amélioration, déduits de l'analyse. Logique pure (testée). */
data class EnhancePlan(
    val labels: List<String>,
    val deblock: Float,
    val denoise: Float,
    val black: Float,
    val white: Float,
    val contrast: Float,
    val saturation: Float,
    val sharpen: Float,
    val guardK: Float,
    val guardFloor: Float = 2f,
    val shadows: Float = 0f,
    val highlights: Float = 0f,
    val clarity: Float = 0f,
    val whiteBalance: Float = 0f
) {
    /** Paramètres du moteur natif autoEnhance (ordre : voir pixr_engine.cpp). */
    fun params(noise: Float): FloatArray = floatArrayOf(
        noise, deblock, denoise, black, white, contrast, saturation, sharpen, guardK,
        guardFloor, shadows, highlights, clarity, whiteBalance
    )

    val summary: String get() = labels.joinToString(" • ")
}

object AutoEnhance {
    /** Garde-fou de référence (niveau Léger) : aucune modification locale au-delà de 3 fois le bruit mesuré. */
    const val GUARD_K = 3f

    fun isCompressed(a: ImageAnalysis) = a.blockiness > 1.12f
    fun isNoisy(a: ImageAnalysis) = a.noise > 1.6f
    fun isDull(a: ImageAnalysis) = (a.white - a.black) < 190f || a.black > 14f || a.white < 238f
    fun isText(a: ImageAnalysis) = a.saturation < 0.12f && a.brightShare > 0.45f && a.darkShare in 0.02f..0.40f

    fun plan(a: ImageAnalysis, level: EnhanceLevel = EnhanceLevel.NORMAL): EnhancePlan {
        val labels = ArrayList<String>()
        val text = isText(a)
        val deblock = if (isCompressed(a)) ((a.blockiness - 1.08f) * 4f).coerceIn(0.2f, 1f) else 0f
        val denoise = ((a.noise - 0.8f) / 6f).coerceIn(0f, 0.8f)
        // Niveaux : on ne gagne au plus que 35 % d'amplitude, pour rester naturel.
        var black = 0f
        var white = 255f
        if (isDull(a)) {
            black = (a.black - 2f).coerceIn(0f, 40f)
            white = (a.white + 2f).coerceIn(200f, 255f)
            val minRange = 255f / 1.35f
            if (white - black < minRange) {
                val mid = (white + black) / 2f
                black = (mid - minRange / 2f).coerceAtLeast(0f)
                white = (black + minRange).coerceAtMost(255f)
            }
        }
        val tm = level.toneMul
        val contrast = (when {
            text -> 0.25f
            isDull(a) -> 0.15f
            else -> 0.05f
        } + 0.07f * tm).coerceAtMost(0.4f)
        val saturation = when {
            text -> 1f
            a.saturation < 0.25f && isDull(a) -> 1.08f + 0.04f * tm
            else -> 1.02f + 0.04f * tm
        }
        val baseSharpen = when {
            text -> 0.6f
            isNoisy(a) -> 0.25f
            else -> 0.35f
        }
        val sharpen = (baseSharpen * level.sharpenMul).coerceAtMost(1.6f)
        val shadows = if (text) 0f else (0.35f * tm).coerceAtMost(1f)
        val highlights = if (text) 0f else (0.30f * tm).coerceAtMost(1f)
        val clarity = ((if (text) 0.15f else 0.30f) * tm).coerceAtMost(1f)
        val wb = if (text) 0f else level.whiteBalance
        if (text) labels += "Texte / document"
        if (deblock > 0f) labels += "Photo compressée"
        if (isNoisy(a)) labels += "Bruit"
        if (isDull(a) && !text) labels += "Terne"
        if (labels.isEmpty()) labels += if (level == EnhanceLevel.LIGHT) "Déjà bonne : retouches légères" else "Photo saine : tonalité, clarté et netteté"
        else if (tm > 0f && !text) labels += "Tonalité locale"
        return EnhancePlan(labels, deblock, denoise, black, white, contrast, saturation, sharpen, level.guardK,
            level.guardFloor, shadows, highlights, clarity, wb)
    }
}

/** Mesure de ce que l'amélioration a réellement changé (voir NativeEngine.lastDiff). Logique pure (testée). */
data class EnhanceReport(val meanDiff: Float, val changedShare: Float, val maxDiff: Float) {
    /** Vrai si la photo est visuellement identique à l'original (moins d'un niveau d'écart moyen, très peu de pixels changés). */
    val barelyChanged: Boolean get() = meanDiff < 1.0f && changedShare < 0.05f

    val text: String
        get() {
            val pct = (changedShare * 100f).let { if (it < 1f && it > 0f) "<1" else "%.0f".format(it) }
            val base = "$pct % des pixels modifiés, écart moyen " + "%.1f".format(meanDiff) + "/255"
            return if (barelyChanged) "Photo déjà très bonne : presque rien à corriger ($base). Essaie le niveau Fort." else base
        }

    companion object {
        fun of(a: FloatArray?): EnhanceReport? =
            if (a == null || a.size < 3 || a.any { !it.isFinite() }) null else EnhanceReport(a[0], a[1], a[2])
    }
}

/** Réglages de la fusion de rafale (galerie), mesurés sur le banc : accentuation 0,3 à ×1, 0,5 à ×2. */
object BurstPlan {
    const val MIN_FRAMES = 2
    const val MAX_FRAMES = 12

    fun sharpen(factor: Int): Float = if (factor == 2) 0.5f else 0.3f

    /** Pixels max par photo : la rafale entière tient dans ~48 Mpx, et la sortie ×2 sous 24 Mpx. */
    fun maxInputPixels(frames: Int, factor: Int): Long {
        val byMemory = 48_000_000L / frames.coerceAtLeast(1)
        val byOutput = if (factor == 2) 6_000_000L else 24_000_000L
        return minOf(byMemory, byOutput)
    }

    /** Netteté (énergie du gradient du vert, échantillonnée) d'une photo ARGB : sert à choisir la référence. */
    fun sharpness(px: IntArray, w: Int, h: Int): Double {
        var acc = 0.0
        var n = 0
        var y = 2
        while (y < h - 2) {
            var x = 2
            while (x < w - 2) {
                val c = (px[y * w + x] shr 8) and 0xFF
                acc += Math.abs(c - ((px[y * w + x + 1] shr 8) and 0xFF)) + Math.abs(c - ((px[(y + 1) * w + x] shr 8) and 0xFF))
                n++
                x += 3
            }
            y += 3
        }
        return if (n == 0) 0.0 else acc / n
    }
}
