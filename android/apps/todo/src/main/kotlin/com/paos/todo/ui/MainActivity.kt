package com.paos.todo.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material.icons.outlined.Circle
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.paos.todo.TodoApplication
import com.paos.todo.data.TodoEntity
import com.paos.todo.data.TodoRepository
import com.paos.todo.data.TodoValues
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val TodoColorScheme = lightColorScheme(
    primary = Color(0xFF0F766E),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFCCFBF1),
    onPrimaryContainer = Color(0xFF134E4A),
    surface = Color(0xFFF6F8FC)
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val repo = (application as TodoApplication).repository
        setContent {
            MaterialTheme(colorScheme = TodoColorScheme) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                    TodoHomeScreen(repository = repo)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TodoHomeScreen(repository: TodoRepository) {
    val todos by repository.observeAllTodos().collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()

    var statusFilter by remember { mutableStateOf(TodoValues.STATUS_ALL) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var selectedTodo by remember { mutableStateOf<TodoEntity?>(null) }

    val pendingCount = todos.count { it.status == TodoValues.STATUS_PENDING }
    val completedCount = todos.count { it.status == TodoValues.STATUS_COMPLETED }
    val filteredTodos = remember(todos, statusFilter) {
        when (statusFilter) {
            TodoValues.STATUS_PENDING -> todos.filter { it.status == TodoValues.STATUS_PENDING }
            TodoValues.STATUS_COMPLETED -> todos.filter { it.status == TodoValues.STATUS_COMPLETED }
            else -> todos
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("PAOS Todo", fontWeight = FontWeight.SemiBold)
                        Text(
                            text = "Offline private storage • AAP v0.1 (paos.todo)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showCreateDialog = true },
                modifier = Modifier.testTag("fab_new_todo")
            ) {
                Icon(Icons.Default.Add, contentDescription = "New Todo")
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp)
                .testTag("screen_todo_home"),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            // Summary card
            Card(
                modifier = Modifier.fillMaxWidth().testTag("card_todo_summary"),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SummaryMetric("Total", todos.size, Color(0xFF0F172A))
                    SummaryMetric("Pending", pendingCount, Color(0xFFB45309))
                    SummaryMetric("Completed", completedCount, Color(0xFF15803D))
                }
            }

            // Filter row: All / Pending / Completed
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = statusFilter == TodoValues.STATUS_ALL,
                    onClick = { statusFilter = TodoValues.STATUS_ALL },
                    label = { Text("All (${todos.size})") },
                    modifier = Modifier.testTag("filter_all")
                )
                FilterChip(
                    selected = statusFilter == TodoValues.STATUS_PENDING,
                    onClick = { statusFilter = TodoValues.STATUS_PENDING },
                    label = { Text("Pending ($pendingCount)") },
                    modifier = Modifier.testTag("filter_pending")
                )
                FilterChip(
                    selected = statusFilter == TodoValues.STATUS_COMPLETED,
                    onClick = { statusFilter = TodoValues.STATUS_COMPLETED },
                    label = { Text("Completed ($completedCount)") },
                    modifier = Modifier.testTag("filter_completed")
                )
            }

            if (filteredTodos.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = if (todos.isEmpty()) {
                            "No todos yet.\nTap + to add one, or authorize PAOS Phone Agent."
                        } else {
                            "No tasks match this filter."
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(filteredTodos, key = { it.todoId }) { todo ->
                        TodoRowCard(
                            todo = todo,
                            onClick = { selectedTodo = todo },
                            onComplete = {
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        repository.completeTodoManual(todo.todoId)
                                    }
                                }
                            }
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

    val viewing = selectedTodo
    if (viewing != null) {
        TodoDetailDialog(
            todo = viewing,
            onDismiss = { selectedTodo = null },
            onComplete = {
                scope.launch {
                    val updated = withContext(Dispatchers.IO) {
                        repository.completeTodoManual(viewing.todoId)
                    }
                    selectedTodo = updated
                }
            }
        )
    }
}

@Composable
private fun SummaryMetric(label: String, count: Int, color: Color) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = count.toString(),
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
    onClick: () -> Unit,
    onComplete: () -> Unit
) {
    val isCompleted = todo.status == TodoValues.STATUS_COMPLETED
    val priorityColor = when (todo.priority) {
        TodoValues.PRIORITY_HIGH -> Color(0xFFB91C1C)
        TodoValues.PRIORITY_LOW -> Color(0xFF475569)
        else -> Color(0xFF0F766E)
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .testTag("todo_item_${todo.todoId}"),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = { if (!isCompleted) onComplete() },
                enabled = !isCompleted,
                modifier = Modifier.size(36.dp).testTag("btn_complete_${todo.title}")
            ) {
                Icon(
                    imageVector = if (isCompleted) Icons.Filled.CheckCircle else Icons.Outlined.Circle,
                    contentDescription = if (isCompleted) "Completed" else "Mark Complete",
                    tint = if (isCompleted) Color(0xFF15803D) else Color(0xFF64748B)
                )
            }
            Spacer(Modifier.width(8.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = todo.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    textDecoration = if (isCompleted) TextDecoration.LineThrough else TextDecoration.None,
                    color = if (isCompleted) Color(0xFF64748B) else Color(0xFF0F172A),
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
                            text = todo.priority.uppercase(),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = priorityColor
                        )
                    }
                    if (!todo.dueDate.isNullOrBlank()) {
                        Text(
                            text = "Due ${todo.dueDate}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CreateTodoDialog(
    onDismiss: () -> Unit,
    onSave: (title: String, description: String, priority: String, dueDate: String) -> Unit
) {
    var title by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var priority by remember { mutableStateOf(TodoValues.PRIORITY_NORMAL) }
    var dueDate by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New Todo", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it; errorMsg = null },
                    label = { Text("Title *") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_todo_title")
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Description (optional)") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth().testTag("input_todo_description")
                )
                Text("Priority", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(TodoValues.PRIORITY_LOW, TodoValues.PRIORITY_NORMAL, TodoValues.PRIORITY_HIGH).forEach { p ->
                        FilterChip(
                            selected = priority == p,
                            onClick = { priority = p },
                            label = { Text(p.replaceFirstChar { it.uppercase() }) },
                            modifier = Modifier.testTag("chip_priority_$p")
                        )
                    }
                }
                OutlinedTextField(
                    value = dueDate,
                    onValueChange = { dueDate = it; errorMsg = null },
                    label = { Text("Due Date (YYYY-MM-DD, optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_todo_due_date")
                )
                if (errorMsg != null) {
                    Text(errorMsg!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val cleanTitle = title.trim()
                    if (cleanTitle.isEmpty()) {
                        errorMsg = "Title cannot be empty."
                        return@Button
                    }
                    try {
                        TodoValues.validateOptionalDueDate(dueDate.ifBlank { null })
                    } catch (e: Exception) {
                        errorMsg = e.message ?: "Invalid due date (use YYYY-MM-DD)."
                        return@Button
                    }
                    onSave(cleanTitle, description, priority, dueDate.trim())
                },
                modifier = Modifier.testTag("btn_save_todo")
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun TodoDetailDialog(
    todo: TodoEntity,
    onDismiss: () -> Unit,
    onComplete: () -> Unit
) {
    val isCompleted = todo.status == TodoValues.STATUS_COMPLETED
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(todo.title, fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Status: ${todo.status.uppercase()}  •  Priority: ${todo.priority.uppercase()}", style = MaterialTheme.typography.labelMedium)
                if (!todo.dueDate.isNullOrBlank()) {
                    Text("Due Date: ${todo.dueDate}", style = MaterialTheme.typography.bodySmall)
                }
                if (todo.description.isNotBlank()) {
                    Text(todo.description, style = MaterialTheme.typography.bodyMedium)
                } else {
                    Text("(No description)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("Created: ${todo.createdAtIso}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (!todo.completedAtIso.isNullOrBlank()) {
                    Text("Completed: ${todo.completedAtIso}", style = MaterialTheme.typography.labelSmall, color = Color(0xFF15803D))
                }
            }
        },
        confirmButton = {
            if (!isCompleted) {
                Button(onClick = onComplete, modifier = Modifier.testTag("btn_detail_complete")) {
                    Text("Mark Completed")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        }
    )
}
