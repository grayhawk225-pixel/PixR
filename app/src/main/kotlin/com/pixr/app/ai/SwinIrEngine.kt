package com.pixr.app.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.io.File
import java.nio.FloatBuffer

/**
 * Agrandissement ×4 par réseau de neurones (SwinIR-M), exécuté en local par ONNX Runtime.
 *
 * Mode optionnel et distinct du moteur classique : il ne remplace jamais `NativeEngine.upscale`.
 * Après chaque image, l'écart de cohérence est mesuré ([AiTiling.meanAbsError]) ; s'il dépasse
 * [AiTiling.MAX_COHERENCE], le résultat est rejeté et l'appelant garde l'agrandissement classique.
 */
object SwinIrEngine {

    /** Modèle quantifié en 8 bits, livré par défaut : 26 Mo au lieu de 58. */
    private const val ASSET = "swinir_x4_t128_int8.onnx"
    /** Repli si seul le modèle flottant est présent (plus lourd, plus fidèle). */
    private const val ASSET_FP32 = "swinir_x4_t128.onnx"
    private const val INPUT_NAME = "input"
    private const val THREADS = 4

    data class Result(
        val pixels: IntArray,
        val coherence: Float,
        val tiles: Int,
        val millis: Long,
        val accepted: Boolean
    )

    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var loading = false

    val isLoaded: Boolean get() = session != null

    /** Charge le modèle depuis les assets (copié une fois dans le stockage interne). */
    @Synchronized
    fun ensureLoaded(context: Context): Boolean {
        session?.let { return true }
        if (loading) return false
        loading = true
        return try {
            val asset = listOf(ASSET, ASSET_FP32).firstOrNull { name ->
                runCatching { context.assets.open(name).close() }.isSuccess
            } ?: return false
            val file = File(context.filesDir, asset)
            if (!file.exists() || file.length() == 0L) {
                context.assets.open(asset).use { input ->
                    file.outputStream().use { output -> input.copyTo(output, 1 shl 16) }
                }
            }
            val e = OrtEnvironment.getEnvironment()
            val opts = OrtSession.SessionOptions().apply { setIntraOpNumThreads(THREADS) }
            env = e
            session = e.createSession(file.absolutePath, opts)
            true
        } catch (t: Throwable) {
            Log.e("SwinIrEngine", "échec du chargement du modèle", t)
            session = null
            false
        } finally {
            loading = false
        }
    }

    /**
     * Agrandit ×4 [px] (w×h, ARGB). Renvoie null si le modèle n'est pas chargé, si l'image est trop
     * grande, ou si le garde-fou de cohérence rejette le résultat.
     */
    fun upscale(
        context: Context,
        px: IntArray,
        w: Int,
        h: Int,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): Result? {
        if (!ensureLoaded(context)) return null
        if (w.toLong() * h > AiTiling.MAX_INPUT_PIXELS) return null
        val s = session ?: return null
        val e = env ?: return null

        val factor = AiTiling.FACTOR
        val tiles = AiTiling.tiles(w, h)
        val out = IntArray(w * factor * h * factor)
        val tileIn = IntArray(AiTiling.TILE * AiTiling.TILE)
        val floatIn = FloatArray(3 * AiTiling.TILE * AiTiling.TILE)
        val started = System.currentTimeMillis()

        for ((index, t) in tiles.withIndex()) {
            AiTiling.extract(px, w, h, t.x, t.y, tileIn)
            // ARGB -> tenseur NCHW 0..1
            var o = 0
            for (c in 0 until 3) {
                val shift = 16 - c * 8
                for (p in tileIn) {
                    floatIn[o++] = ((p shr shift) and 0xFF) / 255f
                }
            }
            val shape = longArrayOf(1, 3, AiTiling.TILE.toLong(), AiTiling.TILE.toLong())
            OnnxTensor.createTensor(e, FloatBuffer.wrap(floatIn), shape).use { input ->
                s.run(mapOf(INPUT_NAME to input)).use { result ->
                    @Suppress("UNCHECKED_CAST")
                    val data = (result[0].value as Array<Array<Array<FloatArray>>>)[0]
                    val tileOut = IntArray(AiTiling.TILE * factor * AiTiling.TILE * factor)
                    var k = 0
                    val size = AiTiling.TILE * factor
                    for (y in 0 until size) {
                        for (x in 0 until size) {
                            val r = (data[0][y][x].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                            val g = (data[1][y][x].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                            val b = (data[2][y][x].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                            tileOut[k++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                    }
                    AiTiling.paste(tileOut, out, w * factor, t.x, t.y, t.coreW, t.coreH)
                }
            }
            onProgress(index + 1, tiles.size)
        }

        val coherence = AiTiling.meanAbsError(px, out, w, h, factor)
        return Result(
            out, coherence, tiles.size, System.currentTimeMillis() - started,
            accepted = coherence <= AiTiling.MAX_COHERENCE
        )
    }

    fun close() {
        session?.close()
        session = null
    }
}
