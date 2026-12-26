package dev.jdtech.jellyfin.presentation.film.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.jdtech.jellyfin.core.R as CoreR
import dev.jdtech.jellyfin.film.R as FilmR
import dev.jdtech.jellyfin.film.presentation.syncplay.SyncPlayUiState
import dev.jdtech.jellyfin.presentation.theme.spacings
import java.util.UUID
import kotlinx.coroutines.delay
import org.jellyfin.sdk.model.api.GroupStateType

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SyncPlaySheet(
    state: SyncPlayUiState,
    onRefresh: () -> Unit,
    onSilentRefresh: () -> Unit = onRefresh,
    onCreateSyncPlayGroup: () -> Unit,
    onJoinSyncPlayGroup: (groupId: UUID) -> Unit,
    onLeaveSyncPlayGroup: () -> Unit,
    onDismissRequest: () -> Unit,
) {
    LaunchedEffect(Unit) {
        onRefresh()
        while (true) {
            delay(3000L)
            onSilentRefresh()
        }
    }

    ModalBottomSheet(onDismissRequest = onDismissRequest) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = MaterialTheme.spacings.default),
        ) {
            Text(
                text = stringResource(FilmR.string.syncplay),
                style = MaterialTheme.typography.headlineSmall,
            )
            Spacer(modifier = Modifier.height(MaterialTheme.spacings.medium))

            if (state.isLoading && state.syncPlayGroups.isEmpty()) {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.CenterHorizontally))
                Spacer(modifier = Modifier.height(MaterialTheme.spacings.medium))
            }

            state.error?.let { error ->
                Text(
                    text = error,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(modifier = Modifier.height(MaterialTheme.spacings.small))
            }

            if (state.syncPlayGroups.isEmpty() && !state.isLoading) {
                Column(
                    modifier =
                        Modifier.fillMaxWidth().padding(vertical = MaterialTheme.spacings.large),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.small),
                ) {
                    Icon(
                        painter = painterResource(CoreR.drawable.ic_users),
                        contentDescription = null,
                        modifier = Modifier.size(40.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    )
                    Text(
                        text = stringResource(FilmR.string.syncplay_no_groups),
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text =
                            stringResource(
                                if (state.canCreateGroup) {
                                    FilmR.string.syncplay_no_groups_hint
                                } else {
                                    FilmR.string.syncplay_no_groups_join_only_hint
                                },
                            ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            if (state.canCreateGroup && state.activeSyncPlayGroupId == null) {
                Button(
                    onClick = onCreateSyncPlayGroup,
                    enabled = !state.isCreatingGroup && state.joiningGroupId == null,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text =
                            stringResource(
                                if (state.isCreatingGroup) {
                                    FilmR.string.syncplay_creating
                                } else {
                                    FilmR.string.create_syncplay_group
                                },
                            ),
                    )
                }
                if (state.syncPlayGroups.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(MaterialTheme.spacings.medium))
                }
            }

            if (state.syncPlayGroups.isNotEmpty()) {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.small),
                ) {
                    items(state.syncPlayGroups, key = { it.groupId }) { group ->
                        val isJoined = state.activeSyncPlayGroupId == group.groupId
                        val isJoiningThis = state.joiningGroupId == group.groupId
                        val stateLabel =
                            when (group.state) {
                                GroupStateType.PLAYING ->
                                    stringResource(FilmR.string.syncplay_state_playing)
                                GroupStateType.PAUSED ->
                                    stringResource(FilmR.string.syncplay_state_paused)
                                GroupStateType.WAITING ->
                                    stringResource(FilmR.string.syncplay_state_waiting)
                                GroupStateType.IDLE ->
                                    stringResource(FilmR.string.syncplay_state_idle)
                            }
                        val subtitle =
                            listOfNotNull(
                                    stateLabel,
                                    group.participants
                                        .takeIf { it.isNotEmpty() }
                                        ?.joinToString(", "),
                                )
                                .joinToString(" • ")

                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors =
                                if (isJoined) {
                                    CardDefaults.cardColors(
                                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                    )
                                } else {
                                    CardDefaults.cardColors()
                                },
                        ) {
                            Row(
                                modifier =
                                    Modifier.fillMaxWidth().padding(MaterialTheme.spacings.medium),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement =
                                    Arrangement.spacedBy(MaterialTheme.spacings.small),
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = group.groupName,
                                        style = MaterialTheme.typography.titleMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color =
                                            if (isJoined) {
                                                MaterialTheme.colorScheme.onPrimaryContainer.copy(
                                                    alpha = 0.8f,
                                                )
                                            } else {
                                                MaterialTheme.colorScheme.onSurfaceVariant
                                            },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (isJoined) {
                                    OutlinedButton(onClick = onLeaveSyncPlayGroup) {
                                        Text(stringResource(FilmR.string.leave_group))
                                    }
                                } else {
                                    Button(
                                        onClick = { onJoinSyncPlayGroup(group.groupId) },
                                        enabled =
                                            state.joiningGroupId == null && !state.isCreatingGroup,
                                    ) {
                                        Text(
                                            text =
                                                stringResource(
                                                    if (isJoiningThis) {
                                                        FilmR.string.syncplay_joining
                                                    } else {
                                                        FilmR.string.join_group
                                                    },
                                                ),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(MaterialTheme.spacings.large))
        }
    }
}
