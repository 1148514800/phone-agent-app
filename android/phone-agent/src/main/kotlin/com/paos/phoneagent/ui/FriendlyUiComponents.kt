package com.paos.phoneagent.ui

import com.paos.locale.PaosMotion
import com.paos.locale.PaosDisclosureBody
import com.paos.locale.paosPress
import com.paos.locale.paosDisclosure
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.paos.phoneagent.R

/**
 * Reusable collapsible category card (collapsed by default) to keep Apps & Settings scannable.
 */
@Composable
fun CollapsibleSectionCard(
    title: String,
    subtitle: String? = null,
    icon: ImageVector? = null,
    defaultExpanded: Boolean = false,
    headerTestTag: String? = null,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    var expanded by rememberSaveable { mutableStateOf(defaultExpanded) }

    Card(
        modifier = modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = paosCardContainerColor()),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            val headerMod = Modifier
                .fillMaxWidth()
                .paosPress()
                .clickable { expanded = !expanded }
                .padding(horizontal = 16.dp, vertical = 16.dp)
                .let { if (headerTestTag != null) it.testTag(headerTestTag) else it }

            Row(
                modifier = headerMod,
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (icon != null) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = PaosMotion.color(if (expanded) MaterialTheme.colorScheme.primaryContainer else paosSubtleContainerColor()).value
                        ) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(10.dp).size(22.dp)
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = title,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (!subtitle.isNullOrBlank()) {
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
                Icon(
                    imageVector = Icons.Default.ExpandMore,
                    modifier = Modifier.paosDisclosure(expanded),
                    contentDescription = stringResource(
                        if (expanded) R.string.cd_collapse_section else R.string.cd_expand_section
                    ),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            PaosDisclosureBody(expanded) {
                HorizontalDivider()
                Column(
                    modifier = Modifier.fillMaxWidth().padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    content = content
                )
            }
        }
    }
}

/**
 * Maps internal AAP permission identifiers and tool function names into everyday human labels.
 * Used across Apps, Chat, Approval dialogs, Tasks, and Permission Center (especially in Simple Mode).
 */
object FriendlyLabels {

    @Composable
    fun permissionLabel(permission: String, simpleMode: Boolean): String {
        val friendlyRes = when (permission) {
            "notes.read" -> R.string.perm_label_notes_read
            "notes.write" -> R.string.perm_label_notes_write
            "notes.delete" -> R.string.perm_label_notes_delete
            "todo.read" -> R.string.perm_label_todo_read
            "todo.write" -> R.string.perm_label_todo_write
            "todo.delete" -> R.string.perm_label_todo_delete
            "calendar.read" -> R.string.perm_label_calendar_read
            "calendar.write" -> R.string.perm_label_calendar_write
            "calendar.delete" -> R.string.perm_label_calendar_delete
            else -> when {
                permission.endsWith(".read") -> R.string.perm_label_generic_read
                permission.endsWith(".write") -> R.string.perm_label_generic_write
                permission.endsWith(".delete") -> R.string.perm_label_generic_delete
                else -> null
            }
        }
        val friendly = friendlyRes?.let { stringResource(it) }
        return when {
            friendly == null -> permission
            simpleMode -> friendly
            else -> "$friendly ($permission)"
        }
    }

    @Composable
    fun toolLabel(toolName: String, simpleMode: Boolean): String {
        val friendlyRes = when (toolName) {
            "notes.list" -> R.string.tool_label_notes_list
            "notes.get" -> R.string.tool_label_notes_get
            "notes.create" -> R.string.tool_label_notes_create
            "notes.delete" -> R.string.tool_label_notes_delete
            "todo.list" -> R.string.tool_label_todo_list
            "todo.get" -> R.string.tool_label_todo_get
            "todo.create" -> R.string.tool_label_todo_create
            "todo.complete" -> R.string.tool_label_todo_complete
            "todo.delete" -> R.string.tool_label_todo_delete
            "calendar.list" -> R.string.tool_label_calendar_list
            "calendar.get" -> R.string.tool_label_calendar_get
            "calendar.create" -> R.string.tool_label_calendar_create
            "calendar.update" -> R.string.tool_label_calendar_update
            "calendar.delete" -> R.string.tool_label_calendar_delete
            else -> when {
                toolName.endsWith(".list") -> R.string.tool_label_generic_list
                toolName.endsWith(".get") -> R.string.tool_label_generic_get
                toolName.endsWith(".create") -> R.string.tool_label_generic_create
                toolName.endsWith(".update") -> R.string.tool_label_generic_update
                toolName.endsWith(".delete") -> R.string.tool_label_generic_delete
                else -> null
            }
        }
        val friendly = friendlyRes?.let { stringResource(it) }
        return when {
            friendly == null -> toolName
            simpleMode -> friendly
            else -> toolName
        }
    }
}
