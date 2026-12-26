package com.paos.gallery.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FolderSpecial
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.paos.gallery.R
import com.paos.gallery.media.PhotoSourceRepository
import com.paos.gallery.model.PhotoItem
import com.paos.gallery.model.VirtualAlbum
import com.paos.gallery.model.VirtualAlbumTheme
import com.paos.locale.paosChange
import com.paos.locale.paosPress
import java.util.Locale

@Composable
fun albumThemeLabel(theme: VirtualAlbumTheme): String {
    val isZh = Locale.getDefault().language.startsWith("zh", ignoreCase = true)
    return if (isZh) theme.zhLabel else theme.enLabel
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun VirtualAlbumsScreen(
    state: GalleryUiState,
    photoRepository: PhotoSourceRepository,
    onBack: () -> Unit,
    onSelectAlbum: (String?) -> Unit,
    onCreateAlbum: (name: String, description: String, theme: VirtualAlbumTheme) -> Unit,
    onUpdateAlbum: (albumId: String, name: String, description: String, theme: VirtualAlbumTheme) -> Unit,
    onDeleteAlbum: (albumId: String) -> Unit,
    onRemovePhotoFromAlbum: (albumId: String, stableRef: String) -> Unit,
    onOpenPhoto: (PhotoItem) -> Unit,
    onAnalyzeAlbumPhotos: (List<PhotoItem>) -> Unit,
    onUndoChange: (changeId: String) -> Unit
) {
    val activeAlbum = state.selectedAlbum
    var showCreateDialog by remember { mutableStateOf(false) }
    var editingAlbum by remember { mutableStateOf<VirtualAlbum?>(null) }

    Scaffold(
        modifier = Modifier.paosChange(activeAlbum?.albumId, direction = if (activeAlbum != null) 1 else -1),
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(
                        onClick = {
                            if (activeAlbum != null) onSelectAlbum(null) else onBack()
                        },
                        modifier = Modifier.paosPress().testTag("btn_albums_back")
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.viewer_back))
                    }
                },
                title = {
                    Column {
                        Text(
                            text = activeAlbum?.name ?: stringResource(R.string.albums_title),
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (activeAlbum != null) {
                                stringResource(R.string.albums_detail_subtitle, activeAlbum.photoCount, albumThemeLabel(activeAlbum.theme))
                            } else {
                                stringResource(R.string.albums_subtitle, state.virtualAlbums.size)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    if (activeAlbum != null) {
                        if (activeAlbum.photos.isNotEmpty()) {
                            IconButton(
                                onClick = { onAnalyzeAlbumPhotos(activeAlbum.photos.take(8)) },
                                modifier = Modifier.paosPress().testTag("btn_album_ai_analyze")
                            ) {
                                Icon(Icons.Default.AutoAwesome, contentDescription = stringResource(R.string.gallery_selection_analyze_btn))
                            }
                        }
                        IconButton(onClick = { editingAlbum = activeAlbum }, modifier = Modifier.paosPress()) {
                            Icon(Icons.Default.Edit, contentDescription = stringResource(R.string.albums_btn_rename))
                        }
                        IconButton(onClick = { onDeleteAlbum(activeAlbum.albumId) }, modifier = Modifier.paosPress()) {
                            Icon(Icons.Default.DeleteOutline, contentDescription = stringResource(R.string.albums_btn_delete))
                        }
                    }
                }
            )
        },
        floatingActionButton = {
            if (activeAlbum == null) {
                FloatingActionButton(
                    onClick = { showCreateDialog = true },
                    modifier = Modifier.paosPress().testTag("fab_create_album")
                ) {
                    Icon(Icons.Default.Add, contentDescription = stringResource(R.string.albums_btn_create))
                }
            }
        }
    ) { innerPadding ->
        if (activeAlbum != null) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (activeAlbum.description.isNotBlank() || activeAlbum.missingPhotoCount > 0) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                            .paosChange(activeAlbum.missingPhotoCount > 0)
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            if (activeAlbum.description.isNotBlank()) {
                                Text(activeAlbum.description, style = MaterialTheme.typography.bodySmall)
                            }
                            if (activeAlbum.missingPhotoCount > 0) {
                                Text(
                                    text = stringResource(R.string.albums_missing_refs_hint, activeAlbum.missingPhotoCount),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
                if (activeAlbum.photos.isEmpty()) {
                    Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text(
                            text = stringResource(R.string.albums_empty_photos),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        contentPadding = PaddingValues(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(activeAlbum.photos, key = { it.stableRef }) { photo ->
                            Box(
                                modifier = Modifier
                                    .aspectRatio(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.surfaceVariant)
                                    .paosPress()
                                    .clickable { onOpenPhoto(photo) }
                            ) {
                                AlbumPhotoThumb(photo = photo, photoRepository = photoRepository, modifier = Modifier.fillMaxSize())
                                IconButton(
                                    onClick = { onRemovePhotoFromAlbum(activeAlbum.albumId, photo.stableRef) },
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .size(28.dp)
                                ) {
                                    Icon(
                                        Icons.Default.Close,
                                        contentDescription = stringResource(R.string.albums_btn_remove_ref),
                                        tint = MaterialTheme.colorScheme.onPrimary
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = stringResource(R.string.albums_privacy_note),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp)
                    )
                }

                if (state.virtualAlbums.isEmpty()) {
                    Text(
                        text = stringResource(R.string.albums_empty_list),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 16.dp)
                    )
                } else {
                    state.virtualAlbums.forEach { album ->
                        key(album.albumId) {
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .paosPress()
                                    .clickable { onSelectAlbum(album.albumId) }
                                    .testTag("album_card_${album.albumId}")
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(64.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(MaterialTheme.colorScheme.secondaryContainer),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (album.coverPhoto != null) {
                                            AlbumPhotoThumb(album.coverPhoto, photoRepository, Modifier.fillMaxSize())
                                        } else {
                                            Icon(Icons.Default.FolderSpecial, contentDescription = null)
                                        }
                                    }
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(
                                            text = album.name,
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = stringResource(R.string.albums_detail_subtitle, album.photoCount, albumThemeLabel(album.theme)),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        if (album.description.isNotBlank()) {
                                            Text(
                                                text = album.description,
                                                style = MaterialTheme.typography.labelSmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                    IconButton(onClick = { editingAlbum = album }) {
                                        Icon(Icons.Default.Edit, contentDescription = null)
                                    }
                                }
                            }
                        }
                    }
                }

                // Recent Change Audit Log + 1-Tap Undo
                if (state.albumChangeLogs.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.albums_recent_changes_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    state.albumChangeLogs.take(8).forEach { log ->
                        key(log.changeId) {
                            Card(
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                                modifier = Modifier.fillMaxWidth().paosChange(log.undone)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = log.summary,
                                        style = MaterialTheme.typography.bodySmall,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (log.undoAvailable && !log.undone) {
                                        TextButton(onClick = { onUndoChange(log.changeId) }, modifier = Modifier.paosPress()) {
                                            Icon(Icons.AutoMirrored.Filled.Undo, null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text(stringResource(R.string.albums_btn_undo))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        VirtualAlbumEditorDialog(
            title = stringResource(R.string.albums_dialog_create_title),
            initialName = "",
            initialDescription = "",
            initialTheme = VirtualAlbumTheme.CUSTOM,
            onDismiss = { showCreateDialog = false },
            onSave = { name, desc, theme ->
                showCreateDialog = false
                onCreateAlbum(name, desc, theme)
            }
        )
    }

    editingAlbum?.let { target ->
        VirtualAlbumEditorDialog(
            title = stringResource(R.string.albums_dialog_edit_title),
            initialName = target.name,
            initialDescription = target.description,
            initialTheme = target.theme,
            onDismiss = { editingAlbum = null },
            onSave = { name, desc, theme ->
                editingAlbum = null
                onUpdateAlbum(target.albumId, name, desc, theme)
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VirtualAlbumEditorDialog(
    title: String,
    initialName: String,
    initialDescription: String,
    initialTheme: VirtualAlbumTheme,
    onDismiss: () -> Unit,
    onSave: (String, String, VirtualAlbumTheme) -> Unit
) {
    var name by remember { mutableStateOf(initialName) }
    var description by remember { mutableStateOf(initialDescription) }
    var theme by remember { mutableStateOf(initialTheme) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(80) },
                    label = { Text(stringResource(R.string.albums_field_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it.take(300) },
                    label = { Text(stringResource(R.string.albums_field_desc)) },
                    maxLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    VirtualAlbumTheme.entries.forEach { t ->
                        FilterChip(
                            selected = theme == t,
                            onClick = { theme = t },
                            label = { Text(albumThemeLabel(t)) },
                            modifier = Modifier.paosPress()
                        )
                    }
                }
            }
        },
        confirmButton = {
            val canSave = name.isNotBlank()
            Button(
                enabled = canSave,
                modifier = Modifier.paosPress(canSave),
                onClick = { onSave(name.trim(), description.trim(), theme) }
            ) {
                Text(stringResource(R.string.categories_done))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.confirm_upload_btn_cancel))
            }
        }
    )
}

@Composable
private fun AlbumPhotoThumb(
    photo: PhotoItem,
    photoRepository: PhotoSourceRepository,
    modifier: Modifier = Modifier
) {
    var bmp by remember(photo.stableRef, photo.versionFingerprint) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(photo.stableRef, photo.versionFingerprint) {
        bmp = photoRepository.loadThumbnail(photo, 220)
    }
    val img = bmp
    if (img != null && !img.isRecycled) {
        Image(
            bitmap = img.asImageBitmap(),
            contentDescription = photo.displayName,
            contentScale = ContentScale.Crop,
            modifier = modifier
        )
    }
}
