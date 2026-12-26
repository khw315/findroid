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
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedIconButton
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
import dev.jdtech.jellyfin.film.presentation.cast.CastState
import dev.jdtech.jellyfin.presentation.theme.spacings
import java.util.UUID
import kotlinx.coroutines.delay
import org.jellyfin.sdk.model.api.PlaystateCommand

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CastSheet(
    state: CastState,
    itemId: UUID?,
    mediaSourceId: String? = null,
    onRefresh: () -> Unit,
    onSilentRefresh: () -> Unit = onRefresh,
    onCastItem: (sessionId: String, itemId: UUID, mediaSourceId: String?) -> Unit,
    onPlaystateCommand: (sessionId: String, command: PlaystateCommand) -> Unit,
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
                text = stringResource(FilmR.string.cast),
                style = MaterialTheme.typography.headlineSmall,
            )
            Spacer(modifier = Modifier.height(MaterialTheme.spacings.medium))

            if (state.isLoading && state.sessions.isEmpty()) {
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

            if (state.sessions.isEmpty() && !state.isLoading) {
                Column(
                    modifier =
                        Modifier.fillMaxWidth().padding(vertical = MaterialTheme.spacings.large),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.small),
                ) {
                    Icon(
                        painter = painterResource(CoreR.drawable.ic_cast),
                        contentDescription = null,
                        modifier = Modifier.size(40.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                    )
                    Text(
                        text = stringResource(FilmR.string.cast_no_remote_sessions),
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = stringResource(FilmR.string.cast_no_remote_sessions_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(MaterialTheme.spacings.small),
                ) {
                    items(state.sessions, key = { it.id ?: it.deviceId.orEmpty() }) { session ->
                        val sessionId = session.id ?: return@items
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(
                                modifier =
                                    Modifier.fillMaxWidth().padding(MaterialTheme.spacings.medium),
                            ) {
                                Text(
                                    text = session.deviceName ?: session.client ?: sessionId,
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text =
                                        listOfNotNull(session.client, session.nowPlayingItem?.name)
                                            .joinToString(" • "),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Spacer(modifier = Modifier.height(MaterialTheme.spacings.small))
                                Row(
                                    horizontalArrangement =
                                        Arrangement.spacedBy(MaterialTheme.spacings.small),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    if (itemId != null && session.nowPlayingItem == null) {
                                        val isCasting = sessionId in state.castingSessionIds
                                        Button(
                                            onClick = {
                                                onCastItem(sessionId, itemId, mediaSourceId)
                                            },
                                            enabled = !isCasting,
                                        ) {
                                            Text(
                                                text =
                                                    stringResource(
                                                        if (isCasting) {
                                                            FilmR.string.cast_casting
                                                        } else {
                                                            FilmR.string.cast_play_on_device
                                                        },
                                                    ),
                                            )
                                        }
                                    }
                                    if (session.nowPlayingItem != null) {
                                        val isPaused = session.playState?.isPaused == true
                                        OutlinedIconButton(
                                            onClick = {
                                                onPlaystateCommand(
                                                    sessionId,
                                                    if (isPaused) {
                                                        PlaystateCommand.UNPAUSE
                                                    } else {
                                                        PlaystateCommand.PAUSE
                                                    },
                                                )
                                            },
                                        ) {
                                            Icon(
                                                painter =
                                                    painterResource(
                                                        if (isPaused) {
                                                            CoreR.drawable.ic_play
                                                        } else {
                                                            CoreR.drawable.ic_pause
                                                        },
                                                    ),
                                                contentDescription =
                                                    stringResource(
                                                        if (isPaused) {
                                                            FilmR.string.cast_resume
                                                        } else {
                                                            FilmR.string.cast_pause
                                                        },
                                                    ),
                                            )
                                        }
                                        OutlinedIconButton(
                                            onClick = {
                                                onPlaystateCommand(sessionId, PlaystateCommand.STOP)
                                            },
                                        ) {
                                            Icon(
                                                painter = painterResource(CoreR.drawable.ic_x),
                                                contentDescription =
                                                    stringResource(FilmR.string.cast_stop),
                                            )
                                        }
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
