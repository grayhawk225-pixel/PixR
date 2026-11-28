package com.pixr.app

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.BurstMode
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Labo : les photos prises arrivent ici tout de suite (aperçu) et y sont développées une par une. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LaboScreen() {
    val context = LocalContext.current
    val items by LaboProcessor.items.collectAsState()
    val progress by LaboProcessor.progress.collectAsState()
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    var factor by rememberSaveable { mutableIntStateOf(1) }
    var levelName by rememberSaveable { mutableStateOf(EnhanceLevel.NORMAL.name) }
    val level = EnhanceLevel.of(levelName)
    var notice by remember { mutableStateOf<UiStatus?>(null) }
    LaunchedEffect(Unit) { LaboProcessor.kick(context) }
    val singlePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(20)) { uris ->
        if (uris.isNotEmpty()) {
            notice = UiStatus("Ajout de ${uris.size} photo(s)…")
            LaboProcessor.addFromGallery(context, uris, LaboKind.SINGLE, factor, level) { n -> notice = UiStatus("$n photo(s) ajoutée(s) au Labo", StatusKind.SUCCESS) }
        }
    }
    val burstPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(BurstPlan.MAX_FRAMES)) { uris ->
        when {
            uris.isEmpty() -> {}
            uris.size < BurstPlan.MIN_FRAMES -> notice = UiStatus("Choisis au moins ${BurstPlan.MIN_FRAMES} photos du même sujet pour une fusion.", StatusKind.ERROR)
            else -> {
                notice = UiStatus("Ajout de la rafale (${uris.size} photos)…")
                LaboProcessor.addFromGallery(context, uris, LaboKind.BURST, factor, level) { n ->
                    notice = if (n > 0) UiStatus("Rafale ajoutée au Labo", StatusKind.SUCCESS) else UiStatus("Impossible de lire ces photos", StatusKind.ERROR)
                }
            }
        }
    }
    val pick = PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
    val actions: @Composable () -> Unit = {
        Column(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            ChoiceRow(listOf(1, 2), factor, { if (it == 1) "Taille d'origine" else "Agrandir ×2" }, { factor = it })
            Text("Intensité de l'amélioration", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ChoiceRow(EnhanceLevel.entries.toList(), level, { it.label }, { levelName = it.name })
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { singlePicker.launch(pick) }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Icon(Icons.Rounded.AutoFixHigh, null, Modifier.size(18.dp))
                    Text("Améliorer", Modifier.padding(start = 8.dp))
                }
                FilledTonalButton(onClick = { burstPicker.launch(pick) }, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                    Icon(Icons.Rounded.BurstMode, null, Modifier.size(18.dp))
                    Text("Fusionner", Modifier.padding(start = 8.dp))
                }
            }
            notice?.let { StatusLine(it) }
        }
    }

    val open = items.firstOrNull { it.id == openId }
    if (open != null) {
        BackHandler { openId = null }
        LaboDetail(open, progress, onBack = { openId = null })
        return
    }

    Column(Modifier.fillMaxSize()) {
        val active = items.count { it.status == LaboStatus.PENDING || it.status == LaboStatus.RUNNING }
        TopAppBar(
            title = {
                Column {
                    Text("Labo", style = MaterialTheme.typography.titleLarge)
                    Text(
                        if (active > 0) "$active en traitement • local, 0 % génératif" else "Local • 0 % génératif",
                        style = MaterialTheme.typography.bodySmall.tnum(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
        )
        if (items.isEmpty()) {
            Column(
                Modifier.fillMaxWidth().weight(1f).padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)
            ) {
                Icon(Icons.Outlined.Science, contentDescription = null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("Aucune photo", style = MaterialTheme.typography.titleMedium)
                Text(
                    "« Améliorer » : chaque photo est analysée (compression, bruit, terne, texte) puis nettoyée. « Fusionner » : prends 3 à 8 photos rapides du même sujet (mode rafale du téléphone) pour gagner en détail et en propreté.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
            actions()
            return
        }
        if (active > 0) {
            StatusLine(
                UiStatus("Garde PixR ouvert pour aller plus vite ; le traitement continue aussi en arrière-plan."),
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(150.dp),
            contentPadding = PaddingValues(12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().weight(1f)
        ) {
            items(items, key = { it.id }) { item ->
                LaboTile(item, progress?.takeIf { it.first == item.id }?.second) { openId = item.id }
            }
        }
        actions()
    }
}

@Composable
private fun laboImage(item: LaboItem, maxSide: Int, preferResult: Boolean = true): Bitmap? {
    val context = LocalContext.current
    val b by produceState<Bitmap?>(null, item.id, item.status) {
        value = withContext(Dispatchers.IO) {
            val r = LaboStore.resultFile(context, item.id)
            val p = LaboStore.previewFile(context, item.id)
            LaboStore.loadThumb(if (preferResult && r.isFile) r else p, maxSide) ?: LaboStore.loadThumb(r, maxSide)
        }
    }
    return b
}

@Composable
private fun LaboTile(item: LaboItem, running: Float?, onOpen: () -> Unit) {
    val img = laboImage(item, 480)
    Box(
        Modifier.fillMaxWidth().aspectRatio(3f / 4f).clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh).clickable(onClickLabel = "Ouvrir") { onOpen() },
        contentAlignment = Alignment.Center
    ) {
        if (img != null) Image(img.asImageBitmap(), "Photo du Labo", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(Icons.Outlined.Science, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        StatusBadge(item, running, Modifier.align(Alignment.BottomStart).padding(6.dp))
    }
}

@Composable
private fun StatusBadge(item: LaboItem, running: Float?, modifier: Modifier = Modifier) {
    Row(
        modifier.clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.9f))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        when (item.status) {
            LaboStatus.RUNNING -> CircularProgressIndicator(
                progress = { running ?: 0f }, modifier = Modifier.size(14.dp), strokeWidth = 2.dp
            )
            LaboStatus.PENDING -> Icon(Icons.Rounded.Schedule, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            LaboStatus.DONE -> Icon(Icons.Rounded.CheckCircle, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurface)
            LaboStatus.FAILED -> Icon(Icons.Rounded.Error, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
        }
        val pct = if (item.status == LaboStatus.RUNNING && running != null) " ${(running * 100).toInt()} %" else ""
        Text(item.status.label + pct, style = MaterialTheme.typography.labelMedium.tnum(), color = MaterialTheme.colorScheme.onSurface)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LaboDetail(item: LaboItem, progress: Pair<String, Float>?, onBack: () -> Unit) {
    val context = LocalContext.current
    val preview = laboImage(item, 1600, preferResult = false)
    val result = if (item.status == LaboStatus.DONE) laboImage(item, 1600, preferResult = true) else null
    val running = progress?.takeIf { it.first == item.id }?.second
    val date = remember(item.createdAt) { SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault()).format(Date(item.createdAt)) }
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Retour") } },
            title = {
                Column {
                    Text(item.status.label, style = MaterialTheme.typography.titleLarge)
                    Text(
                        "${item.kind.label} • $date • ${if (item.frames > 1) "${item.frames} images • " else ""}${if (item.factor == 2) "×2 • " else ""}" +
                            (if (item.width > 0) "${item.width}×${item.height}" else "").trimEnd(' ', '•'),
                        style = MaterialTheme.typography.bodySmall.tnum(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
        )
        Box(Modifier.fillMaxWidth().weight(1f).background(MaterialTheme.colorScheme.surfaceContainerLowest), contentAlignment = Alignment.Center) {
            when {
                preview != null && result != null -> BeforeAfter(preview, result, Modifier.fillMaxSize())
                result != null -> Image(result.asImageBitmap(), "Photo développée", Modifier.fillMaxSize())
                preview != null -> Image(preview.asImageBitmap(), "Aperçu de la prise", Modifier.fillMaxSize())
                else -> CircularProgressIndicator()
            }
        }
        Column(
            Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (item.status == LaboStatus.RUNNING) {
                LinearProgressIndicator(progress = { running ?: 0f }, modifier = Modifier.fillMaxWidth())
                Text("${((running ?: 0f) * 100).toInt()} %", style = MaterialTheme.typography.bodyMedium.tnum())
            }
            if (item.status == LaboStatus.DONE && preview != null) {
                Text(
                    "Glisse le curseur : à gauche la photo d'origine, à droite le résultat du Labo.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (item.summary.isNotBlank()) Text(item.summary, style = MaterialTheme.typography.labelLarge)
            StatusLine(
                UiStatus(
                    item.message.ifBlank { item.status.label },
                    when (item.status) {
                        LaboStatus.DONE -> StatusKind.SUCCESS
                        LaboStatus.FAILED -> StatusKind.ERROR
                        else -> StatusKind.INFO
                    }
                )
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                when (item.status) {
                    LaboStatus.DONE -> item.finalUri?.let { u ->
                        Button(
                            onClick = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(u), "image/*")
                                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                }
                            },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.OpenInNew, null, Modifier.size(18.dp))
                            Text("Ouvrir dans la galerie", Modifier.padding(start = 8.dp))
                        }
                    }
                    LaboStatus.FAILED -> Button(
                        onClick = { LaboProcessor.retry(context, item.id) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    ) {
                        Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp))
                        Text("Réessayer", Modifier.padding(start = 8.dp))
                    }
                    LaboStatus.PENDING -> FilledTonalButton(
                        onClick = { LaboProcessor.kick(context) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    ) {
                        Icon(Icons.Rounded.Refresh, null, Modifier.size(18.dp))
                        Text("Traiter maintenant", Modifier.padding(start = 8.dp))
                    }
                    LaboStatus.RUNNING -> {}
                }
                if (item.status != LaboStatus.RUNNING) {
                    OutlinedButton(
                        onClick = { LaboProcessor.delete(context, item.id); onBack() },
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) {
                        Icon(Icons.Rounded.Delete, null, Modifier.size(18.dp))
                        Text(if (item.status == LaboStatus.DONE) "Retirer" else "Supprimer", Modifier.padding(start = 8.dp))
                    }
                }
            }
            if (item.status == LaboStatus.DONE) {
                Text(
                    "« Retirer » l'enlève du Labo seulement : la photo reste dans Pictures/PixR.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
