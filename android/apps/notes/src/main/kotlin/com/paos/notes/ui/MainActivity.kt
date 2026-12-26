package com.paos.notes.ui

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.clickable
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import com.paos.locale.PaosDesign
import com.paos.locale.PaosMotion
import com.paos.locale.paosChange
import com.paos.locale.paosEnter
import com.paos.locale.paosPress
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.paos.locale.AppLocaleManager
import com.paos.locale.LanguagePickerDialog
import com.paos.notes.NotesApplication
import com.paos.notes.R
import androidx.activity.compose.BackHandler
import com.paos.locale.EmptySheet
import androidx.compose.runtime.key
import com.paos.notes.data.NotePreview
import com.paos.notes.data.NoteEntity
import com.paos.notes.data.NotesRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class DeleteTarget(val noteId: String, val title: String)

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val repo = (application as NotesApplication).repository
        setContent {
            PaosDesign {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    NotesAppScreen(repository = repo)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NotesAppScreen(repository: NotesRepository) {
    val notes = remember(repository) { repository.observePreviews() }.collectAsState(initial = null).value
    // The detail screen replaces the list. Keep the reader's position when they go back.
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    var selectedNoteId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDeleteNote by remember { mutableStateOf<DeleteTarget?>(null) }
    var showCreateDialog by rememberSaveable { mutableStateOf(false) }
    var showLanguageDialog by remember { mutableStateOf(false) }
    var currentLang by remember { mutableStateOf(AppLocaleManager.currentOption()) }

    val selectedNote = selectedNoteId?.let { id ->
        key(id) {
            remember(repository, id) { repository.observeNote(id) }.collectAsState(initial = null).value
        }
    }

    val confirmDeleteNote = { target: DeleteTarget ->
        scope.launch {
            withContext(Dispatchers.IO) {
                repository.deleteNoteManual(target.noteId)
            }
            if (selectedNoteId == target.noteId) {
                selectedNoteId = null
            }
            pendingDeleteNote = null
        }
    }

    if (selectedNote != null) {
        BackHandler { selectedNoteId = null }
        NoteDetailScreen(
            note = selectedNote,
            onBack = { selectedNoteId = null },
            onRequestDelete = { pendingDeleteNote = DeleteTarget(selectedNote.noteId, selectedNote.title) }
        )
        pendingDeleteNote?.let { target ->
            DeleteNoteConfirmDialog(
                note = target,
                onConfirm = { confirmDeleteNote(target) },
                onDismiss = { pendingDeleteNote = null }
            )
        }
        return
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.app_name),
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.testTag("txt_notes_title")
                        )
                        val count = notes?.size
                        Text(
                            text = if (count == null) "" else pluralStringResource(R.plurals.notes_count, count, count),
                            modifier = Modifier.paosChange(count),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            currentLang = AppLocaleManager.currentOption()
                            showLanguageDialog = true
                        },
                        modifier = Modifier.paosPress().testTag("btn_language_menu")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Language,
                            contentDescription = stringResource(com.paos.locale.R.string.paos_lang_button_cd)
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                onClick = { showCreateDialog = true },
                modifier = Modifier.paosPress().testTag("fab_new_note"),
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                text = { Text(stringResource(R.string.notes_cd_create)) }
            )
        }
    ) { innerPadding ->
        if (notes == null) {
            LinearProgressIndicator(modifier = Modifier.padding(innerPadding).fillMaxWidth().paosEnter())
        } else if (notes.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(32.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    modifier = Modifier.paosEnter().verticalScroll(rememberScrollState()).padding(bottom = 72.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    EmptySheet(Icons.Outlined.Description)
                    Text(
                        text = stringResource(R.string.notes_empty_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.testTag("txt_notes_empty")
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = stringResource(R.string.notes_empty_hint),
                        textAlign = TextAlign.Center,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                item { Spacer(Modifier.height(4.dp)) }
                items(notes, key = { it.noteId }) { note ->
                    NoteCard(
                        note = note,
                        modifier = Modifier.animateItem(
                            fadeInSpec = null, placementSpec = PaosMotion.placement, fadeOutSpec = null
                        ),
                        onClick = { selectedNoteId = note.noteId },
                        onRequestDelete = { pendingDeleteNote = DeleteTarget(note.noteId, note.title) }
                    )
                }
                item { Spacer(Modifier.height(80.dp)) }
            }
        }
    }

    if (showCreateDialog) {
        CreateNoteDialog(
            onDismiss = { showCreateDialog = false },
            onSave = { title, content, onError ->
                val cleanTitle = title.trim()
                if (cleanTitle.isEmpty()) {
                    onError(context.getString(R.string.notes_error_title_empty))
                    return@CreateNoteDialog
                }
                if (cleanTitle.length > NotesRepository.MAX_TITLE_LENGTH) {
                    onError(context.getString(R.string.notes_error_title_too_long, NotesRepository.MAX_TITLE_LENGTH))
                    return@CreateNoteDialog
                }
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            repository.createNoteManual(cleanTitle, content)
                        }
                        showCreateDialog = false
                    } catch (e: Exception) {
                        val detail = e.message?.takeIf { it.isNotBlank() }
                        onError(
                            if (detail != null) context.getString(R.string.notes_error_save_failed_detail, detail)
                            else context.getString(R.string.notes_error_save_failed)
                        )
                    }
                }
            }
        )
    }

    if (showLanguageDialog) {
        LanguagePickerDialog(
            selected = currentLang,
            onSelect = { option ->
                currentLang = option
                AppLocaleManager.applyOption(option)
            },
            onDismiss = { showLanguageDialog = false }
        )
    }

    pendingDeleteNote?.let { target ->
        DeleteNoteConfirmDialog(
            note = target,
            onConfirm = { confirmDeleteNote(target) },
            onDismiss = { pendingDeleteNote = null }
        )
    }
}

@Composable
private fun NoteCard(
    note: NotePreview,
    modifier: Modifier,
    onClick: () -> Unit,
    onRequestDelete: () -> Unit
) {
    val context = LocalContext.current
    val formattedCreated = remember(note.createdAtIso, context.resources.configuration.locales) {
        AppLocaleManager.formatIsoTimestamp(note.createdAtIso, context)
    }
    Card(
        modifier = modifier
            .fillMaxWidth()
            .paosPress()
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = note.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                IconButton(
                    onClick = onRequestDelete,
                    modifier = Modifier.size(48.dp).testTag("btn_delete_note_${note.noteId}")
                ) {
                    Icon(
                        imageVector = Icons.Default.Delete,
                        contentDescription = stringResource(R.string.notes_cd_delete),
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            if (note.preview.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    text = note.preview,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = formattedCreated,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NoteDetailScreen(
    note: NoteEntity,
    onBack: () -> Unit,
    onRequestDelete: () -> Unit
) {
    val context = LocalContext.current
    val formattedCreated = remember(note.createdAtIso, context.resources.configuration.locales) {
        AppLocaleManager.formatIsoTimestamp(note.createdAtIso, context)
    }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.notes_detail_title), fontWeight = FontWeight.SemiBold) },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.paosPress().testTag("btn_note_detail_back")) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.notes_cd_back)
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = onRequestDelete,
                        modifier = Modifier.paosPress().testTag("btn_note_detail_delete")
                    ) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = stringResource(R.string.notes_cd_delete),
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding()
                .paosEnter()
                .verticalScroll(rememberScrollState())
                .padding(20.dp)
        ) {
            Text(
                text = note.title,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(8.dp))
            Spacer(Modifier.height(4.dp))
            Text(
                text = stringResource(R.string.notes_detail_created_format, formattedCreated),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(16.dp))
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest)
            ) {
                Text(
                    text = note.content.ifBlank { stringResource(R.string.notes_empty_body) },
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.padding(16.dp)
                )
            }
        }
    }
}

@Composable
private fun CreateNoteDialog(
    onDismiss: () -> Unit,
    onSave: (title: String, content: String, onError: (String) -> Unit) -> Unit
) {
    var title by rememberSaveable { mutableStateOf("") }
    var content by rememberSaveable { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.notes_new_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it; errorMsg = null },
                    label = { Text(stringResource(R.string.notes_field_title_label, NotesRepository.MAX_TITLE_LENGTH)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_note_title")
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it; errorMsg = null },
                    label = { Text(stringResource(R.string.notes_field_content_label)) },
                    minLines = 4,
                    maxLines = 8,
                    modifier = Modifier.fillMaxWidth().testTag("input_note_content")
                )
                if (errorMsg != null) {
                    Text(
                        text = errorMsg!!,
                        modifier = Modifier.paosEnter(),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onSave(title, content) { errorMsg = it } },
                modifier = Modifier.paosPress().testTag("btn_save_note")
            ) {
                Text(stringResource(R.string.notes_btn_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.paosPress().testTag("btn_cancel_note")) {
                Text(stringResource(R.string.notes_btn_cancel))
            }
        }
    )
}

@Composable
private fun DeleteNoteConfirmDialog(
    note: DeleteTarget,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_delete_note_confirm"),
        title = { Text(stringResource(R.string.notes_delete_confirm_title), fontWeight = FontWeight.Bold) },
        text = { Text(stringResource(R.string.notes_delete_confirm_body, note.title)) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.paosPress().testTag("btn_confirm_delete_note")
            ) {
                Text(stringResource(R.string.notes_btn_delete))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.paosPress().testTag("btn_cancel_delete_note")) {
                Text(stringResource(R.string.notes_btn_cancel))
            }
        }
    )
}
