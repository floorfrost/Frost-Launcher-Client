package org.polyfrost.polyplus.client.gui.lobbysocial

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import net.minecraft.client.Minecraft
import org.polyfrost.polyplus.client.PolyPlusClient
import org.polyfrost.polyplus.client.frost.FrostSocialService
import org.polyfrost.polyplus.client.gui.SocialNotices
import org.polyfrost.polyplus.client.network.http.responses.GroupSummary
import org.polyfrost.polyplus.client.network.p2p.P2PSessionManager
import org.polyfrost.polyplus.client.social.SessionsRepository
import org.polyfrost.polyplus.client.social.SocialErrors
import org.polyfrost.polyplus.client.utils.ClientPlatform
import org.polyfrost.polyplus.compat.E4mcCompat
//? if = 1.8.9 {
//import org.polyfrost.polyplus.client.lobby.currentServer
//import org.polyfrost.polyplus.client.social.singleplayerServer
//?}

internal data class HostedServerTarget(val name: String, val address: String)

internal object SocialHosting {
    var hostedName by mutableStateOf<String?>(null)
        private set

    var serverSessionId by mutableStateOf<String?>(null)
        private set

    private var serverSessionAddress: String? = null
    private var invitedSession by mutableStateOf<String?>(null)
    private var invitedPlayers by mutableStateOf(emptySet<String>())

    val singleplayer: Boolean
        get() = Minecraft.getInstance().singleplayerServer != null

    val lanOpen: Boolean
        get() = Minecraft.getInstance().singleplayerServer?.isPublished == true

    val worldName: String?
        //? if > 1.8.9 {
        get() = Minecraft.getInstance().singleplayerServer?.worldData?.levelName ?: hostedName
        //?} else
        //get() = Minecraft.getInstance().singleplayerServer?.worldName ?: hostedName

    val isHostingServer: Boolean
        get() = !singleplayer && currentServer() != null

    val inviteActionLabel: String
        get() = if (isHostingServer && P2PSessionManager.currentSessionId == null) "Invite to server" else "Invite to world"

    val activeInviteSessionId: String?
        get() = P2PSessionManager.currentSessionId ?: serverSessionId

    val canInvite: Boolean
        get() = P2PSessionManager.currentSessionId != null || currentServer() != null || E4mcCompat.link != null

    fun currentServer(): HostedServerTarget? {
        val mc = Minecraft.getInstance()
        if (mc.singleplayerServer != null) return null
        //? if > 1.8.9 {
        val entry = mc.currentServer ?: return null
        val address = entry.ip.trim()
        val rawName = entry.name.trim()
        //?} else {
        /*val entry = mc.currentServer ?: return null
        val address = entry.ip?.trim().orEmpty()
        val rawName = entry.name?.trim().orEmpty()
        *///?}
        if (address.isEmpty() || address == P2PSessionManager.P2P_PLACEHOLDER_IP) return null
        return HostedServerTarget(rawName.ifEmpty { address }, address)
    }

    fun starting(name: String?) {
        hostedName = name
    }

    fun stop() {
        hostedName = null
        P2PSessionManager.stopHosting()
        stopServerInvite()
    }

    fun stopServerInvite() {
        val id = serverSessionId ?: return
        serverSessionId = null
        serverSessionAddress = null
        SessionsRepository.close(id)
    }

    fun invited(session: String?): Set<String> = if (session != null && session == invitedSession) invitedPlayers else emptySet()

    fun invite(session: String, players: Collection<String>) {
        players.forEach { player ->
            SessionsRepository.invite(session, player) {
                ClientPlatform.runOnMain {
                    if (invitedSession == session) invitedPlayers = invitedPlayers - player
                }
            }
        }
        invitedPlayers = invited(session) + players
        invitedSession = session
    }

    fun invite(player: String): Boolean {
        val p2p = P2PSessionManager.currentSessionId
        if (p2p != null) {
            invite(p2p, listOf(player))
            return true
        }
        val target = resolveAddressTarget() ?: return false
        inviteToTarget(target.name, target.address, listOf(player))
        return true
    }

    fun inviteGroup(group: GroupSummary, self: String) {
        val members = group.members.filterNot { it == self }
        val p2p = P2PSessionManager.currentSessionId
        if (p2p != null) {
            invite(p2p, members)
            SocialNotices.emit("Invited the group to your world")
            return
        }
        val target = resolveAddressTarget()
        if (target == null) {
            SocialErrors.emit("Host a world or join a server first to invite people")
            return
        }
        inviteToTarget(target.name, target.address, members)
        SocialNotices.emit("Invited the group to ${target.name}")
    }

    private fun resolveAddressTarget(): HostedServerTarget? =
        currentServer() ?: E4mcCompat.link?.address?.let { HostedServerTarget(worldName ?: "Shared world", it) }

    private fun inviteToTarget(name: String, address: String, players: Collection<String>) {
        val existing = serverSessionId?.takeIf { serverSessionAddress == address }
        if (existing != null) {
            invite(existing, players)
            return
        }
        PolyPlusClient.SCOPE.launch {
            val result = FrostSocialService.createTogetherSession(
                worldName = worldName,
                serverAddress = address,
                serverName = name,
            )
            result.onSuccess { session ->
                ClientPlatform.runOnMain {
                    serverSessionId = session.id
                    serverSessionAddress = address
                    invite(session.id, players)
                }
            }.onFailure {
                SocialErrors.emit("Couldn't send server invite", it)
            }
        }
    }
}
