package com.pixr.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/** État d'une photo du Labo. */
enum class LaboStatus(val label: String) {
    PENDING("En attente"),
    RUNNING("Traitement"),
    DONE("Prête"),
    FAILED("Échec")
}

/** Origine d'une photo du Labo. */
enum class LaboKind(val label: String) {
    RAW("Caméra RAW"),
    SINGLE("Photo"),
    BURST("Rafale")
}

/** Une photo du Labo : la rafale brute est conservée jusqu'à la fin du traitement. */
data class LaboItem(
    val id: String,
    val createdAt: Long,
    val status: LaboStatus,
    val frames: Int,
    val message: String = "",
    val finalUri: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val attempts: Int = 0,
    val kind: LaboKind = LaboKind.RAW,
    val factor: Int = 1,
    val summary: String = ""
)

/** Sérialisation texte (une clé par ligne) des métadonnées d'une photo du Labo. Pure, donc testable. */
object LaboMeta {
    fun encode(i: LaboItem): String = buildString {
        append("id=").append(i.id).append('\n')
        append("createdAt=").append(i.createdAt).append('\n')
        append("status=").append(i.status.name).append('\n')
        append("frames=").append(i.frames).append('\n')
        append("message=").append(i.message.replace('\n', ' ')).append('\n')
        append("finalUri=").append(i.finalUri ?: "").append('\n')
        append("width=").append(i.width).append('\n')
        append("height=").append(i.height).append('\n')
        append("attempts=").append(i.attempts).append('\n')
        append("kind=").append(i.kind.name).append('\n')
        append("factor=").append(i.factor).append('\n')
        append("summary=").append(i.summary.replace('\n', ' ')).append('\n')
    }

    fun decode(text: String): LaboItem? {
        val m = text.lineSequence().mapNotNull { l ->
            val k = l.indexOf('=')
            if (k <= 0) null else l.substring(0, k) to l.substring(k + 1)
        }.toMap()
        val id = m["id"]?.takeIf { it.isNotBlank() } ?: return null
        return LaboItem(
            id = id,
            createdAt = m["createdAt"]?.toLongOrNull() ?: 0L,
            status = runCatching { LaboStatus.valueOf(m["status"] ?: "") }.getOrDefault(LaboStatus.PENDING),
            frames = m["frames"]?.toIntOrNull() ?: 0,
            message = m["message"] ?: "",
            finalUri = m["finalUri"]?.takeIf { it.isNotBlank() },
            width = m["width"]?.toIntOrNull() ?: 0,
            height = m["height"]?.toIntOrNull() ?: 0,
            attempts = m["attempts"]?.toIntOrNull() ?: 0,
            kind = runCatching { LaboKind.valueOf(m["kind"] ?: "") }.getOrDefault(LaboKind.RAW),
            factor = (m["factor"]?.toIntOrNull() ?: 1).coerceIn(1, 2),
            summary = m["summary"] ?: ""
        )
    }

    /** Au redémarrage : un traitement interrompu (application fermée, téléphone redémarré) repart en attente. */
    fun recover(i: LaboItem): LaboItem =
        if (i.status == LaboStatus.RUNNING) i.copy(status = LaboStatus.PENDING, message = "Reprise après interruption") else i

    /** Ordre d'affichage : plus récentes d'abord. Ordre de traitement : plus anciennes en attente d'abord. */
    fun nextToProcess(items: List<LaboItem>): LaboItem? =
        items.filter { it.status == LaboStatus.PENDING }.minByOrNull { it.createdAt }
}

/** Stockage disque du Labo : filesDir/labo/<id>/ avec meta.txt, rafale.pxj, apercu.jpg et resultat.jpg (vignette). */
object LaboStore {
    private fun root(c: Context) = File(c.filesDir, "labo").apply { mkdirs() }
    fun dir(c: Context, id: String) = File(root(c), id)
    fun jobFile(c: Context, id: String) = File(dir(c, id), "rafale.pxj")
    fun previewFile(c: Context, id: String) = File(dir(c, id), "apercu.jpg")
    fun resultFile(c: Context, id: String) = File(dir(c, id), "resultat.jpg")
    private fun metaFile(c: Context, id: String) = File(dir(c, id), "meta.txt")
    fun sourceFile(c: Context, id: String, i: Int) = File(dir(c, id), "source_$i")
    fun sources(c: Context, id: String): List<File> =
        generateSequence(0) { it + 1 }.map { sourceFile(c, id, it) }.takeWhile { it.isFile }.toList()

    /**
     * Ajoute des photos de la galerie : chaque source est COPIÉE dans le Labo (l'accès aux photos choisies n'est
     * pas garanti plus tard). SINGLE : une entrée par photo ; BURST : une entrée pour toute la rafale.
     */
    fun createFromGallery(c: Context, uris: List<android.net.Uri>, kind: LaboKind, factor: Int): List<LaboItem> {
        val groups = if (kind == LaboKind.BURST) listOf(uris) else uris.map { listOf(it) }
        val created = ArrayList<LaboItem>()
        var t = System.currentTimeMillis()
        for (g in groups) {
            val id = "p${t++}"
            val d = dir(c, id).apply { mkdirs() }
            try {
                g.forEachIndexed { i, u ->
                    c.contentResolver.openInputStream(u)?.use { inp -> sourceFile(c, id, i).outputStream().use { inp.copyTo(it) } }
                        ?: error("Photo illisible")
                }
                ImageIO.decodeOriented(c, android.net.Uri.fromFile(sourceFile(c, id, 0)), 2_000_000L)?.let { writeJpeg(previewFile(c, id), it) }
                val item = LaboItem(
                    id = id, createdAt = System.currentTimeMillis(), status = LaboStatus.PENDING, frames = g.size,
                    message = "En file d'attente", kind = kind, factor = factor
                )
                save(c, item)
                created += item
            } catch (e: Exception) {
                d.deleteRecursively()
            }
        }
        return created
    }

    fun list(c: Context): List<LaboItem> =
        (root(c).listFiles()?.toList() ?: emptyList())
            .mapNotNull { d -> File(d, "meta.txt").takeIf { it.isFile }?.let { runCatching { LaboMeta.decode(it.readText()) }.getOrNull() } }
            .sortedByDescending { it.createdAt }

    fun save(c: Context, i: LaboItem) {
        val d = dir(c, i.id).apply { mkdirs() }
        val tmp = File(d, "meta.txt.part")
        tmp.writeText(LaboMeta.encode(i))
        if (!tmp.renameTo(metaFile(c, i.id))) metaFile(c, i.id).writeText(LaboMeta.encode(i))
    }

    fun get(c: Context, id: String): LaboItem? =
        metaFile(c, id).takeIf { it.isFile }?.let { LaboMeta.decode(it.readText()) }

    fun writeJpeg(file: File, bmp: Bitmap, quality: Int = 90) {
        file.parentFile?.mkdirs()
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, quality, it) }
    }

    fun loadThumb(file: File, maxSide: Int = 1600): Bitmap? {
        if (!file.isFile) return null
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, b)
        var sample = 1
        while (maxOf(b.outWidth, b.outHeight) / (sample * 2) >= maxSide) sample *= 2
        return BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
    }

    /** Ajoute une rafale au Labo : elle y apparaît aussitôt (aperçu), le traitement suit. */
    fun create(c: Context, job: RawJob, preview: Bitmap?): LaboItem {
        val now = System.currentTimeMillis()
        val id = "p$now"
        val item = LaboItem(id = id, createdAt = now, status = LaboStatus.PENDING, frames = job.frames.size, message = "En file d'attente")
        RawJobStore.writeTo(jobFile(c, id), job)
        if (preview != null) writeJpeg(previewFile(c, id), preview)
        save(c, item)
        return item
    }

    fun delete(c: Context, id: String) {
        dir(c, id).deleteRecursively()
    }

    /** Reprend les rafales restées bloquées dans l'ancienne file de la v5 (dossier « pending »). */
    fun migrateLegacy(c: Context) {
        for (f in RawJobStore.legacyPending(c)) {
            val t = f.name.removeSuffix(".pxj").toLongOrNull() ?: f.lastModified()
            val id = "p$t"
            if (dir(c, id).exists()) continue
            dir(c, id).mkdirs()
            if (!f.renameTo(jobFile(c, id))) {
                runCatching { f.copyTo(jobFile(c, id), overwrite = true); f.delete() }
            }
            save(c, LaboItem(id = id, createdAt = t, status = LaboStatus.PENDING, frames = 0, message = "Reprise d'une rafale de la version précédente"))
        }
    }
}

/** Aperçu immédiat d'une rafale (une seule trame, réduite) pour l'afficher dans le Labo sans attendre la fusion. */
object LaboPreview {
    fun render(job: RawJob, maxSide: Int = 1280): Bitmap? = runCatching {
        if (!NativeEngine.available || job.frames.isEmpty()) return null
        val cw = job.relCrop[2] - job.relCrop[0]
        val ch = job.relCrop[3] - job.relCrop[1]
        // Recadrage déjà appliqué par la rafale (zoom) : aperçu sur la région utile uniquement.
        val crop = ShortArray(cw * ch)
        val src = job.frames[0]
        for (y in 0 until ch) System.arraycopy(src, (job.relCrop[1] + y) * job.w + job.relCrop[0], crop, y * cw, cw)
        val step = maxOf(1, (maxOf(cw, ch) + 2 * maxSide - 1) / (2 * maxSide))
        val px = NativeEngine.rawPreview(crop, cw, ch, job.cfa, job.blacks, job.white, job.gains, job.ccm, job.tone, step)
            ?: return null
        val ow = cw / (2 * step)
        val oh = ch / (2 * step)
        var bmp = Bitmap.createBitmap(px, ow, oh, Bitmap.Config.ARGB_8888)
        if (job.rotationDeg != 0) {
            val m = Matrix().apply { postRotate(job.rotationDeg.toFloat()) }
            bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        }
        bmp
    }.getOrNull()
}

/**
 * Traitement du Labo, une photo à la fois. Tourne dans l'application dès la prise (fiable, visible),
 * et WorkManager prend le relais quand l'application passe en arrière-plan. Un seul verrou pour les deux.
 */
object LaboProcessor {
    data class DrainResult(val done: Int, val failed: Int, val paused: Boolean)

    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _items = MutableStateFlow<List<LaboItem>>(emptyList())
    val items: StateFlow<List<LaboItem>> = _items

    /** Photo en cours et progression 0..1. */
    private val _progress = MutableStateFlow<Pair<String, Float>?>(null)
    val progress: StateFlow<Pair<String, Float>?> = _progress

    @Volatile private var started = false

    /** À appeler au lancement : reprise des anciennes rafales, des traitements interrompus, puis démarrage. */
    fun start(context: Context) {
        val c = context.applicationContext
        scope.launch {
            mutex.withLock {
                if (!started) {
                    started = true
                    runCatching { LaboStore.migrateLegacy(c) }
                    for (i in LaboStore.list(c)) {
                        val r = LaboMeta.recover(i)
                        if (r != i) LaboStore.save(c, r)
                    }
                }
            }
            refresh(c)
            kick(c)
        }
    }

    fun refresh(context: Context) {
        _items.value = LaboStore.list(context.applicationContext)
    }

    /** Lance le traitement dans l'application et programme le relais en arrière-plan. */
    fun kick(context: Context) {
        val c = context.applicationContext
        refresh(c)
        if (_items.value.none { it.status == LaboStatus.PENDING }) return
        val req = OneTimeWorkRequestBuilder<PixRDevelopWorker>().build()
        WorkManager.getInstance(c).enqueueUniqueWork("pixr_labo", ExistingWorkPolicy.KEEP, req)
        if (!mutex.isLocked) scope.launch {
            // Laisse la caméra libérer la rafale qu'elle vient d'écrire avant que le Labo ne la relise (mémoire).
            delay(1500)
            drain(c)
        }
    }

    /** Ajoute des photos de la galerie au Labo et lance le traitement. */
    fun addFromGallery(context: Context, uris: List<android.net.Uri>, kind: LaboKind, factor: Int, done: (Int) -> Unit) {
        val c = context.applicationContext
        scope.launch {
            val n = LaboStore.createFromGallery(c, uris, kind, factor).size
            refresh(c)
            kotlinx.coroutines.withContext(Dispatchers.Main) { done(n) }
            kick(c)
        }
    }

    fun retry(context: Context, id: String) {
        val c = context.applicationContext
        LaboStore.get(c, id)?.let { LaboStore.save(c, it.copy(status = LaboStatus.PENDING, message = "Nouvel essai demandé")) }
        kick(c)
    }

    fun delete(context: Context, id: String) {
        val c = context.applicationContext
        if (_progress.value?.first == id) return   // pas pendant son traitement
        LaboStore.delete(c, id)
        refresh(c)
    }

    /** Traite toutes les photos en attente. Pause (sans perte) si batterie faible ou chauffe sévère. */
    suspend fun drain(context: Context): DrainResult {
        val c = context.applicationContext
        var done = 0
        var failed = 0
        var paused = false
        mutex.withLock {
            while (true) {
                val next = LaboMeta.nextToProcess(LaboStore.list(c)) ?: break
                val b = DeviceState.battery(c)
                val pause = BatchRules.pauseReason(b.percent, b.charging, DeviceState.thermalStatus(c))
                if (pause != null) {
                    LaboStore.save(c, next.copy(message = "En pause : ${pause.label}"))
                    refresh(c)
                    paused = true
                    break
                }
                val ok = processOne(c, next)
                if (ok) done++ else failed++
            }
        }
        _progress.value = null
        refresh(c)
        DevelopNotifier.notifyDone(c, done, failed)
        return DrainResult(done, failed, paused)
    }

    private suspend fun processOne(c: Context, item: LaboItem): Boolean {
        val running = item.copy(status = LaboStatus.RUNNING, message = "Lecture de la rafale", attempts = item.attempts + 1)
        LaboStore.save(c, running)
        _progress.value = item.id to 0f
        refresh(c)
        val poller = scope.launch {
            while (isActive) {
                _progress.value = item.id to NativeEngine.rawProgress()
                delay(300)
            }
        }
        val outcome = try {
            System.gc()
            if (item.kind != LaboKind.RAW) {
                GalleryDeveloper.develop(c, running) { msg -> LaboStore.save(c, running.copy(message = msg)); refresh(c) }
            } else {
                val job = RawJobStore.read(LaboStore.jobFile(c, item.id))
                if (!LaboStore.previewFile(c, item.id).isFile) LaboPreview.render(job)?.let { LaboStore.writeJpeg(LaboStore.previewFile(c, item.id), it) }
                LaboStore.save(c, running.copy(frames = job.frames.size, message = "Alignement et fusion de ${job.frames.size} images"))
                refresh(c)
                RawDeveloper.develop(c, job)
            }
        } catch (t: OutOfMemoryError) {
            CameraOutcome(false, "Mémoire insuffisante : ferme d'autres applications puis réessaie", null, null)
        } catch (t: Throwable) {
            CameraOutcome(false, "Échec : ${t.message}", null, null)
        } finally {
            poller.cancel()
        }
        val latest = LaboStore.get(c, item.id) ?: running
        return if (outcome.success) {
            outcome.thumbnail?.let { LaboStore.writeJpeg(LaboStore.resultFile(c, item.id), it) }
            LaboStore.jobFile(c, item.id).delete()   // libère ~100 à 300 Mo
            LaboStore.sources(c, item.id).drop(1).forEach { it.delete() }   // on garde la 1re source pour l'Avant/Après
            LaboStore.save(
                c, latest.copy(
                    status = LaboStatus.DONE, message = outcome.message, finalUri = outcome.uri?.toString(),
                    width = outcome.width, height = outcome.height, summary = outcome.summary.ifBlank { latest.summary }
                )
            )
            true
        } else {
            // La rafale est conservée : l'utilisateur peut réessayer depuis le Labo.
            LaboStore.save(c, latest.copy(status = LaboStatus.FAILED, message = outcome.message))
            false
        }
    }
}

/** Développement des photos de la galerie : amélioration automatique (photo seule) ou fusion (rafale). */
object GalleryDeveloper {
    fun develop(c: Context, item: LaboItem, step: (String) -> Unit): CameraOutcome {
        check(NativeEngine.available) { "Moteur natif indisponible" }
        val files = LaboStore.sources(c, item.id)
        check(files.isNotEmpty()) { "Photo source introuvable" }
        val srcUri = android.net.Uri.fromFile(files[0])
        return if (item.kind == LaboKind.BURST && files.size >= BurstPlan.MIN_FRAMES) burst(c, item, files, step)
        else single(c, item, srcUri, step)
    }

    private fun single(c: Context, item: LaboItem, src: android.net.Uri, step: (String) -> Unit): CameraOutcome {
        step("Analyse de la photo")
        val maxIn = if (item.factor == 2) 6_000_000L else 24_000_000L
        val bmp = ImageIO.decodeOriented(c, src, maxIn) ?: error("Photo illisible")
        val w = bmp.width
        val h = bmp.height
        var px = ImageIO.pixels(bmp)
        bmp.recycle()
        val a = ImageAnalysis.of(NativeEngine.analyzeImage(px, w, h)) ?: error("Analyse impossible")
        val plan = AutoEnhance.plan(a)
        step("Amélioration : ${plan.summary}")
        px = NativeEngine.autoEnhance(px, w, h, plan.params(a.noise)) ?: error("Amélioration refusée par le moteur")
        var ow = w
        var oh = h
        if (item.factor == 2) {
            step("Agrandissement ×2")
            px = NativeEngine.upscale(px, w, h, 2, ProcessingMode.STANDARD.nativeId, 100, 256) ?: error("Agrandissement impossible")
            ow = w * 2
            oh = h * 2
        }
        return export(c, px, ow, oh, src, item.factor, "PixR amélioration auto (${plan.summary}), 0 % génératif", plan.summary)
    }

    private fun burst(c: Context, item: LaboItem, files: List<File>, step: (String) -> Unit): CameraOutcome {
        val n = files.size.coerceAtMost(BurstPlan.MAX_FRAMES)
        val maxIn = BurstPlan.maxInputPixels(n, item.factor)
        step("Lecture de $n photos")
        val ref0 = ImageIO.decodeOriented(c, android.net.Uri.fromFile(files[0]), maxIn) ?: error("Photo illisible")
        val w = ref0.width
        val h = ref0.height
        val frames = ArrayList<IntArray>(n)
        frames += ImageIO.pixels(ref0)
        ref0.recycle()
        var skipped = 0
        for (f in files.drop(1).take(n - 1)) {
            var b = ImageIO.decodeOriented(c, android.net.Uri.fromFile(f), maxIn)
            if (b == null || !FusionRules.areSimilar(w, h, b.width, b.height)) { skipped++; b?.recycle(); continue }
            if (b.width != w || b.height != h) b = android.graphics.Bitmap.createScaledBitmap(b, w, h, true)
            frames += ImageIO.pixels(b)
            b.recycle()
        }
        check(frames.size >= BurstPlan.MIN_FRAMES) { "Photos de cadrages différents : fusion impossible" }
        // Référence = la plus nette (les autres s'alignent sur elle).
        val best = frames.indices.maxByOrNull { BurstPlan.sharpness(frames[it], w, h) } ?: 0
        if (best != 0) { val t = frames[0]; frames[0] = frames[best]; frames[best] = t }
        step("Alignement et fusion de ${frames.size} photos")
        val px = NativeEngine.fuseBurst(frames.toTypedArray(), w, h, item.factor, floatArrayOf(0f, BurstPlan.sharpen(item.factor), -1f))
            ?: error("Fusion refusée par le moteur")
        frames.clear()
        val summary = "Fusion de ${n - skipped} photos" + (if (skipped > 0) " ($skipped écartée(s))" else "")
        return export(c, px, w * item.factor, h * item.factor, android.net.Uri.fromFile(files[best.coerceAtMost(files.size - 1)]),
            item.factor, "PixR $summary ×${item.factor}, 0 % génératif", summary)
    }

    private fun export(c: Context, px: IntArray, w: Int, h: Int, src: android.net.Uri, factor: Int, note: String, summary: String): CameraOutcome {
        val out = android.graphics.Bitmap.createBitmap(px, w, h, android.graphics.Bitmap.Config.ARGB_8888)
        val saved = Exporter.save(c, out, src, factor, ExportFormat.JPEG98, note)
            ?: return CameraOutcome(false, "Enregistrement impossible", null, null)
        val scale = 1600f / maxOf(w, h)
        val thumb = if (scale < 1f) android.graphics.Bitmap.createScaledBitmap(out, (w * scale).toInt(), (h * scale).toInt(), true) else out
        return CameraOutcome(true, "Enregistrée dans Pictures/PixR ($w×$h)", thumb, saved.uri, w, h, summary)
    }
}
