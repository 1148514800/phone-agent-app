package com.paos.locale

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Reusable inline language radio selector (e.g., for Phone Agent Settings card).
 */
@Composable
fun LanguageSelectorRadioGroup(
    selected: AppLanguageOption,
    onSelect: (AppLanguageOption) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        AppLanguageOption.entries.forEach { option ->
            val isSelected = option == selected
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .paosPress()
                    .clickable { onSelect(option) }
                    .padding(vertical = 6.dp)
                    .testTag(option.testTag),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(
                    selected = isSelected,
                    onClick = { onSelect(option) }
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = stringResource(option.labelRes),
                    style = MaterialTheme.typography.bodyMedium,
                    color = PaosMotion.color(
                        if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                    ).value,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

/**
 * Lightweight language picker dialog for standalone PAOS apps (Notes & Todo).
 */
@Composable
fun LanguagePickerDialog(
    selected: AppLanguageOption,
    onSelect: (AppLanguageOption) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("dialog_language_picker"),
        title = { Text(stringResource(R.string.paos_lang_dialog_title), fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.paos_lang_dialog_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                LanguageSelectorRadioGroup(
                    selected = selected,
                    onSelect = { option ->
                        onSelect(option)
                        onDismiss()
                    }
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("btn_lang_dialog_close")
            ) {
                Text(stringResource(R.string.paos_lang_close))
            }
        }
    )
}
