package org.polyfrost.polyplus.client.social

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.apache.logging.log4j.LogManager
import org.polyfrost.polyplus.client.PolyPlusClient
import org.polyfrost.polyplus.client.frost.FrostAuthService
import org.polyfrost.polyplus.client.network.http.responses.PlayerStatus

object PlayerStatusRepository {
    private val LOGGER = LogManager.getLogger()

    private val lock = Mutex()

    private val _status = MutableStateFlow(PlayerStatus.Online)
    val status = _status.asStateFlow()

    fun refresh() = PolyPlusClient.SCOPE.launch {
        lock.withLock { load() }
    }

    @Volatile private var requested: PlayerStatus? = null

    fun set(status: PlayerStatus) {
        if (status == _status.value) return
        _status.value = status
        requested = status
        PolyPlusClient.SCOPE.launch {
            lock.withLock {
                val target = requested ?: return@withLock
                requested = null
                runCatching {
                    FrostAuthService.setOnlineStatus(target != PlayerStatus.Offline)
                }.onFailure {
                    LOGGER.error("Failed to set status to $target", it)
                    SocialErrors.emit("Couldn't change your status", it)
                    load()
                }
            }
        }
    }

    private suspend fun load() {
        if (requested == null) {
            _status.value = if (FrostAuthService.isSignedIn) _status.value.takeUnless { it == PlayerStatus.Unknown } ?: PlayerStatus.Online else PlayerStatus.Offline
        }
    }
}
