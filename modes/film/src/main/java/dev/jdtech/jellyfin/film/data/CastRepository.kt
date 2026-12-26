package dev.jdtech.jellyfin.film.data

import dev.jdtech.jellyfin.api.JellyfinApi
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.model.api.PlayCommand
import org.jellyfin.sdk.model.api.PlaystateCommand
import org.jellyfin.sdk.model.api.SessionInfoDto

@Singleton
class CastRepository
@Inject
constructor(
    private val jellyfinApi: JellyfinApi,
    private val appPreferences: AppPreferences,
) {
    suspend fun getRemoteSessions(onlyCurrentUser: Boolean = true): List<SessionInfoDto> =
        withContext(Dispatchers.IO) {
            if (appPreferences.getValue(appPreferences.offlineMode)) {
                return@withContext emptyList()
            }
            val currentDeviceId = jellyfinApi.jellyfin.deviceInfo?.id
            val currentUserId = jellyfinApi.userId
            jellyfinApi.sessionApi
                .getSessions(controllableByUserId = currentUserId)
                .content
                .filter { session ->
                    session.supportsRemoteControl &&
                        session.deviceId != currentDeviceId &&
                        (!onlyCurrentUser || session.userId == currentUserId)
                }
        }

    suspend fun sendPlayToSession(
        sessionId: String,
        itemIds: List<UUID>,
        startPositionTicks: Long? = null,
        mediaSourceId: String? = null,
    ) {
        if (appPreferences.getValue(appPreferences.offlineMode)) return
        withContext(Dispatchers.IO) {
            jellyfinApi.sessionApi.play(
                sessionId = sessionId,
                playCommand = PlayCommand.PLAY_NOW,
                itemIds = itemIds,
                startPositionTicks = startPositionTicks,
                mediaSourceId = mediaSourceId,
            )
        }
    }

    suspend fun sendPlaystateCommand(
        sessionId: String,
        command: PlaystateCommand,
        seekPositionTicks: Long? = null,
    ) {
        if (appPreferences.getValue(appPreferences.offlineMode)) return
        withContext(Dispatchers.IO) {
            jellyfinApi.sessionApi.sendPlaystateCommand(
                sessionId = sessionId,
                command = command,
                seekPositionTicks = seekPositionTicks,
                controllingUserId = jellyfinApi.userId?.toString(),
            )
        }
    }
}
