package org.polyfrost.polyplus.client.frost

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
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
    private const val POLL_INTERVAL_MS = 4_000L
    internal const val MESSAGE_TTL_MS = 24L * 60L * 60L * 1000L
    private const val PRUNE_SWEEP_INTERVAL_MS = 10L * 60L * 1000L

    private val usersCache = ConcurrentHashMap<String, FrostUserRecord>()
    private val requestPairsByIntId = ConcurrentHashMap<Int, String>()
    private val chatKeyByGroupId = ConcurrentHashMap<Int, String>()
    private val groupIdByChatKey = ConcurrentHashMap<String, Int>()
    private val messageIdToKey = ConcurrentHashMap<String, String>()
    private val lastChatPruneAt = ConcurrentHashMap<String, Long>()
    private val blockedUids = ConcurrentHashMap.newKeySet<String>()
    private val hostedRooms = ConcurrentHashMap<String, HostedRoomMeta>()
    private val roomIdByInviteIntId = ConcurrentHashMap<Int, String>()

    @Volatile
    private var poller: Job? = null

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
        startPoller()
        PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
            syncEverything()
        }
    }

    fun onSignedOut() {
        poller?.cancel()
        poller = null
        usersCache.clear()
        requestPairsByIntId.clear()
        chatKeyByGroupId.clear()
        groupIdByChatKey.clear()
        messageIdToKey.clear()
        lastChatPruneAt.clear()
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
            while (isActive) {
                delay(POLL_INTERVAL_MS)
                if (FrostAuthService.isSignedIn) {
                    syncEverything()
                }
            }
        }
    }

    suspend fun syncEverything() {
        FriendsRepository.refreshAll()
        GroupsRepository.syncGroups()
        SessionsRepository.refreshIncoming()
    }

    private fun stableIntId(key: String): Int =
        (key.hashCode() and 0x7FFFFFFF).coerceAtLeast(1)

    private fun pairIdOf(a: String, b: String): String =
        listOf(a, b).sorted().joinToString("__")

    fun dmChatKey(a: String, b: String): String = "dm__${pairIdOf(a, b)}"

    suspend fun findUser(query: String): Result<FrostUserRecord?> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in to Frost."))
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return@withContext Result.success(null)
        refreshUsersDirectory(token)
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
        val missing = ids.any { !usersCache.containsKey(it) }
        if (missing) refreshUsersDirectory(token)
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
        refreshUsersDirectory(token)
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
        val existingResp = PolyPlusClient.HTTP.get("${FrostFirebaseConfig.RTDB_BASE}/friendRequests/$pairId.json") {
            parameter("auth", token)
        }
        val existingObj = runCatching {
            val txt = existingResp.bodyAsText().trim()
            if (txt == "null" || txt.isEmpty()) null else FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), txt)
        }.getOrNull()
        val status = existingObj?.get("status")?.jsonPrimitive?.content
        if (status == "pending" && existingObj["toUid"]?.jsonPrimitive?.content == session.uid) {
            val patch = buildJsonObject {
                put("status", "accepted")
                put("updatedAt", now)
            }.toString()
            PolyPlusClient.HTTP.request("${FrostFirebaseConfig.RTDB_BASE}/friendRequests/$pairId.json") {
                method = HttpMethod.Patch
                parameter("auth", token)
                contentType(ContentType.Application.Json)
                setBody(patch)
            }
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
        check(resp.status.isSuccess()) { "Accept failed" }
        Result.success(Unit)
    }

    suspend fun declineOrRemoveByIntId(intId: Int): Result<Unit> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val pairId = requestPairsByIntId[intId] ?: return@withContext Result.failure(IllegalArgumentException("Request not found"))
        PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.RTDB_BASE}/friendRequests/$pairId.json") {
            parameter("auth", token)
        }
        Result.success(Unit)
    }

    suspend fun removeFriend(friendUid: String): Result<Unit> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val pairId = pairIdOf(session.uid, friendUid)
        PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.RTDB_BASE}/friendRequests/$pairId.json") {
            parameter("auth", token)
        }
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
        }.getOrNull() ?: return@withContext Result.success(CursorPage(emptyList(), null))
        if (!indexResp.status.isSuccess()) return@withContext Result.success(CursorPage(emptyList(), null))
        val indexText = indexResp.bodyAsText().trim()
        if (indexText == "null" || indexText.isEmpty()) return@withContext Result.success(CursorPage(emptyList(), null))
        val chatKeys = runCatching {
            FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), indexText).keys.toList()
        }.getOrDefault(emptyList())

        val summaries = mutableListOf<GroupSummary>()
        for (chatKey in chatKeys) {
            val chatResp = runSuspendCatching {
                PolyPlusClient.HTTP.get("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/meta.json") {
                    parameter("auth", token)
                }
            }.getOrNull() ?: continue
            if (!chatResp.status.isSuccess()) continue
            val chatTxt = chatResp.bodyAsText().trim()
            if (chatTxt == "null" || chatTxt.isEmpty()) continue
            val obj = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), chatTxt) }.getOrNull() ?: continue
            val gid = stableIntId(chatKey)
            chatKeyByGroupId[gid] = chatKey
            groupIdByChatKey[chatKey] = gid
            val kindStr = obj["kind"]?.jsonPrimitive?.content ?: "dm"
            val kind = if (kindStr == "group") GroupKind.Group else GroupKind.Dm
            val name = obj["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            val members = obj["members"]?.let { el ->
                if (el is JsonObject) el.keys.toList() else if (el is JsonArray) el.mapNotNull { it.jsonPrimitive.content } else emptyList()
            } ?: emptyList()
            val now = System.currentTimeMillis()
            val lastObj = obj["lastMessage"] as? JsonObject
            val lastAt = lastObj?.get("sentAt")?.jsonPrimitive?.longOrNull ?: 0L
            val lastExpired = lastObj != null && isMessageExpired(lastAt, now)
            val lastMsg = if (lastExpired) {
                null
            } else {
                lastObj?.let {
                    val content = it["content"]?.jsonPrimitive?.content ?: return@let null
                    val sender = it["sender"]?.jsonPrimitive?.content ?: return@let null
                    val sentAt = it["sentAt"]?.jsonPrimitive?.longOrNull ?: 0L
                    GroupLastMessage(content, sender, Instant.ofEpochMilli(sentAt.coerceAtLeast(1L)).toString())
                }
            }
            val lastReadAt = (obj["readAt"] as? JsonObject)?.get(session.uid)?.jsonPrimitive?.longOrNull ?: 0L
            val unread = lastMsg != null && lastMsg.sender != session.uid && lastAt > lastReadAt
            if (lastExpired || now - (lastChatPruneAt[chatKey] ?: 0L) >= PRUNE_SWEEP_INTERVAL_MS) {
                lastChatPruneAt[chatKey] = now
                PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
                    pruneExpiredMessagesForChat(chatKey, token, now, clearLastMessageIfExpired = lastExpired)
                }
            }
            summaries += GroupSummary(
                id = gid,
                kind = kind,
                name = name,
                members = members,
                lastMessage = lastMsg,
                unread = unread,
            )
        }
        Result.success(CursorPage(summaries, null))
    }

    suspend fun openDirectMessage(friendUid: String): Result<GroupSummary> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val chatKey = dmChatKey(session.uid, friendUid)
        val gid = stableIntId(chatKey)
        chatKeyByGroupId[gid] = chatKey
        groupIdByChatKey[chatKey] = gid
        val existingResp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/meta.json") {
                parameter("auth", token)
            }
        }.getOrNull()
        val exists = existingResp != null && existingResp.status.isSuccess() && existingResp.bodyAsText().trim() !in listOf("null", "")
        if (!exists) {
            val membersObj = buildJsonObject {
                put(session.uid, true)
                put(friendUid, true)
            }
            val meta = buildJsonObject {
                put("kind", "dm")
                put("members", membersObj)
                put("createdAt", System.currentTimeMillis())
            }.toString()
            PolyPlusClient.HTTP.put("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/meta.json") {
                parameter("auth", token)
                contentType(ContentType.Application.Json)
                setBody(meta)
            }
        }
        linkUserChat(session.uid, chatKey, token)
        linkUserChat(friendUid, chatKey, token)
        Result.success(GroupSummary(id = gid, kind = GroupKind.Dm, name = null, members = listOf(session.uid, friendUid)))
    }

    suspend fun createGroup(name: String, members: List<String>): Result<GroupSummary> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val allMembers = (listOf(session.uid) + members).distinct()
        val chatKey = "grp_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val gid = stableIntId(chatKey)
        chatKeyByGroupId[gid] = chatKey
        groupIdByChatKey[chatKey] = gid
        val membersObj = buildJsonObject { allMembers.forEach { put(it, true) } }
        val meta = buildJsonObject {
            put("kind", "group")
            put("name", name)
            put("members", membersObj)
            put("createdAt", System.currentTimeMillis())
        }.toString()
        PolyPlusClient.HTTP.put("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/meta.json") {
            parameter("auth", token)
            contentType(ContentType.Application.Json)
            setBody(meta)
        }
        allMembers.forEach { linkUserChat(it, chatKey, token) }
        Result.success(GroupSummary(id = gid, kind = GroupKind.Group, name = name, members = allMembers))
    }

    suspend fun addMember(groupId: Int, memberUid: String): Result<Unit> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val chatKey = chatKeyByGroupId[groupId] ?: return@withContext Result.failure(IllegalArgumentException("Unknown chat"))
        PolyPlusClient.HTTP.put("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/meta/members/$memberUid.json") {
            parameter("auth", token)
            contentType(ContentType.Application.Json)
            setBody("true")
        }
        linkUserChat(memberUid, chatKey, token)
        Result.success(Unit)
    }

    suspend fun removeMember(groupId: Int, memberUid: String): Result<Unit> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val chatKey = chatKeyByGroupId[groupId] ?: return@withContext Result.failure(IllegalArgumentException("Unknown chat"))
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
        }.getOrNull() ?: return@withContext Result.success(emptyList())
        if (!resp.status.isSuccess()) return@withContext Result.success(emptyList())
        val txt = resp.bodyAsText().trim()
        if (txt == "null" || txt.isEmpty()) return@withContext Result.success(emptyList())
        val obj = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), txt) }.getOrNull()
            ?: return@withContext Result.success(emptyList())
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
        ttlMs: Long = MESSAGE_TTL_MS,
    ): Boolean = sentAtMs <= 0L || nowMs - sentAtMs >= ttlMs

    internal fun expiredMessageKeys(
        obj: JsonObject,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = MESSAGE_TTL_MS,
    ): List<String> = obj.entries.mapNotNull { (key, el) ->
        val m = el as? JsonObject ?: return@mapNotNull null
        val sentAtMs = m["sentAt"]?.jsonPrimitive?.longOrNull ?: 0L
        if (isMessageExpired(sentAtMs, nowMs, ttlMs)) key else null
    }

    internal fun parseMessagesObject(
        groupId: Int,
        obj: JsonObject,
        nowMs: Long? = null,
        ttlMs: Long = MESSAGE_TTL_MS,
    ): List<GroupMessage> {
        val parsed = obj.entries.mapNotNull { (key, el) ->
            val m = el as? JsonObject ?: return@mapNotNull null
            val sentAtMs = m["sentAt"]?.jsonPrimitive?.longOrNull ?: 0L
            if (nowMs != null && isMessageExpired(sentAtMs, nowMs, ttlMs)) return@mapNotNull null
            parseGroupMessage(groupId, key, m)
        }
        return parsed.sortedWith(compareBy<Triple<Long, String, GroupMessage>>({ it.first }, { it.second }))
            .map { it.third }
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

    private fun parseGroupMessage(groupId: Int, key: String, m: JsonObject): Triple<Long, String, GroupMessage>? {
        val sender = m["sender"]?.jsonPrimitive?.content ?: return null
        val content = m["content"]?.jsonPrimitive?.content ?: return null
        val sentAtMs = m["sentAt"]?.jsonPrimitive?.longOrNull ?: 0L
        val editedAtMs = m["editedAt"]?.jsonPrimitive?.longOrNull
        val numId = stableMessageId(key, sentAtMs)
        messageIdToKey["$groupId:$numId"] = key
        val invite = (m["sessionInvite"] as? JsonObject)?.let(::parseMessageInvite)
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

    private fun parseMessageInvite(obj: JsonObject): GroupMessageSessionInvite? {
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
        check(postResp.status.isSuccess()) { "Failed to send message" }
        val key = runCatching {
            FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), postResp.bodyAsText())["name"]?.jsonPrimitive?.content
        }.getOrNull() ?: "${now}_${abs(content.hashCode())}"
        val numId = stableMessageId(key, now)
        messageIdToKey["$groupId:$numId"] = key

        val lastPayload = buildJsonObject {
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
            setBody(lastPayload)
        }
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
        Result.success(GroupMessage(id = messageId, sender = session.uid, content = content, sentAt = Instant.ofEpochMilli(now).toString(), editedAt = Instant.ofEpochMilli(now).toString()))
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
        PolyPlusClient.HTTP.put("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/meta/readAt/${session.uid}.json") {
            parameter("auth", token)
            contentType(ContentType.Application.Json)
            setBody(System.currentTimeMillis().toString())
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
        val groupId = groupIdByChatKey[dmKey] ?: return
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
        val _ignored = groupId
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
        if (usersCache.isEmpty()) refreshUsersDirectory(token)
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
        runSuspendCatching {
            PolyPlusClient.HTTP.put("${FrostFirebaseConfig.RTDB_BASE}/frostUserChats/$uid/$chatKey.json") {
                parameter("auth", token)
                contentType(ContentType.Application.Json)
                setBody("true")
            }
        }
    }

    private suspend fun refreshUsersDirectory(token: String) {
        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.RTDB_BASE}/frostUsers.json") {
                parameter("auth", token)
            }
        }.getOrNull() ?: return
        if (!resp.status.isSuccess()) return
        val text = resp.bodyAsText().trim()
        if (text == "null" || text.isEmpty()) return
        val obj = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), text) }.getOrNull() ?: return
        val names = LinkedHashMap<String, String>()
        for ((uid, el) in obj.entries) {
            val u = el as? JsonObject ?: continue
            val displayName = u["displayName"]?.jsonPrimitive?.content.orEmpty()
            val record = FrostUserRecord(
                uid = uid,
                displayName = displayName,
                email = u["email"]?.jsonPrimitive?.content.orEmpty(),
                friendCode = u["friendCode"]?.jsonPrimitive?.content ?: FrostAuthService.deriveFriendCode(uid),
                mcUsername = u["mcUsername"]?.jsonPrimitive?.content,
                mcUuid = u["mcUuid"]?.jsonPrimitive?.content,
                eosProductUserId = u["eosProductUserId"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                online = u["online"]?.jsonPrimitive?.booleanOrNull ?: false,
                lastSeen = u["lastSeen"]?.jsonPrimitive?.longOrNull ?: 0L,
            )
            usersCache[uid] = record
            if (displayName.isNotBlank()) names[uid] = displayName
        }
        if (names.isNotEmpty()) PlayerNamesRepository.seed(names)
    }

    private suspend fun fetchRelations(myUid: String, token: String): Result<List<ParsedRelation>> = runSuspendCatching {
        val resp = PolyPlusClient.HTTP.get("${FrostFirebaseConfig.RTDB_BASE}/friendRequests.json") {
            parameter("auth", token)
        }
        check(resp.status.isSuccess()) { "RTDB friendRequests returned ${resp.status}" }
        val text = resp.bodyAsText().trim()
        if (text == "null" || text.isEmpty()) return@runSuspendCatching emptyList()
        val obj = FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), text)
        val out = mutableListOf<ParsedRelation>()
        for ((pairId, el) in obj.entries) {
            val r = el as? JsonObject ?: continue
            val fromUid = r["fromUid"]?.jsonPrimitive?.content.orEmpty()
            val toUid = r["toUid"]?.jsonPrimitive?.content.orEmpty()
            if (fromUid != myUid && toUid != myUid) continue
            val intId = stableIntId(pairId)
            requestPairsByIntId[intId] = pairId
            out += ParsedRelation(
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
        out
    }

    private fun stableMessageId(key: String, sentAtMs: Long): Long =
        (sentAtMs shl 16) or ((key.hashCode().toLong()) and 0xFFFFL)
}
