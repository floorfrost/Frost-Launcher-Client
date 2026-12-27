package org.polyfrost.polyplus.client.frost

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.apache.logging.log4j.LogManager
import org.polyfrost.polyplus.PolyPlusConstants
import org.polyfrost.polyplus.client.PolyPlusClient
import org.polyfrost.polyplus.client.network.http.CursorPage
import org.polyfrost.polyplus.client.network.http.responses.BlockedPlayer
import org.polyfrost.polyplus.client.network.http.responses.Friend
import org.polyfrost.polyplus.client.network.http.responses.FriendRequest
import org.polyfrost.polyplus.client.network.http.responses.GroupKind
import org.polyfrost.polyplus.client.network.http.responses.GroupLastMessage
import org.polyfrost.polyplus.client.network.http.responses.GroupMessage
import org.polyfrost.polyplus.client.network.http.responses.GroupMessageSessionInvite
import org.polyfrost.polyplus.client.network.http.responses.GroupSummary
import org.polyfrost.polyplus.client.network.http.responses.PlayerStatus
import org.polyfrost.polyplus.client.network.http.responses.RelationshipKind
import org.polyfrost.polyplus.client.network.http.responses.SessionInvite
import org.polyfrost.polyplus.client.network.http.responses.SessionResponse
import org.polyfrost.polyplus.client.social.FriendsRepository
import org.polyfrost.polyplus.client.social.GroupsRepository
import org.polyfrost.polyplus.client.social.PlayerNamesRepository
import org.polyfrost.polyplus.client.social.SessionsRepository
import org.polyfrost.polyplus.client.social.SocialOverlay
import org.polyfrost.polyplus.client.utils.runSuspendCatching
import org.polyfrost.polyplus.libs.ktor.client.request.delete
import org.polyfrost.polyplus.libs.ktor.client.request.get
import org.polyfrost.polyplus.libs.ktor.client.request.parameter
import org.polyfrost.polyplus.libs.ktor.client.request.post
import org.polyfrost.polyplus.libs.ktor.client.request.put
import org.polyfrost.polyplus.libs.ktor.client.request.request
import org.polyfrost.polyplus.libs.ktor.client.request.setBody
import org.polyfrost.polyplus.libs.ktor.client.statement.bodyAsText
import org.polyfrost.polyplus.libs.ktor.http.ContentType
import org.polyfrost.polyplus.libs.ktor.http.HttpMethod
import org.polyfrost.polyplus.libs.ktor.http.contentType
import org.polyfrost.polyplus.libs.ktor.http.isSuccess
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

object FrostSocialService {
    private val LOGGER = LogManager.getLogger("Frost/Social")
    private const val POLL_INTERVAL_MS = 3_000L
    private const val USERS_REFRESH_INTERVAL_MS = 60_000L
    private const val RELATIONS_REFRESH_INTERVAL_MS = 12_000L
    private const val PRUNE_SWEEP_INTERVAL_MS = 10L * 60L * 1000L
    internal const val ONLINE_STALE_MS = 10L * 60L * 1000L

    private val usersCache = ConcurrentHashMap<String, FrostUserRecord>()
    private val requestPairsByIntId = ConcurrentHashMap<Int, String>()
    private val chatKeyByGroupId = ConcurrentHashMap<Int, String>()
    private val groupIdByChatKey = ConcurrentHashMap<String, Int>()
    private val chatKindByKey = ConcurrentHashMap<String, String>()
    private val chatMembersByKey = ConcurrentHashMap<String, List<String>>()
    private val groupSummaryCache = ConcurrentHashMap<String, GroupSummary>()
    private val messageIdToKey = ConcurrentHashMap<String, String>()
    private val lastChatPruneAt = ConcurrentHashMap<String, Long>()
    private val probedDmPeers = ConcurrentHashMap.newKeySet<String>()
    private val blockedUids = ConcurrentHashMap.newKeySet<String>()
    private val hostedRooms = ConcurrentHashMap<String, HostedRoomMeta>()
    private val roomIdByInviteIntId = ConcurrentHashMap<Int, String>()

    private val usersMutex = Mutex()
    private val relationsMutex = Mutex()

    @Volatile
    private var lastUsersRefreshAt: Long = 0L

    @Volatile
    private var lastRelationsRefreshAt: Long = 0L

    @Volatile
    private var cachedRelationsUid: String = ""

    @Volatile
    private var cachedRelations: List<ParsedRelation> = emptyList()

    @Volatile
    private var poller: Job? = null

    @Volatile
    private var lastObservedIstCycleStart: Long = 0L

    private data class HostedRoomMeta(
        val roomId: String,
        val name: String,
        val eosProductUserId: String?,
        val eosSessionId: String?,
        val serverAddress: String?,
        val serverName: String?,
    )

    data class FrostUserRecord(
        val uid: String,
        val displayName: String,
        val email: String = "",
        val friendCode: String = "",
        val mcUsername: String? = null,
        val mcUuid: String? = null,
        val eosProductUserId: String? = null,
        val online: Boolean = false,
        val lastSeen: Long = 0L,
    )

    private data class ParsedRelation(
        val pairId: String,
        val intId: Int,
        val fromUid: String,
        val fromName: String,
        val fromEmail: String,
        val fromCode: String,
        val toUid: String,
        val toName: String,
        val toEmail: String,
        val toCode: String,
        val status: String,
        val updatedAt: Long,
    )

    fun onSignedIn() {
        lastObservedIstCycleStart = FrostChatRetention.latestIstMidnightEpochMs()
        lastUsersRefreshAt = 0L
        lastRelationsRefreshAt = 0L
        probedDmPeers.clear()
        startPoller()
        PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
            syncEverything(forceFriends = true)
        }
    }

    fun onSignedOut() {
        poller?.cancel()
        poller = null
        lastObservedIstCycleStart = 0L
        lastUsersRefreshAt = 0L
        lastRelationsRefreshAt = 0L
        cachedRelationsUid = ""
        cachedRelations = emptyList()
        usersCache.clear()
        requestPairsByIntId.clear()
        chatKeyByGroupId.clear()
        groupIdByChatKey.clear()
        chatKindByKey.clear()
        chatMembersByKey.clear()
        groupSummaryCache.clear()
        messageIdToKey.clear()
        lastChatPruneAt.clear()
        probedDmPeers.clear()
        hostedRooms.clear()
        roomIdByInviteIntId.clear()
        FriendsRepository.friendsPaging.clear()
        FriendsRepository.incomingPaging.clear()
        FriendsRepository.outgoingPaging.clear()
        GroupsRepository.reset()
    }

    private fun startPoller() {
        if (poller?.isActive == true) return
        poller = PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
            var tick = 0L
            while (isActive) {
                delay(POLL_INTERVAL_MS)
                if (!FrostAuthService.isSignedIn) continue
                tick += 1L
                val now = System.currentTimeMillis()
                val currentCycle = FrostChatRetention.latestIstMidnightEpochMs(now)
                if (lastObservedIstCycleStart in 1L until currentCycle) {
                    lastObservedIstCycleStart = currentCycle
                    probedDmPeers.clear()
                    GroupsRepository.onDailyIstReset(now)
                    FrostAuthService.validToken()?.let { token ->
                        pruneAllKnownChats(token, now)
                    }
                } else if (lastObservedIstCycleStart == 0L) {
                    lastObservedIstCycleStart = currentCycle
                }
                val socialOpen = SocialOverlay.isShowing()
                val syncFriends = socialOpen || (tick % 4L == 0L)
                GroupsRepository.syncGroups()
                if (syncFriends) {
                    FriendsRepository.refreshAll()
                    SessionsRepository.refreshIncoming()
                }
            }
        }
    }

    suspend fun syncEverything(forceFriends: Boolean = false) {
        if (forceFriends) invalidateRelationsCache()
        FriendsRepository.refreshAll()
        GroupsRepository.syncGroups()
        SessionsRepository.refreshIncoming()
    }

    private fun invalidateRelationsCache() {
        lastRelationsRefreshAt = 0L
    }

    private fun stableIntId(key: String): Int =
        (key.hashCode() and 0x7FFFFFFF).coerceAtLeast(1)

    private fun pairIdOf(a: String, b: String): String =
        listOf(a, b).sorted().joinToString("__")

    fun dmChatKey(a: String, b: String): String = "dm__${pairIdOf(a, b)}"

    internal fun isUserOnline(onlineFlag: Boolean, lastSeen: Long, nowMs: Long = System.currentTimeMillis()): Boolean =
        onlineFlag && lastSeen > 0L && nowMs - lastSeen < ONLINE_STALE_MS

    suspend fun findUser(query: String): Result<FrostUserRecord?> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in to Frost."))
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return@withContext Result.success(null)
        refreshUsersDirectory(token, force = true)
        val selfUid = FrostAuthService.uid
        val hit = usersCache.values.firstOrNull { user ->
            user.uid != selfUid && (
                user.uid.equals(needle, ignoreCase = true) ||
                    user.friendCode.equals(needle, ignoreCase = true) ||
                    user.email.equals(needle, ignoreCase = true) ||
                    user.displayName.equals(needle, ignoreCase = true) ||
                    user.mcUsername.equals(needle, ignoreCase = true)
                )
        }
        Result.success(hit)
    }

    suspend fun resolveNames(ids: Collection<String>): Result<Map<String, String>> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.success(emptyMap())
        val missing = ids.filter { it.isNotBlank() && !usersCache.containsKey(it) }.distinct()
        if (missing.isNotEmpty()) {
            refreshUsersDirectory(token, force = false)
            for (uid in missing) {
                if (!usersCache.containsKey(uid)) {
                    fetchSingleUserRecord(uid, token)?.let { rec -> usersCache[uid] = rec }
                }
            }
        }
        val result = LinkedHashMap<String, String>()
        for (id in ids) {
            usersCache[id]?.displayName?.takeIf { it.isNotBlank() }?.let { result[id] = it }
        }
        Result.success(result)
    }

    suspend fun friendsPage(cursor: String?): Result<CursorPage<Friend>> = withContext(Dispatchers.IO) {
        if (cursor != null) return@withContext Result.success(CursorPage(emptyList(), null))
        val session = FrostAuthService.session ?: return@withContext Result.success(CursorPage(emptyList(), null))
        val token = FrostAuthService.validToken() ?: return@withContext Result.success(CursorPage(emptyList(), null))
        refreshUsersDirectory(token, force = SocialOverlay.isShowing())
        val relations = fetchRelations(session.uid, token).getOrElse { return@withContext Result.failure(it) }
        val namesToSeed = LinkedHashMap<String, String>()
        val items = relations.filter { it.status == "accepted" }.mapNotNull { rel ->
            val fromMe = rel.fromUid == session.uid
            val friendUid = if (fromMe) rel.toUid else rel.fromUid
            if (friendUid in blockedUids) return@mapNotNull null
            val profile = usersCache[friendUid]
            val name = profile?.displayName?.ifBlank { null }
                ?: (if (fromMe) rel.toName else rel.fromName).ifBlank { friendUid.take(8) }
            namesToSeed[friendUid] = name
            val online = profile?.online == true
            Friend(
                player = friendUid,
                kind = RelationshipKind.Friend,
                since = Instant.ofEpochMilli(rel.updatedAt.coerceAtLeast(1L)).toString(),
                online = online,
                status = if (online) PlayerStatus.Online else PlayerStatus.Offline,
            )
        }
        PlayerNamesRepository.seed(namesToSeed)
        Result.success(CursorPage(items, null))
    }

    suspend fun incomingRequestsPage(cursor: String?): Result<CursorPage<FriendRequest>> = withContext(Dispatchers.IO) {
        if (cursor != null) return@withContext Result.success(CursorPage(emptyList(), null))
        val session = FrostAuthService.session ?: return@withContext Result.success(CursorPage(emptyList(), null))
        val token = FrostAuthService.validToken() ?: return@withContext Result.success(CursorPage(emptyList(), null))
        val relations = fetchRelations(session.uid, token).getOrElse { return@withContext Result.failure(it) }
        val namesToSeed = LinkedHashMap<String, String>()
        val items = relations.filter { it.status == "pending" && it.toUid == session.uid }.map { rel ->
            namesToSeed[rel.fromUid] = rel.fromName.ifBlank { rel.fromUid.take(8) }
            FriendRequest(
                id = rel.intId,
                player = rel.fromUid,
                createdAt = Instant.ofEpochMilli(rel.updatedAt.coerceAtLeast(1L)).toString(),
            )
        }
        PlayerNamesRepository.seed(namesToSeed)
        Result.success(CursorPage(items, null))
    }

    suspend fun outgoingRequestsPage(cursor: String?): Result<CursorPage<FriendRequest>> = withContext(Dispatchers.IO) {
        if (cursor != null) return@withContext Result.success(CursorPage(emptyList(), null))
        val session = FrostAuthService.session ?: return@withContext Result.success(CursorPage(emptyList(), null))
        val token = FrostAuthService.validToken() ?: return@withContext Result.success(CursorPage(emptyList(), null))
        val relations = fetchRelations(session.uid, token).getOrElse { return@withContext Result.failure(it) }
        val namesToSeed = LinkedHashMap<String, String>()
        val items = relations.filter { it.status == "pending" && it.fromUid == session.uid }.map { rel ->
            namesToSeed[rel.toUid] = rel.toName.ifBlank { rel.toUid.take(8) }
            FriendRequest(
                id = rel.intId,
                player = rel.toUid,
                createdAt = Instant.ofEpochMilli(rel.updatedAt.coerceAtLeast(1L)).toString(),
            )
        }
        PlayerNamesRepository.seed(namesToSeed)
        Result.success(CursorPage(items, null))
    }

    suspend fun sendRequest(targetQueryOrUid: String): Result<FriendRequest?> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Sign in to Frost first."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Session expired."))
        val target = usersCache[targetQueryOrUid] ?: findUser(targetQueryOrUid).getOrNull()
            ?: return@withContext Result.failure(IllegalArgumentException("No Frost player found."))
        val pairId = pairIdOf(session.uid, target.uid)
        val now = System.currentTimeMillis()
        val existingResp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.RTDB_BASE}/friendRequests/$pairId.json") {
                parameter("auth", token)
            }
        }.getOrNull()
        val existingObj = runCatching {
            val txt = existingResp?.takeIf { it.status.isSuccess() }?.bodyAsText()?.trim().orEmpty()
            if (txt.isEmpty() || txt == "null") null else FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), txt)
        }.getOrNull()
        val status = existingObj?.get("status")?.jsonPrimitive?.content
        if (status == "pending" && existingObj["toUid"]?.jsonPrimitive?.content == session.uid) {
            val patch = buildJsonObject {
                put("status", "accepted")
                put("updatedAt", now)
            }.toString()
            val resp = PolyPlusClient.HTTP.request("${FrostFirebaseConfig.RTDB_BASE}/friendRequests/$pairId.json") {
                method = HttpMethod.Patch
                parameter("auth", token)
                contentType(ContentType.Application.Json)
                setBody(patch)
            }
            check(resp.status.isSuccess()) { "Accept failed (${resp.status})" }
            invalidateRelationsCache()
            return@withContext Result.success(null)
        }
        if (status == "accepted") return@withContext Result.success(null)

        val payload = buildJsonObject {
            put("participants", JsonArray(listOf(JsonPrimitive(session.uid), JsonPrimitive(target.uid)).sortedBy { it.content }))
            put("fromUid", session.uid)
            put("fromName", session.displayName)
            put("fromEmail", session.email)
            put("fromCode", FrostAuthService.deriveFriendCode(session.uid))
            put("toUid", target.uid)
            put("toName", target.displayName)
            put("toEmail", target.email)
            put("toCode", target.friendCode)
            put("status", "pending")
            put("createdAt", now)
            put("updatedAt", now)
        }.toString()
        val putResp = PolyPlusClient.HTTP.put("${FrostFirebaseConfig.RTDB_BASE}/friendRequests/$pairId.json") {
            parameter("auth", token)
            contentType(ContentType.Application.Json)
            setBody(payload)
        }
        check(putResp.status.isSuccess()) { "Friend request failed (${putResp.status})" }
        invalidateRelationsCache()
        val intId = stableIntId(pairId)
        requestPairsByIntId[intId] = pairId
        Result.success(FriendRequest(intId, target.uid, Instant.ofEpochMilli(now).toString()))
    }

    suspend fun acceptRequest(intId: Int): Result<Unit> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val pairId = requestPairsByIntId[intId] ?: return@withContext Result.failure(IllegalArgumentException("Request not found"))
        val patch = buildJsonObject {
            put("status", "accepted")
            put("updatedAt", System.currentTimeMillis())
        }.toString()
        val resp = PolyPlusClient.HTTP.request("${FrostFirebaseConfig.RTDB_BASE}/friendRequests/$pairId.json") {
            method = HttpMethod.Patch
            parameter("auth", token)
            contentType(ContentType.Application.Json)
            setBody(patch)
        }
        check(resp.status.isSuccess()) { "Accept failed (${resp.status})" }
        invalidateRelationsCache()
        Result.success(Unit)
    }

    suspend fun declineOrRemoveByIntId(intId: Int): Result<Unit> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val pairId = requestPairsByIntId[intId] ?: return@withContext Result.failure(IllegalArgumentException("Request not found"))
        PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.RTDB_BASE}/friendRequests/$pairId.json") {
            parameter("auth", token)
        }
        invalidateRelationsCache()
        Result.success(Unit)
    }

    suspend fun removeFriend(friendUid: String): Result<Unit> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val pairId = pairIdOf(session.uid, friendUid)
        PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.RTDB_BASE}/friendRequests/$pairId.json") {
            parameter("auth", token)
        }
        invalidateRelationsCache()
        Result.success(Unit)
    }

    suspend fun blockedPage(cursor: String?): Result<CursorPage<BlockedPlayer>> {
        if (cursor != null) return Result.success(CursorPage(emptyList(), null))
        return Result.success(CursorPage(blockedUids.map { BlockedPlayer(it, Instant.now().toString()) }, null))
    }

    suspend fun blockPlayer(uid: String): Result<Unit> {
        blockedUids.add(uid)
        removeFriend(uid)
        return Result.success(Unit)
    }

    suspend fun unblockPlayer(uid: String): Result<Unit> {
        blockedUids.remove(uid)
        return Result.success(Unit)
    }

    suspend fun listGroups(): Result<CursorPage<GroupSummary>> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.success(CursorPage(emptyList(), null))
        val token = FrostAuthService.validToken() ?: return@withContext Result.success(CursorPage(emptyList(), null))

        val indexResp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.RTDB_BASE}/frostUserChats/${session.uid}.json") {
                parameter("auth", token)
            }
        }.getOrElse {
            LOGGER.debug("Failed to poll frostUserChats for {}: {}", session.uid, it.toString())
            return@withContext Result.failure(it)
        }
        if (!indexResp.status.isSuccess()) {
            return@withContext Result.failure(IllegalStateException("RTDB frostUserChats returned ${indexResp.status}"))
        }
        val indexText = indexResp.bodyAsText().trim()
        val chatKeys = if (indexText == "null" || indexText.isEmpty()) {
            LinkedHashSet()
        } else {
            val obj = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), indexText) }.getOrNull()
                ?: return@withContext Result.failure(IllegalStateException("Invalid frostUserChats JSON payload"))
            obj.entries.mapNotNullTo(LinkedHashSet()) { (key, el) ->
                if (el is JsonPrimitive && el.booleanOrNull == false) null else key
            }
        }

        // Recover DM threads created directly under frostChats if frostUserChats wasn't indexed for any accepted friend yet.
        val unindexedFriendKeys = cachedRelations
            .filter { it.status == "accepted" && (it.fromUid == session.uid || it.toUid == session.uid) }
            .map { if (it.fromUid == session.uid) it.toUid else it.fromUid }
            .filter { peerUid ->
                val dmKey = dmChatKey(session.uid, peerUid)
                dmKey !in chatKeys && probedDmPeers.add(peerUid)
            }
            .map { dmChatKey(session.uid, it) }

        val discoveredFromPeers = coroutineScope {
            unindexedFriendKeys.map { dmKey ->
                async {
                    val metaObj = fetchChatMeta(dmKey, token)
                    if (metaObj != null) {
                        linkUserChat(session.uid, dmKey, token)
                        dmKey to metaObj
                    } else {
                        null
                    }
                }
            }.awaitAll().filterNotNull().toMap()
        }

        val allChatKeys = (chatKeys + discoveredFromPeers.keys).toList()
        if (allChatKeys.isEmpty()) {
            return@withContext Result.success(CursorPage(emptyList(), null))
        }

        val metaByChatKey = coroutineScope {
            allChatKeys.map { chatKey ->
                async {
                    val obj = discoveredFromPeers[chatKey] ?: fetchChatMeta(chatKey, token)
                    chatKey to obj
                }
            }.awaitAll().toMap()
        }

        val now = System.currentTimeMillis()
        val summaries = mutableListOf<GroupSummary>()
        val unresolvedMemberIds = LinkedHashSet<String>()
        for (chatKey in allChatKeys) {
            val obj = metaByChatKey[chatKey]
            if (obj == null) {
                groupSummaryCache[chatKey]?.let { summaries += it }
                continue
            }
            val summary = parseChatMetaSummary(chatKey, obj, session.uid, now)
            groupSummaryCache[chatKey] = summary
            summaries += summary
            for (member in summary.members) {
                if (member != session.uid && !usersCache.containsKey(member)) {
                    unresolvedMemberIds.add(member)
                }
            }
            val lastObj = obj["lastMessage"] as? JsonObject
            val lastAt = lastObj?.get("sentAt")?.jsonPrimitive?.longOrNull ?: 0L
            val lastExpired = lastObj != null && isMessageExpired(lastAt, now)
            if (lastExpired || now - (lastChatPruneAt[chatKey] ?: 0L) >= PRUNE_SWEEP_INTERVAL_MS) {
                lastChatPruneAt[chatKey] = now
                PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
                    pruneExpiredMessagesForChat(chatKey, token, now, clearLastMessageIfExpired = lastExpired)
                }
            }
        }
        if (unresolvedMemberIds.isNotEmpty()) {
            resolveNames(unresolvedMemberIds)
        }
        Result.success(CursorPage(summaries, null))
    }

    private suspend fun fetchChatMeta(chatKey: String, token: String): JsonObject? {
        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/meta.json") {
                parameter("auth", token)
            }
        }.getOrNull() ?: return null
        if (!resp.status.isSuccess()) return null
        val txt = resp.bodyAsText().trim()
        if (txt == "null" || txt.isEmpty()) return null
        return runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), txt) }.getOrNull()
    }

    internal fun parseChatMetaSummary(
        chatKey: String,
        obj: JsonObject,
        selfUid: String,
        nowMs: Long = System.currentTimeMillis(),
    ): GroupSummary {
        val gid = stableIntId(chatKey)
        val kindStr = obj["kind"]?.jsonPrimitive?.content ?: if (chatKey.startsWith("grp_")) "group" else "dm"
        val kind = if (kindStr == "group") GroupKind.Group else GroupKind.Dm
        val name = obj["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val members = parseMembersFromMeta(chatKey, obj)
        chatKeyByGroupId[gid] = chatKey
        groupIdByChatKey[chatKey] = gid
        chatKindByKey[chatKey] = kindStr
        chatMembersByKey[chatKey] = members

        val lastObj = obj["lastMessage"] as? JsonObject
        val lastAt = lastObj?.get("sentAt")?.jsonPrimitive?.longOrNull ?: 0L
        val lastExpired = lastObj != null && isMessageExpired(lastAt, nowMs)
        val lastMsg = if (lastExpired) {
            null
        } else {
            lastObj?.let {
                val content = it["content"]?.jsonPrimitive?.content?.takeIf { c -> c.isNotBlank() } ?: return@let null
                val sender = it["sender"]?.jsonPrimitive?.content?.takeIf { s -> s.isNotBlank() } ?: return@let null
                GroupLastMessage(content, sender, Instant.ofEpochMilli(lastAt.coerceAtLeast(1L)).toString())
            }
        }
        val lastReadAt = (obj["readAt"] as? JsonObject)?.get(selfUid)?.jsonPrimitive?.longOrNull ?: 0L
        val unread = lastMsg != null && lastMsg.sender != selfUid && lastAt > lastReadAt
        return GroupSummary(
            id = gid,
            kind = kind,
            name = name,
            members = members,
            lastMessage = lastMsg,
            unread = unread,
        )
    }

    internal fun parseMembersFromMeta(chatKey: String, obj: JsonObject): List<String> {
        val parsed = when (val el = obj["members"]) {
            is JsonObject -> el.entries.mapNotNull { (uid, active) ->
                val flag = (active as? JsonPrimitive)?.booleanOrNull ?: true
                if (flag && uid.isNotBlank()) uid else null
            }
            is JsonArray -> el.mapNotNull { (it as? JsonPrimitive)?.content?.takeIf { uid -> uid.isNotBlank() } }
            else -> emptyList()
        }
        if (parsed.isNotEmpty()) return parsed.distinct()
        if (chatKey.startsWith("dm__")) {
            return chatKey.removePrefix("dm__").split("__").filter { it.isNotBlank() }
        }
        return emptyList()
    }

    suspend fun openDirectMessage(friendUid: String): Result<GroupSummary> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val chatKey = dmChatKey(session.uid, friendUid)
        val gid = stableIntId(chatKey)
        val members = listOf(session.uid, friendUid).sorted()
        chatKeyByGroupId[gid] = chatKey
        groupIdByChatKey[chatKey] = gid
        chatKindByKey[chatKey] = "dm"
        chatMembersByKey[chatKey] = members

        val existingObj = fetchChatMeta(chatKey, token)
        if (existingObj == null) {
            val membersObj = buildJsonObject { members.forEach { put(it, true) } }
            val meta = buildJsonObject {
                put("kind", "dm")
                put("members", membersObj)
                put("createdAt", System.currentTimeMillis())
            }.toString()
            val putResp = PolyPlusClient.HTTP.put("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/meta.json") {
                parameter("auth", token)
                contentType(ContentType.Application.Json)
                setBody(meta)
            }
            check(putResp.status.isSuccess()) { "Failed to open chat (${putResp.status})" }
        }
        linkUserChat(session.uid, chatKey, token)
        linkUserChat(friendUid, chatKey, token)
        val summary = existingObj?.let { parseChatMetaSummary(chatKey, it, session.uid) }
            ?: GroupSummary(id = gid, kind = GroupKind.Dm, name = null, members = members)
        groupSummaryCache[chatKey] = summary
        Result.success(summary)
    }

    suspend fun createGroup(name: String, members: List<String>): Result<GroupSummary> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val allMembers = (listOf(session.uid) + members).distinct().sorted()
        val chatKey = "grp_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val gid = stableIntId(chatKey)
        chatKeyByGroupId[gid] = chatKey
        groupIdByChatKey[chatKey] = gid
        chatKindByKey[chatKey] = "group"
        chatMembersByKey[chatKey] = allMembers

        val membersObj = buildJsonObject { allMembers.forEach { put(it, true) } }
        val meta = buildJsonObject {
            put("kind", "group")
            put("name", name)
            put("members", membersObj)
            put("createdAt", System.currentTimeMillis())
        }.toString()
        val putResp = PolyPlusClient.HTTP.put("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/meta.json") {
            parameter("auth", token)
            contentType(ContentType.Application.Json)
            setBody(meta)
        }
        check(putResp.status.isSuccess()) { "Failed to create group (${putResp.status})" }
        allMembers.forEach { linkUserChat(it, chatKey, token) }
        val summary = GroupSummary(id = gid, kind = GroupKind.Group, name = name, members = allMembers)
        groupSummaryCache[chatKey] = summary
        Result.success(summary)
    }

    suspend fun addMember(groupId: Int, memberUid: String): Result<Unit> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val chatKey = chatKeyByGroupId[groupId] ?: return@withContext Result.failure(IllegalArgumentException("Unknown chat"))
        val existingObj = fetchChatMeta(chatKey, token)
        val current = existingObj?.let { parseMembersFromMeta(chatKey, it) } ?: chatMembersByKey[chatKey].orEmpty()
        val next = (current + memberUid).distinct().sorted()
        chatMembersByKey[chatKey] = next
        val resp = PolyPlusClient.HTTP.put("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/meta/members/$memberUid.json") {
            parameter("auth", token)
            contentType(ContentType.Application.Json)
            setBody("true")
        }
        check(resp.status.isSuccess()) { "Failed to add member (${resp.status})" }
        linkUserChat(memberUid, chatKey, token)
        Result.success(Unit)
    }

    suspend fun removeMember(groupId: Int, memberUid: String): Result<Unit> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val chatKey = chatKeyByGroupId[groupId] ?: return@withContext Result.failure(IllegalArgumentException("Unknown chat"))
        val existingObj = fetchChatMeta(chatKey, token)
        val current = existingObj?.let { parseMembersFromMeta(chatKey, it) } ?: chatMembersByKey[chatKey].orEmpty()
        chatMembersByKey[chatKey] = current.filterNot { it == memberUid }
        PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/meta/members/$memberUid.json") {
            parameter("auth", token)
        }
        PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.RTDB_BASE}/frostUserChats/$memberUid/$chatKey.json") {
            parameter("auth", token)
        }
        Result.success(Unit)
    }

    suspend fun loadMessages(groupId: Int): Result<List<GroupMessage>> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.success(emptyList())
        val chatKey = chatKeyByGroupId[groupId] ?: return@withContext Result.success(emptyList())
        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/messages.json") {
                parameter("auth", token)
            }
        }.getOrElse { return@withContext Result.failure(it) }
        if (!resp.status.isSuccess()) {
            return@withContext Result.failure(IllegalStateException("RTDB messages returned ${resp.status}"))
        }
        val txt = resp.bodyAsText().trim()
        if (txt == "null" || txt.isEmpty()) return@withContext Result.success(emptyList())
        val obj = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), txt) }.getOrElse {
            return@withContext Result.failure(it)
        }
        val now = System.currentTimeMillis()
        lastChatPruneAt[chatKey] = now
        val expiredKeys = expiredMessageKeys(obj, now)
        if (expiredKeys.isNotEmpty()) {
            val totalEntries = obj.entries.count { it.value is JsonObject }
            val allExpired = expiredKeys.size >= totalEntries
            PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
                deleteExpiredMessagesInRtdb(chatKey, totalEntries, expiredKeys, token, clearLastMessage = allExpired)
            }
        }
        Result.success(parseMessagesObject(groupId, obj, nowMs = now))
    }

    internal fun isMessageExpired(
        sentAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean = FrostChatRetention.isMessageExpired(sentAtMs, nowMs)

    internal fun expiredFirestoreDocIds(
        docs: List<FirestoreDocument>,
        nowMs: Long = System.currentTimeMillis(),
    ): List<String> = docs.mapNotNull { doc ->
        val sentAtMs = FrostFirestoreRest.long(doc.fields, "sentAt") ?: 0L
        if (isMessageExpired(sentAtMs, nowMs)) doc.id else null
    }

    internal fun expiredMessageKeys(
        obj: JsonObject,
        nowMs: Long = System.currentTimeMillis(),
    ): List<String> = obj.entries.mapNotNull { (key, el) ->
        val m = el as? JsonObject ?: return@mapNotNull null
        val sentAtMs = m["sentAt"]?.jsonPrimitive?.longOrNull ?: 0L
        if (isMessageExpired(sentAtMs, nowMs)) key else null
    }

    internal fun parseMessagesObject(
        groupId: Int,
        obj: JsonObject,
        nowMs: Long? = null,
    ): List<GroupMessage> {
        val parsed = obj.entries.mapNotNull { (key, el) ->
            val m = el as? JsonObject ?: return@mapNotNull null
            val sentAtMs = m["sentAt"]?.jsonPrimitive?.longOrNull ?: 0L
            if (nowMs != null && isMessageExpired(sentAtMs, nowMs)) return@mapNotNull null
            parseLegacyJsonMessage(groupId, key, m)
        }
        return parsed.sortedWith(compareBy<Triple<Long, String, GroupMessage>>({ it.first }, { it.second }))
            .map { it.third }
    }

    internal fun parseFirestoreMessages(
        groupId: Int,
        docs: List<FirestoreDocument>,
        nowMs: Long? = null,
    ): List<GroupMessage> {
        val parsed = docs.mapNotNull { doc ->
            val sentAtMs = FrostFirestoreRest.long(doc.fields, "sentAt") ?: 0L
            if (nowMs != null && isMessageExpired(sentAtMs, nowMs)) return@mapNotNull null
            parseFirestoreMessage(groupId, doc)
        }
        return parsed.sortedWith(compareBy<Triple<Long, String, GroupMessage>>({ it.first }, { it.second }))
            .map { it.third }
    }

    private suspend fun pruneAllKnownChats(token: String, nowMs: Long) {
        val keys = chatKeyByGroupId.values.toSet()
        for (chatKey in keys) {
            lastChatPruneAt[chatKey] = nowMs
            pruneExpiredMessagesForChat(chatKey, token, nowMs, clearLastMessageIfExpired = true)
        }
    }

    private suspend fun pruneExpiredMessagesForChat(
        chatKey: String,
        token: String,
        nowMs: Long,
        clearLastMessageIfExpired: Boolean,
    ) {
        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/messages.json") {
                parameter("auth", token)
            }
        }.getOrNull()
        val txt = resp?.takeIf { it.status.isSuccess() }?.bodyAsText()?.trim().orEmpty()
        val obj = if (txt.isEmpty() || txt == "null") {
            null
        } else {
            runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), txt) }.getOrNull()
        }
        if (obj == null) {
            if (clearLastMessageIfExpired) {
                runSuspendCatching {
                    PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/meta/lastMessage.json") {
                        parameter("auth", token)
                    }
                }
            }
            return
        }
        val expiredKeys = expiredMessageKeys(obj, nowMs)
        val totalEntries = obj.entries.count { it.value is JsonObject }
        val allExpired = totalEntries > 0 && expiredKeys.size >= totalEntries
        if (expiredKeys.isNotEmpty() || clearLastMessageIfExpired) {
            deleteExpiredMessagesInRtdb(
                chatKey = chatKey,
                totalEntries = totalEntries,
                expiredKeys = expiredKeys,
                token = token,
                clearLastMessage = clearLastMessageIfExpired || allExpired,
            )
        }
    }

    private suspend fun deleteExpiredMessagesInRtdb(
        chatKey: String,
        totalEntries: Int,
        expiredKeys: List<String>,
        token: String,
        clearLastMessage: Boolean,
    ) {
        if (expiredKeys.isNotEmpty()) {
            var bulkSucceeded = false
            if (totalEntries > 0 && expiredKeys.size >= totalEntries) {
                val resp = runSuspendCatching {
                    PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/messages.json") {
                        parameter("auth", token)
                    }
                }.getOrNull()
                bulkSucceeded = resp?.status?.isSuccess() == true
            } else {
                val patchPayload = buildJsonObject {
                    expiredKeys.forEach { put(it, JsonNull) }
                }.toString()
                val resp = runSuspendCatching {
                    PolyPlusClient.HTTP.request("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/messages.json") {
                        method = HttpMethod.Patch
                        parameter("auth", token)
                        contentType(ContentType.Application.Json)
                        setBody(patchPayload)
                    }
                }.getOrNull()
                bulkSucceeded = resp?.status?.isSuccess() == true
            }
            if (!bulkSucceeded) {
                for (key in expiredKeys) {
                    runSuspendCatching {
                        PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/messages/$key.json") {
                            parameter("auth", token)
                        }
                    }
                }
            }
        }
        if (clearLastMessage) {
            runSuspendCatching {
                PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/meta/lastMessage.json") {
                    parameter("auth", token)
                }
            }
        }
    }

    private fun parseLegacyJsonMessage(groupId: Int, key: String, m: JsonObject): Triple<Long, String, GroupMessage>? {
        val sender = m["sender"]?.jsonPrimitive?.content ?: return null
        val content = m["content"]?.jsonPrimitive?.content ?: return null
        val sentAtMs = m["sentAt"]?.jsonPrimitive?.longOrNull ?: 0L
        val editedAtMs = m["editedAt"]?.jsonPrimitive?.longOrNull
        val numId = stableMessageId(key, sentAtMs)
        messageIdToKey["$groupId:$numId"] = key
        val invite = (m["sessionInvite"] as? JsonObject)?.let(::parseLegacyMessageInvite)
        val message = GroupMessage(
            id = numId,
            sender = sender,
            content = content,
            sentAt = Instant.ofEpochMilli(sentAtMs.coerceAtLeast(1L)).toString(),
            editedAt = editedAtMs?.let { Instant.ofEpochMilli(it).toString() },
            sessionInvite = invite,
        )
        return Triple(sentAtMs, key, message)
    }

    private fun parseFirestoreMessage(groupId: Int, doc: FirestoreDocument): Triple<Long, String, GroupMessage>? {
        val fields = doc.fields
        val sender = FrostFirestoreRest.str(fields, "sender") ?: return null
        val content = FrostFirestoreRest.str(fields, "content")?.takeIf { it.isNotBlank() } ?: return null
        val sentAtMs = FrostFirestoreRest.long(fields, "sentAt") ?: 0L
        val editedAtMs = FrostFirestoreRest.long(fields, "editedAt")
        val numId = stableMessageId(doc.id, sentAtMs)
        messageIdToKey["$groupId:${numId}"] = doc.id
        val invite = FrostFirestoreRest.mapFields(fields, "sessionInvite")?.let(::parseFirestoreMessageInvite)
        val message = GroupMessage(
            id = numId,
            sender = sender,
            content = content,
            sentAt = Instant.ofEpochMilli(sentAtMs.coerceAtLeast(1L)).toString(),
            editedAt = editedAtMs?.let { Instant.ofEpochMilli(it).toString() },
            sessionInvite = invite,
        )
        return Triple(sentAtMs, doc.id, message)
    }

    private fun parseLegacyMessageInvite(obj: JsonObject): GroupMessageSessionInvite? {
        val sessionId = obj["sessionId"]?.jsonPrimitive?.content ?: return null
        val id = obj["id"]?.jsonPrimitive?.intOrNull ?: stableIntId(sessionId)
        val status = obj["status"]?.jsonPrimitive?.content ?: "pending"
        val serverAddress = obj["serverAddress"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val serverName = obj["serverName"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        return GroupMessageSessionInvite(
            id = id,
            sessionId = sessionId,
            status = status,
            serverAddress = serverAddress,
            serverName = serverName,
        )
    }

    private fun parseFirestoreMessageInvite(fields: JsonObject): GroupMessageSessionInvite? {
        val sessionId = FrostFirestoreRest.str(fields, "sessionId") ?: return null
        val id = FrostFirestoreRest.long(fields, "id")?.toInt() ?: stableIntId(sessionId)
        val status = FrostFirestoreRest.str(fields, "status") ?: "pending"
        val serverAddress = FrostFirestoreRest.str(fields, "serverAddress")?.takeIf { it.isNotBlank() }
        val serverName = FrostFirestoreRest.str(fields, "serverName")?.takeIf { it.isNotBlank() }
        return GroupMessageSessionInvite(
            id = id,
            sessionId = sessionId,
            status = status,
            serverAddress = serverAddress,
            serverName = serverName,
        )
    }

    suspend fun sendMessage(
        groupId: Int,
        content: String,
        sessionInvite: GroupMessageSessionInvite? = null,
    ): Result<GroupMessage> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val chatKey = chatKeyByGroupId[groupId] ?: return@withContext Result.failure(IllegalArgumentException("Unknown chat"))
        val now = System.currentTimeMillis()
        val msgPayload = buildJsonObject {
            put("sender", session.uid)
            put("content", content)
            put("sentAt", now)
            if (sessionInvite != null) {
                put("sessionInvite", buildJsonObject {
                    put("id", sessionInvite.id)
                    put("sessionId", sessionInvite.sessionId)
                    put("status", sessionInvite.status)
                    sessionInvite.serverAddress?.let { put("serverAddress", it) }
                    sessionInvite.serverName?.let { put("serverName", it) }
                })
            }
        }.toString()
        val postResp = PolyPlusClient.HTTP.post("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/messages.json") {
            parameter("auth", token)
            contentType(ContentType.Application.Json)
            setBody(msgPayload)
        }
        check(postResp.status.isSuccess()) { "Failed to send message (${postResp.status})" }
        val msgKey = runCatching {
            FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), postResp.bodyAsText())["name"]?.jsonPrimitive?.content
        }.getOrNull() ?: "${now}_${abs(content.hashCode())}"
        val numId = stableMessageId(msgKey, now)
        messageIdToKey["$groupId:$numId"] = msgKey

        val knownMembers = chatMembersByKey[chatKey]?.takeIf { it.isNotEmpty() }
            ?: if (chatKey.startsWith("dm__")) chatKey.removePrefix("dm__").split("__").filter { it.isNotBlank() }.sorted() else listOf(session.uid)
        val kindStr = chatKindByKey[chatKey] ?: if (chatKey.startsWith("grp_")) "group" else "dm"
        val membersObj = buildJsonObject { knownMembers.forEach { put(it, true) } }
        val metaPatch = buildJsonObject {
            put("kind", kindStr)
            put("members", membersObj)
            put("lastMessage", buildJsonObject {
                put("sender", session.uid)
                put("content", content)
                put("sentAt", now)
            })
        }.toString()
        PolyPlusClient.HTTP.request("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/meta.json") {
            method = HttpMethod.Patch
            parameter("auth", token)
            contentType(ContentType.Application.Json)
            setBody(metaPatch)
        }
        val readPatch = buildJsonObject { put(session.uid, now) }.toString()
        PolyPlusClient.HTTP.request("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/meta/readAt.json") {
            method = HttpMethod.Patch
            parameter("auth", token)
            contentType(ContentType.Application.Json)
            setBody(readPatch)
        }
        knownMembers.forEach { memberUid -> linkUserChat(memberUid, chatKey, token) }

        Result.success(
            GroupMessage(
                id = numId,
                sender = session.uid,
                content = content,
                sentAt = Instant.ofEpochMilli(now).toString(),
                editedAt = null,
                sessionInvite = sessionInvite,
            ),
        )
    }

    suspend fun editMessage(groupId: Int, messageId: Long, content: String): Result<GroupMessage> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val chatKey = chatKeyByGroupId[groupId] ?: return@withContext Result.failure(IllegalArgumentException("Unknown chat"))
        val msgKey = messageIdToKey["$groupId:$messageId"] ?: return@withContext Result.failure(IllegalArgumentException("Unknown message"))
        val now = System.currentTimeMillis()
        val patch = buildJsonObject {
            put("content", content)
            put("editedAt", now)
        }.toString()
        PolyPlusClient.HTTP.request("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/messages/$msgKey.json") {
            method = HttpMethod.Patch
            parameter("auth", token)
            contentType(ContentType.Application.Json)
            setBody(patch)
        }
        Result.success(
            GroupMessage(
                id = messageId,
                sender = session.uid,
                content = content,
                sentAt = Instant.ofEpochMilli(now).toString(),
                editedAt = Instant.ofEpochMilli(now).toString(),
            ),
        )
    }

    suspend fun deleteMessage(groupId: Int, messageId: Long): Result<Unit> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val chatKey = chatKeyByGroupId[groupId] ?: return@withContext Result.failure(IllegalArgumentException("Unknown chat"))
        val msgKey = messageIdToKey["$groupId:$messageId"] ?: return@withContext Result.success(Unit)
        PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/messages/$msgKey.json") {
            parameter("auth", token)
        }
        Result.success(Unit)
    }

    suspend fun markRead(groupId: Int): Result<Unit> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.success(Unit)
        val token = FrostAuthService.validToken() ?: return@withContext Result.success(Unit)
        val chatKey = chatKeyByGroupId[groupId] ?: return@withContext Result.success(Unit)
        val readPatch = buildJsonObject { put(session.uid, System.currentTimeMillis()) }.toString()
        PolyPlusClient.HTTP.request("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/meta/readAt.json") {
            method = HttpMethod.Patch
            parameter("auth", token)
            contentType(ContentType.Application.Json)
            setBody(readPatch)
        }
        Result.success(Unit)
    }

    suspend fun linkEosPuid(puid: String): Result<Unit> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        runSuspendCatching {
            val payload = buildJsonObject {
                put("eosProductUserId", puid)
                put("updatedAt", System.currentTimeMillis())
            }.toString()
            val resp = PolyPlusClient.HTTP.request("${FrostFirebaseConfig.RTDB_BASE}/frostUsers/${session.uid}.json") {
                method = HttpMethod.Patch
                parameter("auth", token)
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
            check(resp.status.isSuccess()) { "Failed to link EOS PUID (${resp.status})" }
            usersCache[session.uid]?.let { cached -> usersCache[session.uid] = cached.copy(eosProductUserId = puid) }
            Unit
        }
    }

    suspend fun createTogetherSession(
        eosSessionId: String? = null,
        eosProductUserId: String? = null,
        worldName: String? = null,
        serverAddress: String? = null,
        serverName: String? = null,
    ): Result<SessionResponse> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Sign in to Frost first."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Frost session expired."))
        runSuspendCatching {
            val roomId = "mc_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            val now = System.currentTimeMillis()
            val cleanServerAddr = serverAddress?.trim()?.takeIf { it.isNotEmpty() }
            val cleanServerName = serverName?.trim()?.takeIf { it.isNotEmpty() }
            val roomTitle = cleanServerName ?: worldName?.trim()?.takeIf { it.isNotEmpty() } ?: "${session.displayName}'s world"
            val payload = buildJsonObject {
                put("roomId", roomId)
                put("name", roomTitle)
                put("hostUid", session.uid)
                put("hostName", session.displayName)
                put("status", "open")
                put("maxPeers", 8)
                eosProductUserId?.takeIf { it.isNotBlank() }?.let { put("eosProductUserId", it) }
                eosSessionId?.takeIf { it.isNotBlank() }?.let { put("eosSessionId", it) }
                put("hostedServer", buildJsonObject {
                    put("motd", roomTitle)
                    put("mcVersion", PolyPlusConstants.MINECRAFT_VERSION)
                    put("software", PolyPlusConstants.LOADER)
                    cleanServerAddr?.let { put("directAddress", it) }
                    put("active", true)
                    put("ready", true)
                    put("updatedAt", now)
                })
                put("updatedAt", now)
            }.toString()
            val resp = PolyPlusClient.HTTP.put("${FrostFirebaseConfig.RTDB_BASE}/togetherRooms/$roomId.json") {
                parameter("auth", token)
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
            check(resp.status.isSuccess()) { "Firebase togetherRooms write failed (${resp.status})" }
            roomIdByInviteIntId[stableIntId(roomId)] = roomId
            hostedRooms[roomId] = HostedRoomMeta(roomId, roomTitle, eosProductUserId, eosSessionId, cleanServerAddr, cleanServerName)
            SessionResponse(
                id = roomId,
                eosSessionId = eosSessionId,
                expiresAt = Instant.ofEpochMilli(now + 12L * 3600_000L).toString(),
                eosProductUserId = eosProductUserId,
                serverAddress = cleanServerAddr,
                serverName = cleanServerName,
            )
        }
    }

    suspend fun updateTogetherSessionEos(
        roomId: String,
        eosSessionId: String,
        eosProductUserId: String? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        runSuspendCatching {
            val payload = buildJsonObject {
                put("eosSessionId", eosSessionId)
                eosProductUserId?.takeIf { it.isNotBlank() }?.let { put("eosProductUserId", it) }
                put("updatedAt", System.currentTimeMillis())
            }.toString()
            val resp = PolyPlusClient.HTTP.request("${FrostFirebaseConfig.RTDB_BASE}/togetherRooms/$roomId.json") {
                method = HttpMethod.Patch
                parameter("auth", token)
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
            check(resp.status.isSuccess()) { "Failed to update together room EOS info (${resp.status})" }
            hostedRooms.computeIfPresent(roomId) { _, old ->
                old.copy(eosSessionId = eosSessionId, eosProductUserId = eosProductUserId ?: old.eosProductUserId)
            }
            Unit
        }
    }

    suspend fun closeTogetherSession(roomId: String): Result<Unit> = withContext(Dispatchers.IO) {
        hostedRooms.remove(roomId)
        val token = FrostAuthService.validToken() ?: return@withContext Result.success(Unit)
        runSuspendCatching {
            val now = System.currentTimeMillis()
            val payload = buildJsonObject {
                put("status", "closed")
                put("updatedAt", now)
                put("hostedServer", buildJsonObject {
                    put("active", false)
                    put("ready", false)
                    put("updatedAt", now)
                })
            }.toString()
            PolyPlusClient.HTTP.request("${FrostFirebaseConfig.RTDB_BASE}/togetherRooms/$roomId.json") {
                method = HttpMethod.Patch
                parameter("auth", token)
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
            Unit
        }
    }

    suspend fun inviteToTogetherSession(roomId: String, friendUid: String): Result<SessionInvite> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Sign in to Frost first."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Frost session expired."))
        runSuspendCatching {
            val now = System.currentTimeMillis()
            val invResp = PolyPlusClient.HTTP.put("${FrostFirebaseConfig.RTDB_BASE}/togetherRooms/$roomId/invitedUids/$friendUid.json") {
                parameter("auth", token)
                contentType(ContentType.Application.Json)
                setBody("true")
            }
            check(invResp.status.isSuccess()) { "Failed to invite friend (${invResp.status})" }
            runSuspendCatching {
                PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.RTDB_BASE}/togetherRooms/$roomId/declinedUids/$friendUid.json") {
                    parameter("auth", token)
                }
            }
            runSuspendCatching {
                val tsPatch = buildJsonObject { put("updatedAt", now) }.toString()
                PolyPlusClient.HTTP.request("${FrostFirebaseConfig.RTDB_BASE}/togetherRooms/$roomId.json") {
                    method = HttpMethod.Patch
                    parameter("auth", token)
                    contentType(ContentType.Application.Json)
                    setBody(tsPatch)
                }
            }
            val meta = hostedRooms[roomId] ?: fetchRoomMeta(roomId, token)
            val inviteId = stableIntId(roomId)
            roomIdByInviteIntId[inviteId] = roomId
            val dm = openDirectMessage(friendUid).getOrNull()
            if (dm != null) {
                val content = if (!meta?.serverAddress.isNullOrBlank()) {
                    "Invited you to ${meta?.serverName ?: meta?.serverAddress}"
                } else {
                    "Invited you to their world"
                }
                sendMessage(
                    dm.id,
                    content,
                    GroupMessageSessionInvite(
                        id = inviteId,
                        sessionId = roomId,
                        status = "pending",
                        serverAddress = meta?.serverAddress,
                        serverName = meta?.serverName,
                    ),
                )
            }
            SessionInvite(
                id = inviteId,
                sessionId = roomId,
                sender = session.uid,
                eosProductUserId = meta?.eosProductUserId,
                eosSessionId = meta?.eosSessionId,
                createdAt = Instant.ofEpochMilli(now).toString(),
                status = "pending",
                minecraftVersion = PolyPlusConstants.MINECRAFT_VERSION,
                loader = PolyPlusConstants.LOADER,
                serverAddress = meta?.serverAddress,
                serverName = meta?.serverName,
            )
        }
    }

    suspend fun respondTogetherInvite(invite: SessionInvite, newStatus: String): Result<Unit> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val roomId = roomIdByInviteIntId[invite.id] ?: invite.sessionId
        runSuspendCatching {
            if (newStatus == "declined") {
                PolyPlusClient.HTTP.put("${FrostFirebaseConfig.RTDB_BASE}/togetherRooms/$roomId/declinedUids/${session.uid}.json") {
                    parameter("auth", token)
                    contentType(ContentType.Application.Json)
                    setBody("true")
                }
                PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.RTDB_BASE}/togetherRooms/$roomId/invitedUids/${session.uid}.json") {
                    parameter("auth", token)
                }
            } else {
                PolyPlusClient.HTTP.put("${FrostFirebaseConfig.RTDB_BASE}/togetherRooms/$roomId/acceptedUids/${session.uid}.json") {
                    parameter("auth", token)
                    contentType(ContentType.Application.Json)
                    setBody("true")
                }
            }
            updateInviteCardStatus(invite, newStatus, token)
            Unit
        }
    }

    private suspend fun updateInviteCardStatus(invite: SessionInvite, newStatus: String, token: String) {
        val myUid = FrostAuthService.uid ?: return
        val dmKey = dmChatKey(myUid, invite.sender)
        val msgResp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$dmKey/messages.json") {
                parameter("auth", token)
            }
        }.getOrNull() ?: return
        if (!msgResp.status.isSuccess()) return
        val raw = msgResp.bodyAsText().trim()
        if (raw == "null" || raw.isEmpty()) return
        val obj = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), raw) }.getOrNull() ?: return
        for ((key, el) in obj.entries) {
            val inv = (el as? JsonObject)?.get("sessionInvite") as? JsonObject ?: continue
            val sid = inv["sessionId"]?.jsonPrimitive?.content ?: continue
            val invId = inv["id"]?.jsonPrimitive?.intOrNull ?: stableIntId(sid)
            if (sid == invite.sessionId || invId == invite.id) {
                PolyPlusClient.HTTP.request("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$dmKey/messages/$key/sessionInvite.json") {
                    method = HttpMethod.Patch
                    parameter("auth", token)
                    contentType(ContentType.Application.Json)
                    setBody(buildJsonObject { put("status", newStatus) }.toString())
                }
            }
        }
    }

    private suspend fun fetchRoomMeta(roomId: String, token: String): HostedRoomMeta? {
        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.RTDB_BASE}/togetherRooms/$roomId.json") {
                parameter("auth", token)
            }
        }.getOrNull() ?: return null
        if (!resp.status.isSuccess()) return null
        val txt = resp.bodyAsText().trim()
        if (txt == "null" || txt.isEmpty()) return null
        val r = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), txt) }.getOrNull() ?: return null
        val hosted = r["hostedServer"] as? JsonObject
        val serverAddress = hosted?.get("directAddress")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        val serverName = hosted?.get("motd")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: r["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        return HostedRoomMeta(
            roomId = roomId,
            name = r["name"]?.jsonPrimitive?.content ?: "World",
            eosProductUserId = r["eosProductUserId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
            eosSessionId = r["eosSessionId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
            serverAddress = serverAddress,
            serverName = serverName,
        )
    }

    suspend fun incomingTogetherInvites(): Result<List<SessionInvite>> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.success(emptyList())
        val token = FrostAuthService.validToken() ?: return@withContext Result.success(emptyList())
        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.RTDB_BASE}/togetherRooms.json") {
                parameter("auth", token)
            }
        }.getOrNull() ?: return@withContext Result.success(emptyList())
        if (!resp.status.isSuccess()) return@withContext Result.success(emptyList())
        val txt = resp.bodyAsText().trim()
        if (txt == "null" || txt.isEmpty()) return@withContext Result.success(emptyList())
        val obj = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), txt) }.getOrNull()
            ?: return@withContext Result.success(emptyList())
        if (usersCache.isEmpty()) refreshUsersDirectory(token, force = false)
        val invites = parseTogetherRooms(session.uid, obj, usersCache)
        for ((roomId, el) in obj.entries) {
            val r = el as? JsonObject ?: continue
            val hostUid = r["hostUid"]?.jsonPrimitive?.content ?: continue
            val hostName = r["hostName"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            if (hostName != null) PlayerNamesRepository.seed(mapOf(hostUid to hostName))
            roomIdByInviteIntId[stableIntId(roomId)] = roomId
        }
        Result.success(invites)
    }

    internal fun parseTogetherRooms(
        myUid: String,
        obj: JsonObject,
        users: Map<String, FrostUserRecord> = emptyMap(),
    ): List<SessionInvite> {
        val invites = mutableListOf<SessionInvite>()
        for ((roomId, el) in obj.entries) {
            val r = el as? JsonObject ?: continue
            val hostUid = r["hostUid"]?.jsonPrimitive?.content ?: continue
            val roomStatus = r["status"]?.jsonPrimitive?.content ?: "open"
            if (hostUid == myUid || roomStatus == "closed") continue
            val hosted = r["hostedServer"] as? JsonObject
            if (hosted?.get("active")?.jsonPrimitive?.booleanOrNull == false) continue
            val declined = (r["declinedUids"] as? JsonObject)?.get(myUid)?.jsonPrimitive?.booleanOrNull == true
            if (declined) continue
            val invited = when (val invEl = r["invitedUids"]) {
                is JsonObject -> invEl[myUid]?.jsonPrimitive?.booleanOrNull == true
                is JsonArray -> invEl.any { it.jsonPrimitive.content == myUid }
                else -> false
            }
            if (!invited) continue
            val accepted = (r["acceptedUids"] as? JsonObject)?.get(myUid)?.jsonPrimitive?.booleanOrNull == true
            val updatedAt = r["updatedAt"]?.jsonPrimitive?.longOrNull ?: 1L
            val mcVersion = hosted?.get("mcVersion")?.jsonPrimitive?.content
            val loader = hosted?.get("software")?.jsonPrimitive?.content
            val serverAddress = hosted?.get("directAddress")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            val serverName = hosted?.get("motd")?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: r["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            val eosPuid = r["eosProductUserId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                ?: users[hostUid]?.eosProductUserId
            val eosSessionId = r["eosSessionId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            invites += SessionInvite(
                id = stableIntId(roomId),
                sessionId = roomId,
                sender = hostUid,
                eosProductUserId = eosPuid,
                eosSessionId = eosSessionId,
                createdAt = Instant.ofEpochMilli(updatedAt.coerceAtLeast(1L)).toString(),
                status = if (accepted) "accepted" else "pending",
                minecraftVersion = mcVersion,
                loader = loader,
                serverAddress = serverAddress,
                serverName = serverName,
            )
        }
        return invites
    }

    private suspend fun linkUserChat(uid: String, chatKey: String, token: String) {
        if (uid.isBlank() || chatKey.isBlank()) return
        runSuspendCatching {
            PolyPlusClient.HTTP.put("${FrostFirebaseConfig.RTDB_BASE}/frostUserChats/$uid/$chatKey.json") {
                parameter("auth", token)
                contentType(ContentType.Application.Json)
                setBody("true")
            }
        }
    }

    private suspend fun fetchSingleUserRecord(uid: String, token: String): FrostUserRecord? {
        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.RTDB_BASE}/frostUsers/$uid.json") {
                parameter("auth", token)
            }
        }.getOrNull() ?: return null
        if (!resp.status.isSuccess()) return null
        val txt = resp.bodyAsText().trim()
        if (txt == "null" || txt.isEmpty()) return null
        val obj = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), txt) }.getOrNull() ?: return null
        val now = System.currentTimeMillis()
        val displayName = obj["displayName"]?.jsonPrimitive?.content.orEmpty()
        val lastSeen = obj["lastSeen"]?.jsonPrimitive?.longOrNull ?: 0L
        val onlineRaw = obj["online"]?.jsonPrimitive?.booleanOrNull ?: false
        val rec = FrostUserRecord(
            uid = obj["uid"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: uid,
            displayName = displayName,
            email = obj["email"]?.jsonPrimitive?.content.orEmpty(),
            friendCode = obj["friendCode"]?.jsonPrimitive?.content ?: FrostAuthService.deriveFriendCode(uid),
            mcUsername = obj["mcUsername"]?.jsonPrimitive?.content,
            mcUuid = obj["mcUuid"]?.jsonPrimitive?.content,
            eosProductUserId = obj["eosProductUserId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
            online = isUserOnline(onlineRaw, lastSeen, now),
            lastSeen = lastSeen,
        )
        if (displayName.isNotBlank()) PlayerNamesRepository.seed(mapOf(uid to displayName))
        return rec
    }

    private suspend fun refreshUsersDirectory(token: String, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && usersCache.isNotEmpty() && now - lastUsersRefreshAt < USERS_REFRESH_INTERVAL_MS) {
            return
        }
        usersMutex.withLock {
            val checkNow = System.currentTimeMillis()
            if (!force && usersCache.isNotEmpty() && checkNow - lastUsersRefreshAt < USERS_REFRESH_INTERVAL_MS) {
                return
            }
            val resp = runSuspendCatching {
                PolyPlusClient.HTTP.get("${FrostFirebaseConfig.RTDB_BASE}/frostUsers.json") {
                    parameter("auth", token)
                }
            }.getOrNull() ?: return
            if (!resp.status.isSuccess()) return
            val text = resp.bodyAsText().trim()
            if (text == "null" || text.isEmpty()) return
            val obj = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), text) }.getOrNull() ?: return
            lastUsersRefreshAt = checkNow
            val names = LinkedHashMap<String, String>()
            for ((uid, el) in obj.entries) {
                val u = el as? JsonObject ?: continue
                val resolvedUid = u["uid"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: uid
                val displayName = u["displayName"]?.jsonPrimitive?.content.orEmpty()
                val lastSeen = u["lastSeen"]?.jsonPrimitive?.longOrNull ?: 0L
                val onlineRaw = u["online"]?.jsonPrimitive?.booleanOrNull ?: false
                val record = FrostUserRecord(
                    uid = resolvedUid,
                    displayName = displayName,
                    email = u["email"]?.jsonPrimitive?.content.orEmpty(),
                    friendCode = u["friendCode"]?.jsonPrimitive?.content ?: FrostAuthService.deriveFriendCode(resolvedUid),
                    mcUsername = u["mcUsername"]?.jsonPrimitive?.content,
                    mcUuid = u["mcUuid"]?.jsonPrimitive?.content,
                    eosProductUserId = u["eosProductUserId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                    online = isUserOnline(onlineRaw, lastSeen, checkNow),
                    lastSeen = lastSeen,
                )
                usersCache[resolvedUid] = record
                if (displayName.isNotBlank()) names[resolvedUid] = displayName
            }
            if (names.isNotEmpty()) PlayerNamesRepository.seed(names)
        }
    }

    private suspend fun fetchRelations(myUid: String, token: String): Result<List<ParsedRelation>> = relationsMutex.withLock {
        val now = System.currentTimeMillis()
        if (cachedRelationsUid == myUid && now - lastRelationsRefreshAt < RELATIONS_REFRESH_INTERVAL_MS) {
            return@withLock Result.success(cachedRelations)
        }
        runSuspendCatching {
            val resp = PolyPlusClient.HTTP.get("${FrostFirebaseConfig.RTDB_BASE}/friendRequests.json") {
                parameter("auth", token)
            }
            check(resp.status.isSuccess()) { "RTDB friendRequests returned ${resp.status}" }
            val text = resp.bodyAsText().trim()
            val out = if (text == "null" || text.isEmpty()) {
                emptyList()
            } else {
                val obj = FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), text)
                val list = mutableListOf<ParsedRelation>()
                for ((pairId, el) in obj.entries) {
                    val r = el as? JsonObject ?: continue
                    val fromUid = r["fromUid"]?.jsonPrimitive?.content.orEmpty()
                    val toUid = r["toUid"]?.jsonPrimitive?.content.orEmpty()
                    if (fromUid != myUid && toUid != myUid) continue
                    val intId = stableIntId(pairId)
                    requestPairsByIntId[intId] = pairId
                    list += ParsedRelation(
                        pairId = pairId,
                        intId = intId,
                        fromUid = fromUid,
                        fromName = r["fromName"]?.jsonPrimitive?.content.orEmpty(),
                        fromEmail = r["fromEmail"]?.jsonPrimitive?.content.orEmpty(),
                        fromCode = r["fromCode"]?.jsonPrimitive?.content.orEmpty(),
                        toUid = toUid,
                        toName = r["toName"]?.jsonPrimitive?.content.orEmpty(),
                        toEmail = r["toEmail"]?.jsonPrimitive?.content.orEmpty(),
                        toCode = r["toCode"]?.jsonPrimitive?.content.orEmpty(),
                        status = r["status"]?.jsonPrimitive?.content.orEmpty(),
                        updatedAt = r["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0L,
                    )
                }
                list
            }
            cachedRelationsUid = myUid
            cachedRelations = out
            lastRelationsRefreshAt = System.currentTimeMillis()
            out
        }
    }

    private fun stableMessageId(key: String, sentAtMs: Long): Long =
        (sentAtMs shl 16) or ((key.hashCode().toLong()) and 0xFFFFL)
}
