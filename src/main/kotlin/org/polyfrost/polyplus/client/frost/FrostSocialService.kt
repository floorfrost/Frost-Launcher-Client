package org.polyfrost.polyplus.client.frost

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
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
import org.polyfrost.polyplus.libs.ktor.client.request.header
import org.polyfrost.polyplus.libs.ktor.client.request.post
import org.polyfrost.polyplus.libs.ktor.client.request.request
import org.polyfrost.polyplus.libs.ktor.client.request.setBody
import org.polyfrost.polyplus.libs.ktor.client.statement.bodyAsText
import org.polyfrost.polyplus.libs.ktor.http.ContentType
import org.polyfrost.polyplus.libs.ktor.http.HttpHeaders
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
    private const val RELATIONS_REFRESH_INTERVAL_MS = 12_000L
    private const val OVERLAY_RELATIONS_REFRESH_MS = 3_000L
    internal const val ONLINE_STALE_MS = 10L * 60L * 1000L

    private val usersCache = ConcurrentHashMap<String, FrostUserRecord>()
    private val requestPairsByIntId = ConcurrentHashMap<Int, String>()
    private val chatKeyByGroupId = ConcurrentHashMap<Int, String>()
    private val groupIdByChatKey = ConcurrentHashMap<String, Int>()
    private val chatKindByKey = ConcurrentHashMap<String, String>()
    private val chatMembersByKey = ConcurrentHashMap<String, List<String>>()
    private val groupSummaryCache = ConcurrentHashMap<String, GroupSummary>()
    private val messageIdToKey = ConcurrentHashMap<String, String>()
    private val blockedUids = ConcurrentHashMap.newKeySet<String>()
    private val hostedRooms = ConcurrentHashMap<String, HostedRoomMeta>()
    private val roomIdByInviteIntId = ConcurrentHashMap<Int, String>()

    private val relationsMutex = Mutex()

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
        lastRelationsRefreshAt = 0L
        startPoller()
        PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
            syncEverything(forceFriends = true)
        }
    }

    fun onSignedOut() {
        poller?.cancel()
        poller = null
        lastObservedIstCycleStart = 0L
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
                    GroupsRepository.onDailyIstReset(now)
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
        val needle = query.trim()
        if (needle.isEmpty()) return@withContext Result.success(null)
        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.apiBase()}/api/users/search?q=${FrostFirebaseConfig.urlEncode(needle)}") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
        }.getOrElse { return@withContext Result.failure(it) }
        if (!resp.status.isSuccess()) {
            return@withContext Result.failure(IllegalStateException("User search returned ${resp.status}"))
        }
        val obj = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText()) }.getOrNull()
        val arr = obj?.get("users") as? JsonArray ?: return@withContext Result.success(null)
        val now = System.currentTimeMillis()
        val selfUid = FrostAuthService.uid
        val parsed = arr.mapNotNull { (it as? JsonObject)?.let { u -> parseUserRecord(u, now) } }
            .filter { it.uid != selfUid }
        parsed.forEach { rec ->
            usersCache[rec.uid] = rec
            if (rec.displayName.isNotBlank()) PlayerNamesRepository.seed(mapOf(rec.uid to rec.displayName))
        }
        Result.success(parsed.firstOrNull())
    }

    suspend fun resolveNames(ids: Collection<String>): Result<Map<String, String>> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.success(emptyMap())
        val missing = ids.filter { it.isNotBlank() && !usersCache.containsKey(it) }.distinct()
        if (missing.isNotEmpty()) {
            val now = System.currentTimeMillis()
            for (chunk in missing.chunked(50)) {
                val payload = buildJsonObject {
                    put("uids", JsonArray(chunk.map(::JsonPrimitive)))
                }.toString()
                val resp = runSuspendCatching {
                    PolyPlusClient.HTTP.post("${FrostFirebaseConfig.apiBase()}/api/users/batch") {
                        header(HttpHeaders.Authorization, "Bearer $token")
                        contentType(ContentType.Application.Json)
                        setBody(payload)
                    }
                }.getOrNull()
                if (resp != null && resp.status.isSuccess()) {
                    val obj = runCatching {
                        FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText())
                    }.getOrNull()
                    val usersMap = obj?.get("users") as? JsonObject
                    if (usersMap != null) {
                        val names = LinkedHashMap<String, String>()
                        for ((uid, el) in usersMap.entries) {
                            val u = el as? JsonObject ?: continue
                            val rec = parseUserRecord(u, now, uid) ?: continue
                            usersCache[rec.uid] = rec
                            if (rec.displayName.isNotBlank()) names[rec.uid] = rec.displayName
                        }
                        if (names.isNotEmpty()) PlayerNamesRepository.seed(names)
                    }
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
        val relations = fetchRelations(session.uid, token, force = SocialOverlay.isShowing()).getOrElse {
            return@withContext Result.failure(it)
        }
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
        FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Sign in to Frost first."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Session expired."))
        val target = usersCache[targetQueryOrUid] ?: findUser(targetQueryOrUid).getOrNull()
            ?: return@withContext Result.failure(IllegalArgumentException("No Frost player found."))
        val payload = buildJsonObject {
            put("targetUid", target.uid)
            put("toName", target.displayName)
            put("toEmail", target.email)
            put("toCode", target.friendCode)
        }.toString()
        val resp = PolyPlusClient.HTTP.post("${FrostFirebaseConfig.apiBase()}/api/friends/request") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(payload)
        }
        check(resp.status.isSuccess()) { "Friend request failed (${resp.status})" }
        invalidateRelationsCache()
        val root = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText()) }.getOrNull()
        val rel = root?.get("relation") as? JsonObject
        val relStatus = rel?.get("status")?.jsonPrimitive?.contentOrNull
        if (relStatus == "accepted") return@withContext Result.success(null)
        val pairId = rel?.get("id")?.jsonPrimitive?.contentOrNull ?: pairIdOf(FrostAuthService.uid.orEmpty(), target.uid)
        val updatedAt = rel?.get("updatedAt")?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
        val intId = stableIntId(pairId)
        requestPairsByIntId[intId] = pairId
        Result.success(FriendRequest(intId, target.uid, Instant.ofEpochMilli(updatedAt.coerceAtLeast(1L)).toString()))
    }

    suspend fun acceptRequest(intId: Int): Result<Unit> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val pairId = requestPairsByIntId[intId] ?: return@withContext Result.failure(IllegalArgumentException("Request not found"))
        val resp = PolyPlusClient.HTTP.post("${FrostFirebaseConfig.apiBase()}/api/friends/${FrostFirebaseConfig.urlEncode(pairId)}/accept") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        check(resp.status.isSuccess()) { "Accept failed (${resp.status})" }
        invalidateRelationsCache()
        Result.success(Unit)
    }

    suspend fun declineOrRemoveByIntId(intId: Int): Result<Unit> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val pairId = requestPairsByIntId[intId] ?: return@withContext Result.failure(IllegalArgumentException("Request not found"))
        PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.apiBase()}/api/friends/${FrostFirebaseConfig.urlEncode(pairId)}") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        invalidateRelationsCache()
        Result.success(Unit)
    }

    suspend fun removeFriend(friendUid: String): Result<Unit> = withContext(Dispatchers.IO) {
        FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.apiBase()}/api/friends/${FrostFirebaseConfig.urlEncode(friendUid)}") {
            header(HttpHeaders.Authorization, "Bearer $token")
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

        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.apiBase()}/api/chats") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
        }.getOrElse {
            LOGGER.debug("Failed to poll Cloudflare chats for {}: {}", session.uid, it.toString())
            return@withContext Result.failure(it)
        }
        if (!resp.status.isSuccess()) {
            return@withContext Result.failure(IllegalStateException("Cloudflare chats returned ${resp.status}"))
        }
        val root = runCatching {
            FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText())
        }.getOrNull() ?: return@withContext Result.failure(IllegalStateException("Invalid Cloudflare chats JSON payload"))

        val chatsArr = root["chats"] as? JsonArray ?: return@withContext Result.success(CursorPage(emptyList(), null))
        val now = System.currentTimeMillis()
        val summaries = mutableListOf<GroupSummary>()
        val unresolvedMemberIds = LinkedHashSet<String>()
        for (el in chatsArr) {
            val chatObj = el as? JsonObject ?: continue
            val chatKey = chatObj["chatKey"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            val summary = parseChatMetaSummary(chatKey, chatObj, session.uid, now)
            groupSummaryCache[chatKey] = summary
            summaries += summary
            for (member in summary.members) {
                if (member != session.uid && !usersCache.containsKey(member)) {
                    unresolvedMemberIds.add(member)
                }
            }
        }
        if (unresolvedMemberIds.isNotEmpty()) {
            resolveNames(unresolvedMemberIds)
        }
        Result.success(CursorPage(summaries, null))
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
        val resp = PolyPlusClient.HTTP.post("${FrostFirebaseConfig.apiBase()}/api/chats/dm") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("friendUid", friendUid) }.toString())
        }
        check(resp.status.isSuccess()) { "Failed to open chat (${resp.status})" }
        val root = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText()) }.getOrNull()
        val chatObj = root?.get("chat") as? JsonObject
        val chatKey = chatObj?.get("chatKey")?.jsonPrimitive?.contentOrNull ?: dmChatKey(session.uid, friendUid)
        val gid = stableIntId(chatKey)
        val summary = chatObj?.let { parseChatMetaSummary(chatKey, it, session.uid) }
            ?: GroupSummary(id = gid, kind = GroupKind.Dm, name = null, members = listOf(session.uid, friendUid).sorted())
        groupSummaryCache[chatKey] = summary
        Result.success(summary)
    }

    suspend fun createGroup(name: String, members: List<String>): Result<GroupSummary> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val body = buildJsonObject {
            put("name", name)
            put("members", JsonArray((listOf(session.uid) + members).distinct().map(::JsonPrimitive)))
        }.toString()
        val resp = PolyPlusClient.HTTP.post("${FrostFirebaseConfig.apiBase()}/api/chats/group") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        check(resp.status.isSuccess()) { "Failed to create group (${resp.status})" }
        val root = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText()) }.getOrNull()
        val chatObj = root?.get("chat") as? JsonObject
        val chatKey = chatObj?.get("chatKey")?.jsonPrimitive?.contentOrNull
            ?: "grp_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val summary = chatObj?.let { parseChatMetaSummary(chatKey, it, session.uid) }
            ?: GroupSummary(
                id = stableIntId(chatKey),
                kind = GroupKind.Group,
                name = name,
                members = (listOf(session.uid) + members).distinct().sorted(),
            )
        groupSummaryCache[chatKey] = summary
        Result.success(summary)
    }

    suspend fun addMember(groupId: Int, memberUid: String): Result<Unit> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val chatKey = chatKeyByGroupId[groupId] ?: return@withContext Result.failure(IllegalArgumentException("Unknown chat"))
        val resp = PolyPlusClient.HTTP.post("${FrostFirebaseConfig.apiBase()}/api/chats/${FrostFirebaseConfig.urlEncode(chatKey)}/members") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("memberUid", memberUid) }.toString())
        }
        check(resp.status.isSuccess()) { "Failed to add member (${resp.status})" }
        chatMembersByKey[chatKey] = (chatMembersByKey[chatKey].orEmpty() + memberUid).distinct().sorted()
        Result.success(Unit)
    }

    suspend fun removeMember(groupId: Int, memberUid: String): Result<Unit> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val chatKey = chatKeyByGroupId[groupId] ?: return@withContext Result.failure(IllegalArgumentException("Unknown chat"))
        PolyPlusClient.HTTP.delete(
            "${FrostFirebaseConfig.apiBase()}/api/chats/${FrostFirebaseConfig.urlEncode(chatKey)}/members/${FrostFirebaseConfig.urlEncode(memberUid)}",
        ) {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        chatMembersByKey[chatKey] = chatMembersByKey[chatKey].orEmpty().filterNot { it == memberUid }
        Result.success(Unit)
    }

    suspend fun loadMessages(groupId: Int): Result<List<GroupMessage>> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.success(emptyList())
        val chatKey = chatKeyByGroupId[groupId] ?: return@withContext Result.success(emptyList())
        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.apiBase()}/api/chats/${FrostFirebaseConfig.urlEncode(chatKey)}/messages?limit=50") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
        }.getOrElse { return@withContext Result.failure(it) }
        if (!resp.status.isSuccess()) {
            return@withContext Result.failure(IllegalStateException("Cloudflare messages returned ${resp.status}"))
        }
        val obj = runCatching {
            FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText())
        }.getOrElse { return@withContext Result.failure(it) }
        val arr = obj["messages"] as? JsonArray ?: return@withContext Result.success(emptyList())
        Result.success(parseCloudflareMessagesPayload(groupId, arr, nowMs = System.currentTimeMillis()))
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

    internal fun parseCloudflareMessagesPayload(
        groupId: Int,
        messages: JsonArray,
        nowMs: Long = System.currentTimeMillis(),
    ): List<GroupMessage> {
        val parsed = messages.mapNotNull { el ->
            val m = el as? JsonObject ?: return@mapNotNull null
            val key = m["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val sentAtMs = m["sentAt"]?.jsonPrimitive?.longOrNull ?: 0L
            if (isMessageExpired(sentAtMs, nowMs)) return@mapNotNull null
            parseLegacyJsonMessage(groupId, key, m)
        }
        return parsed.sortedWith(compareBy<Triple<Long, String, GroupMessage>>({ it.first }, { it.second }))
            .map { it.third }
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
            put("content", content)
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
        val postResp = PolyPlusClient.HTTP.post("${FrostFirebaseConfig.apiBase()}/api/chats/${FrostFirebaseConfig.urlEncode(chatKey)}/messages") {
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(msgPayload)
        }
        check(postResp.status.isSuccess()) { "Failed to send message (${postResp.status})" }
        val root = runCatching {
            FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), postResp.bodyAsText())
        }.getOrNull()
        val msgObj = root?.get("message") as? JsonObject
        val msgKey = msgObj?.get("id")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: "${now}_${abs(content.hashCode())}"
        val sentAtMs = msgObj?.get("sentAt")?.jsonPrimitive?.longOrNull ?: now
        val numId = stableMessageId(msgKey, sentAtMs)
        messageIdToKey["$groupId:$numId"] = msgKey

        Result.success(
            GroupMessage(
                id = numId,
                sender = session.uid,
                content = content,
                sentAt = Instant.ofEpochMilli(sentAtMs).toString(),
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
        }.toString()
        val resp = PolyPlusClient.HTTP.request(
            "${FrostFirebaseConfig.apiBase()}/api/chats/${FrostFirebaseConfig.urlEncode(chatKey)}/messages/${FrostFirebaseConfig.urlEncode(msgKey)}",
        ) {
            method = HttpMethod.Patch
            header(HttpHeaders.Authorization, "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(patch)
        }
        check(resp.status.isSuccess()) { "Failed to edit message (${resp.status})" }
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
        PolyPlusClient.HTTP.delete(
            "${FrostFirebaseConfig.apiBase()}/api/chats/${FrostFirebaseConfig.urlEncode(chatKey)}/messages/${FrostFirebaseConfig.urlEncode(msgKey)}",
        ) {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        Result.success(Unit)
    }

    suspend fun markRead(groupId: Int): Result<Unit> = withContext(Dispatchers.IO) {
        FrostAuthService.session ?: return@withContext Result.success(Unit)
        val token = FrostAuthService.validToken() ?: return@withContext Result.success(Unit)
        val chatKey = chatKeyByGroupId[groupId] ?: return@withContext Result.success(Unit)
        PolyPlusClient.HTTP.post("${FrostFirebaseConfig.apiBase()}/api/chats/${FrostFirebaseConfig.urlEncode(chatKey)}/read") {
            header(HttpHeaders.Authorization, "Bearer $token")
        }
        Result.success(Unit)
    }

    suspend fun linkEosPuid(puid: String): Result<Unit> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        runSuspendCatching {
            val payload = buildJsonObject {
                put("online", true)
                put("eosProductUserId", puid)
            }.toString()
            val resp = PolyPlusClient.HTTP.post("${FrostFirebaseConfig.apiBase()}/api/users/presence") {
                header(HttpHeaders.Authorization, "Bearer $token")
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
            val now = System.currentTimeMillis()
            val cleanServerAddr = serverAddress?.trim()?.takeIf { it.isNotEmpty() }
            val cleanServerName = serverName?.trim()?.takeIf { it.isNotEmpty() }
            val roomTitle = cleanServerName ?: worldName?.trim()?.takeIf { it.isNotEmpty() } ?: "${session.displayName}'s world"
            val roomIdCandidate = "mc_${UUID.randomUUID().toString().replace("-", "").take(12)}"
            val payload = buildJsonObject {
                put("roomId", roomIdCandidate)
                put("name", roomTitle)
                put("displayName", session.displayName)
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
            }.toString()
            val resp = PolyPlusClient.HTTP.post("${FrostFirebaseConfig.apiBase()}/api/rooms") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(payload)
            }
            check(resp.status.isSuccess()) { "Cloudflare /api/rooms write failed (${resp.status})" }
            val root = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText()) }.getOrNull()
            val roomId = (root?.get("room") as? JsonObject)?.get("roomId")?.jsonPrimitive?.contentOrNull
                ?: roomIdCandidate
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
            }.toString()
            val resp = PolyPlusClient.HTTP.request("${FrostFirebaseConfig.apiBase()}/api/rooms/${FrostFirebaseConfig.urlEncode(roomId)}") {
                method = HttpMethod.Patch
                header(HttpHeaders.Authorization, "Bearer $token")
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
            PolyPlusClient.HTTP.post("${FrostFirebaseConfig.apiBase()}/api/rooms/${FrostFirebaseConfig.urlEncode(roomId)}/close") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
            Unit
        }
    }

    suspend fun inviteToTogetherSession(roomId: String, friendUid: String): Result<SessionInvite> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Sign in to Frost first."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Frost session expired."))
        runSuspendCatching {
            val now = System.currentTimeMillis()
            val invResp = PolyPlusClient.HTTP.post("${FrostFirebaseConfig.apiBase()}/api/rooms/${FrostFirebaseConfig.urlEncode(roomId)}/invite") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("friendUid", friendUid) }.toString())
            }
            check(invResp.status.isSuccess()) { "Failed to invite friend (${invResp.status})" }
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
        FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val roomId = roomIdByInviteIntId[invite.id] ?: invite.sessionId
        runSuspendCatching {
            val resp = PolyPlusClient.HTTP.post("${FrostFirebaseConfig.apiBase()}/api/rooms/${FrostFirebaseConfig.urlEncode(roomId)}/respond") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody(buildJsonObject { put("status", newStatus) }.toString())
            }
            check(resp.status.isSuccess()) { "Failed to respond to room invite (${resp.status})" }
            updateInviteCardStatus(invite, newStatus, token)
            Unit
        }
    }

    private suspend fun updateInviteCardStatus(invite: SessionInvite, newStatus: String, token: String) {
        val myUid = FrostAuthService.uid ?: return
        val dmKey = dmChatKey(myUid, invite.sender)
        val msgResp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.apiBase()}/api/chats/${FrostFirebaseConfig.urlEncode(dmKey)}/messages?limit=50") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
        }.getOrNull() ?: return
        if (!msgResp.status.isSuccess()) return
        val root = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), msgResp.bodyAsText()) }.getOrNull() ?: return
        val arr = root["messages"] as? JsonArray ?: return
        for (el in arr) {
            val m = el as? JsonObject ?: continue
            val msgId = m["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            val inv = m["sessionInvite"] as? JsonObject ?: continue
            val sid = inv["sessionId"]?.jsonPrimitive?.contentOrNull ?: continue
            val invId = inv["id"]?.jsonPrimitive?.intOrNull ?: stableIntId(sid)
            if (sid == invite.sessionId || invId == invite.id) {
                runSuspendCatching {
                    PolyPlusClient.HTTP.request(
                        "${FrostFirebaseConfig.apiBase()}/api/chats/${FrostFirebaseConfig.urlEncode(dmKey)}/messages/${FrostFirebaseConfig.urlEncode(msgId)}/invite",
                    ) {
                        method = HttpMethod.Patch
                        header(HttpHeaders.Authorization, "Bearer $token")
                        contentType(ContentType.Application.Json)
                        setBody(buildJsonObject { put("status", newStatus) }.toString())
                    }
                }
            }
        }
    }

    private suspend fun fetchRoomMeta(roomId: String, token: String): HostedRoomMeta? {
        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.apiBase()}/api/rooms/${FrostFirebaseConfig.urlEncode(roomId)}") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
        }.getOrNull() ?: return null
        if (!resp.status.isSuccess()) return null
        val root = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText()) }.getOrNull() ?: return null
        val r = (root["room"] as? JsonObject) ?: root
        val hosted = r["hostedServer"] as? JsonObject
        val serverAddress = hosted?.get("directAddress")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val serverName = hosted?.get("motd")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: r["name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        return HostedRoomMeta(
            roomId = roomId,
            name = r["name"]?.jsonPrimitive?.contentOrNull ?: "World",
            eosProductUserId = r["eosProductUserId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            eosSessionId = r["eosSessionId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            serverAddress = serverAddress,
            serverName = serverName,
        )
    }

    suspend fun incomingTogetherInvites(): Result<List<SessionInvite>> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.success(emptyList())
        val token = FrostAuthService.validToken() ?: return@withContext Result.success(emptyList())
        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.apiBase()}/api/rooms") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
        }.getOrNull() ?: return@withContext Result.success(emptyList())
        if (!resp.status.isSuccess()) return@withContext Result.success(emptyList())
        val root = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText()) }.getOrNull()
            ?: return@withContext Result.success(emptyList())
        val arr = root["rooms"] as? JsonArray ?: return@withContext Result.success(emptyList())
        val roomsMapObj = buildJsonObject {
            for (el in arr) {
                val r = el as? JsonObject ?: continue
                val roomId = r["roomId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
                put(roomId, r)
            }
        }
        val missingHosts = arr.mapNotNull { (it as? JsonObject)?.get("hostUid")?.jsonPrimitive?.contentOrNull }
            .filter { it.isNotBlank() && !usersCache.containsKey(it) }
            .distinct()
        if (missingHosts.isNotEmpty()) {
            resolveNames(missingHosts)
        }
        val invites = parseTogetherRooms(session.uid, roomsMapObj, usersCache)
        for ((roomId, el) in roomsMapObj.entries) {
            val r = el as? JsonObject ?: continue
            val hostUid = r["hostUid"]?.jsonPrimitive?.contentOrNull ?: continue
            val hostName = r["hostName"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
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

    private fun parseUserRecord(u: JsonObject, nowMs: Long, fallbackUid: String = ""): FrostUserRecord? {
        val resolvedUid = u["uid"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: fallbackUid
        if (resolvedUid.isBlank()) return null
        val displayName = u["displayName"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val lastSeen = u["lastSeen"]?.jsonPrimitive?.longOrNull ?: 0L
        val onlineRaw = u["online"]?.jsonPrimitive?.booleanOrNull ?: false
        return FrostUserRecord(
            uid = resolvedUid,
            displayName = displayName,
            email = u["email"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            friendCode = u["friendCode"]?.jsonPrimitive?.contentOrNull ?: FrostAuthService.deriveFriendCode(resolvedUid),
            mcUsername = u["mcUsername"]?.jsonPrimitive?.contentOrNull,
            mcUuid = u["mcUuid"]?.jsonPrimitive?.contentOrNull,
            eosProductUserId = u["eosProductUserId"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() },
            online = isUserOnline(onlineRaw, lastSeen, nowMs),
            lastSeen = lastSeen,
        )
    }

    private suspend fun fetchRelations(myUid: String, token: String, force: Boolean = false): Result<List<ParsedRelation>> = relationsMutex.withLock {
        val now = System.currentTimeMillis()
        val ttl = if (SocialOverlay.isShowing()) OVERLAY_RELATIONS_REFRESH_MS else RELATIONS_REFRESH_INTERVAL_MS
        if (!force && cachedRelationsUid == myUid && now - lastRelationsRefreshAt < ttl) {
            return@withLock Result.success(cachedRelations)
        }
        runSuspendCatching {
            val resp = PolyPlusClient.HTTP.get("${FrostFirebaseConfig.apiBase()}/api/friends") {
                header(HttpHeaders.Authorization, "Bearer $token")
            }
            check(resp.status.isSuccess()) { "Cloudflare /api/friends returned ${resp.status}" }
            val root = FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), resp.bodyAsText())
            val checkNow = System.currentTimeMillis()
            val profilesObj = root["profiles"] as? JsonObject
            if (profilesObj != null) {
                val names = LinkedHashMap<String, String>()
                for ((uid, el) in profilesObj.entries) {
                    val u = el as? JsonObject ?: continue
                    val rec = parseUserRecord(u, checkNow, uid) ?: continue
                    usersCache[rec.uid] = rec
                    if (rec.displayName.isNotBlank()) names[rec.uid] = rec.displayName
                }
                if (names.isNotEmpty()) PlayerNamesRepository.seed(names)
            }
            val relArr = root["relations"] as? JsonArray
            val list = mutableListOf<ParsedRelation>()
            if (relArr != null) {
                for (el in relArr) {
                    val r = el as? JsonObject ?: continue
                    val pairId = r["id"]?.jsonPrimitive?.contentOrNull ?: continue
                    val fromUid = r["fromUid"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val toUid = r["toUid"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (fromUid != myUid && toUid != myUid) continue
                    val intId = stableIntId(pairId)
                    requestPairsByIntId[intId] = pairId
                    list += ParsedRelation(
                        pairId = pairId,
                        intId = intId,
                        fromUid = fromUid,
                        fromName = r["fromName"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        fromEmail = r["fromEmail"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        fromCode = r["fromCode"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        toUid = toUid,
                        toName = r["toName"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        toEmail = r["toEmail"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        toCode = r["toCode"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        status = r["status"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                        updatedAt = r["updatedAt"]?.jsonPrimitive?.longOrNull ?: 0L,
                    )
                }
            }
            cachedRelationsUid = myUid
            cachedRelations = list
            lastRelationsRefreshAt = System.currentTimeMillis()
            list
        }
    }

    private fun stableMessageId(key: String, sentAtMs: Long): Long =
        (sentAtMs shl 16) or ((key.hashCode().toLong()) and 0xFFFFL)
}
