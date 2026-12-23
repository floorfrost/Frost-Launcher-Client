package org.polyfrost.polyplus.client.social

import net.minecraft.client.multiplayer.ServerData
import org.apache.logging.log4j.LogManager
import org.polyfrost.oneconfig.api.event.v1.eventHandler
import org.polyfrost.oneconfig.api.notifications.v1.Notifications
import org.polyfrost.polyplus.client.PolyPlusClient
import org.polyfrost.polyplus.client.frost.FrostSocialService
import org.polyfrost.polyplus.client.network.http.responses.SessionInvite
import org.polyfrost.polyplus.client.network.http.responses.SessionResponse
import org.polyfrost.polyplus.client.network.p2p.P2PSessionManager
import org.polyfrost.polyplus.client.network.websocket.ClientboundPacket
import org.polyfrost.polyplus.client.party.PartyJoin
import org.polyfrost.polyplus.events.WebSocketMessage
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

object SessionsRepository {
    private val LOGGER = LogManager.getLogger()

    private val _incomingInvites = MutableStateFlow<List<SessionInvite>>(emptyList())
    val incomingInvites = _incomingInvites.asStateFlow()

    private val _acceptedInvites = MutableSharedFlow<SessionInvite>(extraBufferCapacity = 8)

    val acceptedInvites = _acceptedInvites.asSharedFlow()

    private val seenIncomingInviteIds = ConcurrentHashMap.newKeySet<Int>()

    @Volatile
    private var initialIncomingSyncDone = false

    fun earlyInitialize() {
        eventHandler<WebSocketMessage> { event ->
            when (event.packet) {
                is ClientboundPacket.SessionInviteReceived,
                is ClientboundPacket.SessionInviteUpdated,
                -> refreshIncoming()
                else -> {}
            }
            Unit
        }
    }

    fun refreshIncoming() = PolyPlusClient.SCOPE.launch {
        FrostSocialService.incomingTogetherInvites()
            .onSuccess { list ->
                _incomingInvites.value = list
                val pending = list.filter { it.status == "pending" }
                if (initialIncomingSyncDone) {
                    pending.filterNot { it.id in seenIncomingInviteIds }.forEach(::notifyInviteReceived)
                }
                seenIncomingInviteIds.clear()
                seenIncomingInviteIds.addAll(pending.map { it.id })
                initialIncomingSyncDone = true
            }
            .onFailure { LOGGER.error("Failed to refresh incoming together invites", it) }
    }

    fun host(
        eosSessionId: String? = null,
        eosProductUserId: String? = null,
        worldName: String? = null,
        serverAddress: String? = null,
        serverName: String? = null,
        onResult: (Result<SessionResponse>) -> Unit = {},
    ) = PolyPlusClient.SCOPE.launch {
        val result = FrostSocialService.createTogetherSession(
            eosSessionId = eosSessionId,
            eosProductUserId = eosProductUserId,
            worldName = worldName,
            serverAddress = serverAddress,
            serverName = serverName,
        )
        result.onFailure {
            LOGGER.error("Failed to host a session", it)
            SocialErrors.emit("Couldn't start hosting", it)
        }
        onResult(result)
    }

    fun close(sessionId: String) = PolyPlusClient.SCOPE.launch {
        FrostSocialService.closeTogetherSession(sessionId).onFailure { LOGGER.error("Failed to close session $sessionId", it) }
    }

    fun invite(sessionId: String, player: String, onFailure: () -> Unit = {}) = PolyPlusClient.SCOPE.launch {
        FrostSocialService.inviteToTogetherSession(sessionId, player)
            .onSuccess { GroupsRepository.syncGroups() }
            .onFailure {
                LOGGER.error("Failed to invite $player to session $sessionId", it)
                SocialErrors.emit("Couldn't send session invite", it)
                onFailure()
            }
    }

    fun accept(invite: SessionInvite) = PolyPlusClient.SCOPE.launch {
        FrostSocialService.respondTogetherInvite(invite, "accepted")
            .onSuccess {
                refreshIncoming()
                GroupsRepository.syncGroups()
                val address = invite.serverAddress?.trim()?.takeIf { it.isNotEmpty() }
                if (address != null) {
                    val data = ServerData(invite.serverName?.takeIf { it.isNotBlank() } ?: address, address, ServerData.Type.OTHER)
                    PartyJoin.server(data)
                } else {
                    _acceptedInvites.emit(invite)
                }
            }
            .onFailure {
                LOGGER.error("Failed to accept session invite ${invite.id}", it)
                SocialErrors.emit("Couldn't accept session invite", it)
            }
    }

    fun rejoin(sessionId: String) = PolyPlusClient.SCOPE.launch {
        val invites = FrostSocialService.incomingTogetherInvites().getOrElse {
            LOGGER.error("Failed to look up session $sessionId to rejoin it", it)
            Notifications.info("Frost Launcher", "Couldn't reach Firebase to rejoin that world")
            return@launch
        }
        _incomingInvites.value = invites
        val invite = invites.firstOrNull { it.sessionId == sessionId }
        if (invite == null) {
            P2PSessionManager.forgetRejoin()
            Notifications.info("Frost Launcher", "That world has closed")
            return@launch
        }
        accept(invite)
    }

    fun decline(invite: SessionInvite) = PolyPlusClient.SCOPE.launch {
        FrostSocialService.respondTogetherInvite(invite, "declined")
            .onSuccess {
                refreshIncoming()
                GroupsRepository.syncGroups()
            }
            .onFailure {
                LOGGER.error("Failed to decline session invite ${invite.id}", it)
                SocialErrors.emit("Couldn't decline session invite", it)
            }
    }

    private fun notifyInviteReceived(invite: SessionInvite) {
        if (SocialOverlay.isShowing()) return
        if (!NotificationDedup.shouldNotify("session_invite:${invite.id}")) return
        val targetLabel = invite.serverName?.takeIf { it.isNotBlank() } ?: invite.serverAddress
        val text = { name: String ->
            if (!targetLabel.isNullOrBlank()) "$name invited you to $targetLabel" else "$name invited you to their world"
        }
        val notice = Notifications.info("Frost Launcher", text(PlayerNamesRepository.nameOr(invite.sender)))
        PlayerNamesRepository.whenResolved(invite.sender) { notice.update(message = text(it)) }
    }
}
