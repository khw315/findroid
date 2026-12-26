package dev.jdtech.jellyfin.presentation.film.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.film.R as FilmR
import dev.jdtech.jellyfin.presentation.components.BaseDialog
import dev.jdtech.jellyfin.presentation.theme.FindroidTheme
import dev.jdtech.jellyfin.presentation.theme.spacings

@Composable
fun StorageSelectionDialog(
    storageLocations: List<String>,
    onSelect: (storageIndex: Int) -> Unit,
    onDismiss: () -> Unit,
    onRememberChoice: ((storageIndex: Int) -> Unit)? = null,
) {
    var rememberChoice by remember { mutableStateOf(false) }

    BaseDialog(
        title = stringResource(CoreR.string.select_storage_location),
        onDismiss = onDismiss,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(bottom = MaterialTheme.spacings.default),
        ) {
            storageLocations.forEachIndexed { i, storageLocation ->
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .height(48.dp)
                            .clickable {
                                if (rememberChoice) {
                                    onRememberChoice?.invoke(i)
                                }
                                onSelect(i)
                            }
                            .padding(horizontal = MaterialTheme.spacings.default),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(text = storageLocation, color = MaterialTheme.colorScheme.onSurface)
                }
            }
            if (onRememberChoice != null) {
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = MaterialTheme.spacings.extraSmall),
                )
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .clickable { rememberChoice = !rememberChoice }
                            .padding(
                                horizontal = MaterialTheme.spacings.default,
                                vertical = MaterialTheme.spacings.extraSmall,
                            ),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(
                        checked = rememberChoice,
                        onCheckedChange = { rememberChoice = it },
                    )
                    Spacer(Modifier.width(MaterialTheme.spacings.small))
                    Text(
                        text = stringResource(FilmR.string.remember_storage_choice),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

@Composable
@Preview
private fun StorageSelectionDialogPreview() {
    FindroidTheme {
        StorageSelectionDialog(
            storageLocations = listOf("Internal", "External"),
            onSelect = {},
            onDismiss = {},
            onRememberChoice = {},
        )
    }
}
