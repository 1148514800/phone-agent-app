package com.paos.todo.ui

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import com.paos.locale.EmptySheet
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.outlined.Circle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import com.paos.locale.PaosSwap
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.paos.locale.AppLocaleManager
import com.paos.locale.LanguagePickerDialog
import com.paos.todo.R
import com.paos.todo.TodoApplication
import com.paos.todo.data.TodoEntity
import com.paos.todo.data.TodoRepository
import com.paos.todo.data.TodoValues
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val repo = (application as TodoApplication).repository
        setContent {
            PaosDesign {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    TodoHomeScreen(repository = repo)
                }
            }
        }
    }
}

@Composable
private fun localizedPriorityLabel(priority: String): String = when (priority) {
    TodoValues.PRIORITY_HIGH -> stringResource(R.string.todo_priority_high)
    TodoValues.PRIORITY_LOW -> stringResource(R.string.todo_priority_low)
    else -> stringResource(R.string.todo_priority_normal)
}

@Composable
private fun localizedStatusLabel(status: String): String = when (status) {
    TodoValues.STATUS_COMPLETED -> stringResource(R.string.todo_status_completed)
    else -> stringResource(R.string.todo_status_pending)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TodoHomeScreen(repository: TodoRepository) {
    val snapshot = remember(repository) { repository.observeAllTodos() }.collectAsState(initial = null).value
    val todos = snapshot.orEmpty()
    val scope = rememberCoroutineScope()

    var statusFilter by rememberSaveable { mutableStateOf(TodoValues.STATUS_ALL) }
    var showCreateDialog by rememberSaveable { mutableStateOf(false) }
    var selectedTodoId by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingDeleteTodo by remember { mutableStateOf<TodoEntity?>(null) }
    var showLanguageDialog by remember { mutableStateOf(false) }
    var currentLang by remember { mutableStateOf(AppLocaleManager.currentOption()) }

    val selectedTodo = remember(todos, selectedTodoId) {
        selectedTodoId?.let { id -> todos.firstOrNull { it.todoId == id } }
    }
    val (pending, completed) = remember(todos) {
        todos.partition { it.status == TodoValues.STATUS_PENDING }
    }
    val pendingCount = pending.size
    val completedCount = completed.size
    val filteredTodos = when (statusFilter) {
        TodoValues.STATUS_PENDING -> pending
        TodoValues.STATUS_COMPLETED -> completed
        else -> todos
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.app_name),
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.testTag("txt_todo_title")
                        )
                        Text(
                            text = stringResource(R.string.todo_subtitle),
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
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                onClick = { showCreateDialog = true },
                modifier = Modifier.paosPress().testTag("fab_new_todo"),
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                text = { Text(stringResource(R.string.todo_cd_new)) }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding()
                .padding(horizontal = 16.dp)
                .testTag("screen_todo_home"),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Card(
                modifier = Modifier.fillMaxWidth().testTag("card_todo_summary"),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().selectableGroup().padding(6.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SummaryMetric(
                        stringResource(R.string.todo_metric_total), snapshot?.size,
                        MaterialTheme.colorScheme.primary, statusFilter == TodoValues.STATUS_ALL,
                        Modifier.weight(1f).testTag("filter_all")
                    ) { statusFilter = TodoValues.STATUS_ALL }
                    SummaryMetric(
                        stringResource(R.string.todo_metric_pending), snapshot?.let { pendingCount },
                        MaterialTheme.colorScheme.tertiary, statusFilter == TodoValues.STATUS_PENDING,
                        Modifier.weight(1f).testTag("filter_pending")
                    ) { statusFilter = TodoValues.STATUS_PENDING }
                    SummaryMetric(
                        stringResource(R.string.todo_metric_completed), snapshot?.let { completedCount },
                        MaterialTheme.colorScheme.secondary, statusFilter == TodoValues.STATUS_COMPLETED,
                        Modifier.weight(1f).testTag("filter_completed")
                    ) { statusFilter = TodoValues.STATUS_COMPLETED }
                }
                val track = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                if (snapshot == null) {
                    LinearProgressIndicator(modifier = track.paosEnter())
                } else if (todos.isNotEmpty()) {
                    val completion = PaosMotion.progress(completedCount.toFloat() / todos.size)
                    LinearProgressIndicator(
                        progress = { completion.value },
                        color = MaterialTheme.colorScheme.secondary,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = track
                    )
                }
            }

            if (snapshot == null) return@Column
            if (filteredTodos.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize().paosEnter()
                        .verticalScroll(rememberScrollState()).padding(bottom = 88.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    EmptySheet(Icons.Filled.CheckCircle)
                    Text(
                        text = stringResource(if (todos.isEmpty()) R.string.todo_empty_all else R.string.todo_empty_filtered),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.testTag("txt_todo_empty")
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().paosChange(statusFilter),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(filteredTodos, key = { it.todoId }) { todo ->
                        TodoRowCard(
                            todo = todo,
                            modifier = Modifier.animateItem(
                                fadeInSpec = null, placementSpec = PaosMotion.placement, fadeOutSpec = null
                            ),
                            onClick = { selectedTodoId = todo.todoId },
                            onComplete = {
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        repository.completeTodoManual(todo.todoId)
                                    }
                                }
                            },
                            onRequestDelete = { pendingDeleteTodo = todo }
                        )
                    }
                    item { Spacer(Modifier.height(72.dp)) }
                }
            }
        }
    }

    if (showCreateDialog) {
        CreateTodoDialog(
            onDismiss = { showCreateDialog = false },
            onSave = { title, desc, priority, dueDate ->
                scope.launch {
                    withContext(Dispatchers.IO) {
                        repository.createTodoManual(
                            title = title,
                            description = desc,
                            priority = priority,
                            dueDate = dueDate.ifBlank { null }
                        )
                    }
                    showCreateDialog = false
                }
            }
        )
    }

    if (selectedTodo != null) {
        TodoDetailDialog(
            todo = selectedTodo,
            onDismiss = { selectedTodoId = null },
            onComplete = {
                scope.launch {
                    withContext(Dispatchers.IO) {
                        repository.completeTodoManual(selectedTodo.todoId)
                    }
                }
            },
            onRequestDelete = { pendingDeleteTodo = selectedTodo }
        )
    }

    pendingDeleteTodo?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDeleteTodo = null },
            modifier = Modifier.testTag("dialog_delete_todo_confirm"),
            title = { Text(stringResource(R.string.todo_delete_confirm_title), fontWeight = FontWeight.Bold) },
            text = { Text(stringResource(R.string.todo_delete_confirm_body, target.title)) },
            confirmButton = {
                Button(
                    onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                repository.deleteTodoManual(target.todoId)
                            }
                            if (selectedTodoId == target.todoId) {
                                selectedTodoId = null
                            }
                            pendingDeleteTodo = null
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.paosPress().testTag("btn_confirm_delete_todo")
                ) {
                    Text(stringResource(R.string.todo_btn_delete))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDeleteTodo = null },
                    modifier = Modifier.paosPress().testTag("btn_cancel_delete_todo")
                ) {
                    Text(stringResource(R.string.todo_btn_cancel))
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
}

@Composable
private fun SummaryMetric(
    label: String,
    count: Int?,
    color: Color,
    selected: Boolean,
    modifier: Modifier,
    onSelect: () -> Unit
) {
    val highlight = PaosMotion.color(color.copy(alpha = if (selected) 0.12f else 0f))
    Column(
        modifier = modifier
            .paosPress()
            .background(highlight.value, MaterialTheme.shapes.medium)
            .selectable(selected = selected, role = Role.Tab, onClick = onSelect)
            .padding(vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            text = count?.toString() ?: "—",
            modifier = Modifier.paosChange(count),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = color
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun TodoRowCard(
    todo: TodoEntity,
    modifier: Modifier,
    onClick: () -> Unit,
    onComplete: () -> Unit,
    onRequestDelete: () -> Unit
) {
    val isCompleted = todo.status == TodoValues.STATUS_COMPLETED
    val priorityColor = when (todo.priority) {
        TodoValues.PRIORITY_HIGH -> MaterialTheme.colorScheme.error
        TodoValues.PRIORITY_LOW -> MaterialTheme.colorScheme.onSurfaceVariant
        else -> MaterialTheme.colorScheme.primary
    }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag("todo_item_${todo.todoId}"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLowest),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val actionLabel = stringResource(
                if (isCompleted) R.string.todo_cd_completed else R.string.todo_cd_mark_complete
            )
            IconButton(
                onClick = { if (!isCompleted) onComplete() },
                enabled = !isCompleted,
                modifier = Modifier.size(48.dp).paosPress(enabled = !isCompleted)
                    .semantics { contentDescription = actionLabel }
                    .testTag("btn_complete_${todo.title}")
            ) {
                PaosSwap(isCompleted) { checked ->
                    Icon(
                        imageVector = if (checked) Icons.Filled.CheckCircle else Icons.Outlined.Circle,
                        contentDescription = null,
                        tint = if (checked) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = todo.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    textDecoration = if (isCompleted) TextDecoration.LineThrough else TextDecoration.None,
                    color = PaosMotion.color(
                        if (isCompleted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
                    ).value,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .background(priorityColor.copy(alpha = 0.12f), RoundedCornerShape(6.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = localizedPriorityLabel(todo.priority),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = priorityColor
                        )
                    }
                    if (!todo.dueDate.isNullOrBlank()) {
                        Text(
                            text = stringResource(R.string.todo_due_prefix, todo.dueDate),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            IconButton(
                onClick = onRequestDelete,
                modifier = Modifier.size(48.dp).paosPress().testTag("btn_delete_todo_${todo.todoId}")
            ) {
                Icon(
                    imageVector = Icons.Default.Delete,
                    contentDescription = stringResource(R.string.todo_cd_delete),
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
private fun CreateTodoDialog(
    onDismiss: () -> Unit,
    onSave: (title: String, description: String, priority: String, dueDate: String) -> Unit
) {
    val context = LocalContext.current
    var title by rememberSaveable { mutableStateOf("") }
    var description by rememberSaveable { mutableStateOf("") }
    var priority by rememberSaveable { mutableStateOf(TodoValues.PRIORITY_NORMAL) }
    var dueDate by rememberSaveable { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.todo_new_title), fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it; errorMsg = null },
                    label = { Text(stringResource(R.string.todo_field_title)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_todo_title")
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text(stringResource(R.string.todo_field_description)) },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth().testTag("input_todo_description")
                )
                Text(
                    stringResource(R.string.todo_field_priority),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(TodoValues.PRIORITY_LOW, TodoValues.PRIORITY_NORMAL, TodoValues.PRIORITY_HIGH).forEach { p ->
                        FilterChip(
                            selected = priority == p,
                            onClick = { priority = p },
                            label = { Text(localizedPriorityLabel(p)) },
                            modifier = Modifier.paosPress().testTag("chip_priority_$p")
                        )
                    }
                }
                OutlinedTextField(
                    value = dueDate,
                    onValueChange = { dueDate = it; errorMsg = null },
                    label = { Text(stringResource(R.string.todo_field_due_date)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_todo_due_date")
                )
                if (errorMsg != null) {
                    Text(errorMsg!!, modifier = Modifier.paosEnter(), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val cleanTitle = title.trim()
                    if (cleanTitle.isEmpty()) {
                        errorMsg = context.getString(R.string.todo_error_title_empty)
                        return@Button
                    }
                    try {
                        TodoValues.validateOptionalDueDate(dueDate.ifBlank { null })
                    } catch (_: Exception) {
                        errorMsg = context.getString(R.string.todo_error_invalid_due_date)
                        return@Button
                    }
                    onSave(cleanTitle, description, priority, dueDate.trim())
                },
                modifier = Modifier.paosPress().testTag("btn_save_todo")
            ) {
                Text(stringResource(R.string.todo_btn_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.paosPress().testTag("btn_cancel_todo")) {
                Text(stringResource(R.string.todo_btn_cancel))
            }
        }
    )
}

@Composable
private fun TodoDetailDialog(
    todo: TodoEntity,
    onDismiss: () -> Unit,
    onComplete: () -> Unit,
    onRequestDelete: () -> Unit
) {
    val context = LocalContext.current
    val isCompleted = todo.status == TodoValues.STATUS_COMPLETED
    val formattedCreated = remember(todo.createdAtIso, context.resources.configuration.locales) {
        AppLocaleManager.formatIsoTimestamp(todo.createdAtIso, context)
    }
    val formattedCompleted = remember(todo.completedAtIso, context.resources.configuration.locales) {
        todo.completedAtIso?.let { AppLocaleManager.formatIsoTimestamp(it, context) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(todo.title, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(
                        R.string.todo_detail_status_priority,
                        localizedStatusLabel(todo.status),
                        localizedPriorityLabel(todo.priority)
                    ),
                    modifier = Modifier.paosChange(todo.status),
                    style = MaterialTheme.typography.labelMedium
                )
                if (!todo.dueDate.isNullOrBlank()) {
                    Text(
                        stringResource(R.string.todo_detail_due_date, todo.dueDate),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (todo.description.isNotBlank()) {
                    Text(todo.description, style = MaterialTheme.typography.bodyMedium)
                } else {
                    Text(
                        stringResource(R.string.todo_detail_no_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Text(
                    stringResource(R.string.todo_detail_created, formattedCreated),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (!formattedCompleted.isNullOrBlank()) {
                    Text(
                        stringResource(R.string.todo_detail_completed, formattedCompleted),
                        modifier = Modifier.paosEnter(),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary
                    )
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(
                    onClick = onRequestDelete,
                    modifier = Modifier.paosPress().testTag("btn_detail_delete_todo")
                ) {
                    Text(stringResource(R.string.todo_btn_delete), color = MaterialTheme.colorScheme.error)
                }
                if (!isCompleted) {
                    Button(onClick = onComplete, modifier = Modifier.paosPress().testTag("btn_detail_complete")) {
                        Text(stringResource(R.string.todo_btn_mark_completed))
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.paosPress()) { Text(stringResource(R.string.todo_btn_close)) }
        }
    )
}
