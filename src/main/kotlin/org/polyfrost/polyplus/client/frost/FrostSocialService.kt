package org.polyfrost.polyplus.client.frost

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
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
    private const val POLL_INTERVAL_MS = 4_000L
    private const val PRUNE_SWEEP_INTERVAL_MS = 10L * 60L * 1000L
    internal const val ONLINE_STALE_MS = 10L * 60L * 1000L
    private const val MESSAGE_LIMIT = 100

    private val usersCache = ConcurrentHashMap<String, FrostUserRecord>()
    private val requestPairsByIntId = ConcurrentHashMap<Int, String>()
    private val chatKeyByGroupId = ConcurrentHashMap<Int, String>()
    private val groupIdByChatKey = ConcurrentHashMap<String, Int>()
    private val chatKindByKey = ConcurrentHashMap<String, String>()
    private val chatMembersByKey = ConcurrentHashMap<String, List<String>>()
    private val messageIdToKey = ConcurrentHashMap<String, String>()
    private val lastChatPruneAt = ConcurrentHashMap<String, Long>()
    private val lastRtdbScrubCycle = ConcurrentHashMap<String, Long>()
    private val blockedUids = ConcurrentHashMap.newKeySet<String>()
    private val hostedRooms = ConcurrentHashMap<String, HostedRoomMeta>()
    private val roomIdByInviteIntId = ConcurrentHashMap<Int, String>()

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
        startPoller()
        PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
            syncEverything()
        }
    }

    fun onSignedOut() {
        poller?.cancel()
        poller = null
        lastObservedIstCycleStart = 0L
        usersCache.clear()
        requestPairsByIntId.clear()
        chatKeyByGroupId.clear()
        groupIdByChatKey.clear()
        chatKindByKey.clear()
        chatMembersByKey.clear()
        messageIdToKey.clear()
        lastChatPruneAt.clear()
        lastRtdbScrubCycle.clear()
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
                if (!FrostAuthService.isSignedIn) continue
                val now = System.currentTimeMillis()
                val currentCycle = FrostChatRetention.latestIstMidnightEpochMs(now)
                if (lastObservedIstCycleStart in 1L until currentCycle) {
                    lastObservedIstCycleStart = currentCycle
                    GroupsRepository.onDailyIstReset(now)
                    FrostAuthService.validToken()?.let { token ->
                        pruneAllKnownChats(token, now)
                    }
                } else if (lastObservedIstCycleStart == 0L) {
                    lastObservedIstCycleStart = currentCycle
                }
                syncEverything()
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

    internal fun isUserOnline(onlineFlag: Boolean, lastSeen: Long, nowMs: Long = System.currentTimeMillis()): Boolean =
        onlineFlag && lastSeen > 0L && nowMs - lastSeen < ONLINE_STALE_MS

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
        val existingDoc = FrostFirestoreRest.getDoc("friendRequests/$pairId", token)
        val status = FrostFirestoreRest.str(existingDoc?.fields, "status")
        val existingToUid = FrostFirestoreRest.str(existingDoc?.fields, "toUid")
        if (status == "pending" && existingToUid == session.uid) {
            val fields = buildJsonObject {
                put("status", FrostFirestoreRest.fsString("accepted"))
                put("updatedAt", FrostFirestoreRest.fsLong(now))
            }
            FrostFirestoreRest.patchDoc("friendRequests/$pairId", fields, listOf("status", "updatedAt"), token)
            return@withContext Result.success(null)
        }
        if (status == "accepted") return@withContext Result.success(null)

        val participants = listOf(session.uid, target.uid).sorted().map(FrostFirestoreRest::fsString)
        val fields = buildJsonObject {
            put("participants", FrostFirestoreRest.fsArray(participants))
            put("fromUid", FrostFirestoreRest.fsString(session.uid))
            put("fromName", FrostFirestoreRest.fsString(session.displayName))
            put("fromEmail", FrostFirestoreRest.fsString(session.email))
            put("fromCode", FrostFirestoreRest.fsString(FrostAuthService.deriveFriendCode(session.uid)))
            put("toUid", FrostFirestoreRest.fsString(target.uid))
            put("toName", FrostFirestoreRest.fsString(target.displayName))
            put("toEmail", FrostFirestoreRest.fsString(target.email))
            put("toCode", FrostFirestoreRest.fsString(target.friendCode))
            put("status", FrostFirestoreRest.fsString("pending"))
            put("createdAt", FrostFirestoreRest.fsLong(now))
            put("updatedAt", FrostFirestoreRest.fsLong(now))
        }
        val ok = FrostFirestoreRest.patchDoc("friendRequests/$pairId", fields, null, token)
        check(ok) { "Friend request failed" }
        val intId = stableIntId(pairId)
        requestPairsByIntId[intId] = pairId
        Result.success(FriendRequest(intId, target.uid, Instant.ofEpochMilli(now).toString()))
    }

    suspend fun acceptRequest(intId: Int): Result<Unit> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val pairId = requestPairsByIntId[intId] ?: return@withContext Result.failure(IllegalArgumentException("Request not found"))
        val fields = buildJsonObject {
            put("status", FrostFirestoreRest.fsString("accepted"))
            put("updatedAt", FrostFirestoreRest.fsLong(System.currentTimeMillis()))
        }
        val ok = FrostFirestoreRest.patchDoc("friendRequests/$pairId", fields, listOf("status", "updatedAt"), token)
        check(ok) { "Accept failed" }
        Result.success(Unit)
    }

    suspend fun declineOrRemoveByIntId(intId: Int): Result<Unit> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val pairId = requestPairsByIntId[intId] ?: return@withContext Result.failure(IllegalArgumentException("Request not found"))
        FrostFirestoreRest.deleteDoc("friendRequests/$pairId", token)
        Result.success(Unit)
    }

    suspend fun removeFriend(friendUid: String): Result<Unit> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val pairId = pairIdOf(session.uid, friendUid)
        FrostFirestoreRest.deleteDoc("friendRequests/$pairId", token)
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
        val chatDocs = FrostFirestoreRest.runQuery(
            collectionId = "frostChats",
            token = token,
            fieldPath = "members",
            op = "ARRAY_CONTAINS",
            filterValue = FrostFirestoreRest.fsString(session.uid),
        ).getOrNull() ?: return@withContext Result.success(CursorPage(emptyList(), null))

        val now = System.currentTimeMillis()
        val summaries = mutableListOf<GroupSummary>()
        for (doc in chatDocs) {
            val chatKey = doc.id
            val fields = doc.fields
            val gid = stableIntId(chatKey)
            val kindStr = FrostFirestoreRest.str(fields, "kind") ?: "dm"
            val kind = if (kindStr == "group") GroupKind.Group else GroupKind.Dm
            val name = FrostFirestoreRest.str(fields, "name")?.takeIf { it.isNotBlank() }
            val members = FrostFirestoreRest.stringMembers(fields, "members")
            chatKeyByGroupId[gid] = chatKey
            groupIdByChatKey[chatKey] = gid
            chatKindByKey[chatKey] = kindStr
            chatMembersByKey[chatKey] = members

            val lastObj = FrostFirestoreRest.mapFields(fields, "lastMessage")
            val lastAt = FrostFirestoreRest.long(lastObj, "sentAt") ?: 0L
            val lastExpired = lastObj != null && isMessageExpired(lastAt, now)
            val lastMsg = if (lastExpired) {
                null
            } else {
                lastObj?.let {
                    val content = FrostFirestoreRest.str(it, "content") ?: return@let null
                    val sender = FrostFirestoreRest.str(it, "sender") ?: return@let null
                    GroupLastMessage(content, sender, Instant.ofEpochMilli(lastAt.coerceAtLeast(1L)).toString())
                }
            }
            val readAtMap = FrostFirestoreRest.mapFields(fields, "readAt")
            val lastReadAt = FrostFirestoreRest.long(readAtMap, session.uid) ?: 0L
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
        val members = listOf(session.uid, friendUid).sorted()
        chatKeyByGroupId[gid] = chatKey
        groupIdByChatKey[chatKey] = gid
        chatKindByKey[chatKey] = "dm"
        chatMembersByKey[chatKey] = members

        val existing = FrostFirestoreRest.getDoc("frostChats/$chatKey", token)
        if (existing == null) {
            val fields = buildJsonObject {
                put("kind", FrostFirestoreRest.fsString("dm"))
                put("members", FrostFirestoreRest.fsArray(members.map(FrostFirestoreRest::fsString)))
                put("createdAt", FrostFirestoreRest.fsLong(System.currentTimeMillis()))
            }
            FrostFirestoreRest.patchDoc("frostChats/$chatKey", fields, null, token)
        }
        Result.success(GroupSummary(id = gid, kind = GroupKind.Dm, name = null, members = members))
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
        val fields = buildJsonObject {
            put("kind", FrostFirestoreRest.fsString("group"))
            put("name", FrostFirestoreRest.fsString(name))
            put("members", FrostFirestoreRest.fsArray(allMembers.map(FrostFirestoreRest::fsString)))
            put("createdAt", FrostFirestoreRest.fsLong(System.currentTimeMillis()))
        }
        FrostFirestoreRest.patchDoc("frostChats/$chatKey", fields, null, token)
        Result.success(GroupSummary(id = gid, kind = GroupKind.Group, name = name, members = allMembers))
    }

    suspend fun addMember(groupId: Int, memberUid: String): Result<Unit> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val chatKey = chatKeyByGroupId[groupId] ?: return@withContext Result.failure(IllegalArgumentException("Unknown chat"))
        val existingDoc = FrostFirestoreRest.getDoc("frostChats/$chatKey", token)
        val current = FrostFirestoreRest.stringMembers(existingDoc?.fields, "members")
        val next = (current + memberUid).distinct().sorted()
        chatMembersByKey[chatKey] = next
        val fields = buildJsonObject {
            put("members", FrostFirestoreRest.fsArray(next.map(FrostFirestoreRest::fsString)))
        }
        FrostFirestoreRest.patchDoc("frostChats/$chatKey", fields, listOf("members"), token)
        Result.success(Unit)
    }

    suspend fun removeMember(groupId: Int, memberUid: String): Result<Unit> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val chatKey = chatKeyByGroupId[groupId] ?: return@withContext Result.failure(IllegalArgumentException("Unknown chat"))
        val existingDoc = FrostFirestoreRest.getDoc("frostChats/$chatKey", token)
        val next = FrostFirestoreRest.stringMembers(existingDoc?.fields, "members").filterNot { it == memberUid }
        chatMembersByKey[chatKey] = next
        val fields = buildJsonObject {
            put("members", FrostFirestoreRest.fsArray(next.map(FrostFirestoreRest::fsString)))
        }
        FrostFirestoreRest.patchDoc("frostChats/$chatKey", fields, listOf("members"), token)
        Result.success(Unit)
    }

    suspend fun loadMessages(groupId: Int): Result<List<GroupMessage>> = withContext(Dispatchers.IO) {
        val token = FrostAuthService.validToken() ?: return@withContext Result.success(emptyList())
        val chatKey = chatKeyByGroupId[groupId] ?: return@withContext Result.success(emptyList())
        val docs = FrostFirestoreRest.runQuery(
            collectionId = "messages",
            token = token,
            parentDocPath = "frostChats/$chatKey",
            orderByField = "sentAt",
            descending = true,
            limit = MESSAGE_LIMIT,
        ).getOrNull() ?: return@withContext Result.success(emptyList())

        val now = System.currentTimeMillis()
        lastChatPruneAt[chatKey] = now
        val cutoffMs = FrostChatRetention.latestIstMidnightEpochMs(now)
        val expiredIds = expiredFirestoreDocIds(docs, now)
        if (expiredIds.isNotEmpty()) {
            val allExpired = expiredIds.size >= docs.size
            PolyPlusClient.SCOPE.launch(Dispatchers.IO) {
                deleteExpiredMessages(
                    chatKey = chatKey,
                    expiredIds = expiredIds,
                    cutoffMs = cutoffMs,
                    token = token,
                    clearLastMessage = allExpired,
                )
            }
        }
        Result.success(parseFirestoreMessages(groupId, docs, nowMs = now))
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
        val cutoffMs = FrostChatRetention.latestIstMidnightEpochMs(nowMs)
        val expiredDocs = FrostFirestoreRest.runQuery(
            collectionId = "messages",
            token = token,
            parentDocPath = "frostChats/$chatKey",
            fieldPath = "sentAt",
            op = "LESS_THAN",
            filterValue = FrostFirestoreRest.fsLong(cutoffMs),
            limit = 200,
        ).getOrDefault(emptyList())
        val expiredIds = expiredDocs.map { it.id }
        val clearLast = clearLastMessageIfExpired || run {
            val chatDoc = FrostFirestoreRest.getDoc("frostChats/$chatKey", token)
            val lastObj = FrostFirestoreRest.mapFields(chatDoc?.fields, "lastMessage")
            val lastAt = FrostFirestoreRest.long(lastObj, "sentAt") ?: 0L
            lastObj != null && isMessageExpired(lastAt, nowMs)
        }
        deleteExpiredMessages(
            chatKey = chatKey,
            expiredIds = expiredIds,
            cutoffMs = cutoffMs,
            token = token,
            clearLastMessage = clearLast,
        )
    }

    private suspend fun deleteExpiredMessages(
        chatKey: String,
        expiredIds: List<String>,
        cutoffMs: Long,
        token: String,
        clearLastMessage: Boolean,
    ) {
        for (docId in expiredIds.distinct()) {
            FrostFirestoreRest.deleteDoc("frostChats/$chatKey/messages/$docId", token)
        }
        if (clearLastMessage) {
            FrostFirestoreRest.patchDoc(
                "frostChats/$chatKey",
                JsonObject(emptyMap()),
                listOf("lastMessage"),
                token,
            )
        }
        if (lastRtdbScrubCycle.put(chatKey, cutoffMs) != cutoffMs) {
            scrubExpiredLegacyRtdbMessages(chatKey, cutoffMs, token)
        }
    }

    private suspend fun scrubExpiredLegacyRtdbMessages(chatKey: String, cutoffMs: Long, token: String) {
        val resp = runSuspendCatching {
            PolyPlusClient.HTTP.get("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/messages.json") {
                parameter("auth", token)
            }
        }.getOrNull() ?: return
        val txt = resp.takeIf { it.status.isSuccess() }?.bodyAsText()?.trim().orEmpty()
        if (txt.isEmpty() || txt == "null") return
        val obj = runCatching { FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), txt) }.getOrNull() ?: return
        val expiredKeys = obj.entries.mapNotNull { (key, el) ->
            val m = el as? JsonObject ?: return@mapNotNull null
            val sentAt = m["sentAt"]?.jsonPrimitive?.longOrNull ?: 0L
            if (sentAt <= 0L || sentAt < cutoffMs) key else null
        }
        if (expiredKeys.isEmpty()) return
        val total = obj.entries.count { it.value is JsonObject }
        if (total > 0 && expiredKeys.size >= total) {
            runSuspendCatching {
                PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/messages.json") {
                    parameter("auth", token)
                }
            }
            runSuspendCatching {
                PolyPlusClient.HTTP.delete("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/meta/lastMessage.json") {
                    parameter("auth", token)
                }
            }
        } else {
            val patchPayload = buildJsonObject {
                expiredKeys.forEach { put(it, JsonNull) }
            }.toString()
            runSuspendCatching {
                PolyPlusClient.HTTP.request("${FrostFirebaseConfig.RTDB_BASE}/frostChats/$chatKey/messages.json") {
                    method = HttpMethod.Patch
                    parameter("auth", token)
                    contentType(ContentType.Application.Json)
                    setBody(patchPayload)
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
        val msgFields = buildJsonObject {
            put("sender", FrostFirestoreRest.fsString(session.uid))
            put("content", FrostFirestoreRest.fsString(content))
            put("sentAt", FrostFirestoreRest.fsLong(now))
            if (sessionInvite != null) {
                put("sessionInvite", FrostFirestoreRest.fsMap(buildMap {
                    put("id", FrostFirestoreRest.fsLong(sessionInvite.id.toLong()))
                    put("sessionId", FrostFirestoreRest.fsString(sessionInvite.sessionId))
                    put("status", FrostFirestoreRest.fsString(sessionInvite.status))
                    sessionInvite.serverAddress?.let { put("serverAddress", FrostFirestoreRest.fsString(it)) }
                    sessionInvite.serverName?.let { put("serverName", FrostFirestoreRest.fsString(it)) }
                }))
            }
        }
        val created = FrostFirestoreRest.createDoc("frostChats/$chatKey/messages", msgFields, token)
            ?: return@withContext Result.failure(IllegalStateException("Failed to send message"))
        val msgKey = created.id.ifEmpty { "${now}_${abs(content.hashCode())}" }
        val numId = stableMessageId(msgKey, now)
        messageIdToKey["$groupId:$numId"] = msgKey

        val knownMembers = chatMembersByKey[chatKey]?.takeIf { it.isNotEmpty() }
            ?: if (chatKey.startsWith("dm__")) chatKey.removePrefix("dm__").split("__").filter { it.isNotBlank() }.sorted() else listOf(session.uid)
        val kindStr = chatKindByKey[chatKey] ?: if (chatKey.startsWith("grp_")) "group" else "dm"
        val summaryFields = buildJsonObject {
            put("kind", FrostFirestoreRest.fsString(kindStr))
            put("members", FrostFirestoreRest.fsArray(knownMembers.map(FrostFirestoreRest::fsString)))
            put("lastMessage", FrostFirestoreRest.fsMap(mapOf(
                "sender" to FrostFirestoreRest.fsString(session.uid),
                "content" to FrostFirestoreRest.fsString(content),
                "sentAt" to FrostFirestoreRest.fsLong(now),
            )))
            put("readAt", FrostFirestoreRest.fsMap(mapOf(
                session.uid to FrostFirestoreRest.fsLong(now),
            )))
        }
        FrostFirestoreRest.patchDoc(
            "frostChats/$chatKey",
            summaryFields,
            listOf("kind", "members", "lastMessage", "readAt.${session.uid}"),
            token,
        )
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
        val patchFields = buildJsonObject {
            put("content", FrostFirestoreRest.fsString(content))
            put("editedAt", FrostFirestoreRest.fsLong(now))
        }
        FrostFirestoreRest.patchDoc(
            "frostChats/$chatKey/messages/$msgKey",
            patchFields,
            listOf("content", "editedAt"),
            token,
        )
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
        FrostFirestoreRest.deleteDoc("frostChats/$chatKey/messages/$msgKey", token)
        Result.success(Unit)
    }

    suspend fun markRead(groupId: Int): Result<Unit> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.success(Unit)
        val token = FrostAuthService.validToken() ?: return@withContext Result.success(Unit)
        val chatKey = chatKeyByGroupId[groupId] ?: return@withContext Result.success(Unit)
        val fields = buildJsonObject {
            put("readAt", FrostFirestoreRest.fsMap(mapOf(
                session.uid to FrostFirestoreRest.fsLong(System.currentTimeMillis()),
            )))
        }
        FrostFirestoreRest.patchDoc("frostChats/$chatKey", fields, listOf("readAt.${session.uid}"), token)
        Result.success(Unit)
    }

    suspend fun linkEosPuid(puid: String): Result<Unit> = withContext(Dispatchers.IO) {
        val session = FrostAuthService.session ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        val token = FrostAuthService.validToken() ?: return@withContext Result.failure(IllegalStateException("Not signed in."))
        runSuspendCatching {
            val fields = buildJsonObject {
                put("eosProductUserId", FrostFirestoreRest.fsString(puid))
                put("updatedAt", FrostFirestoreRest.fsLong(System.currentTimeMillis()))
            }
            val ok = FrostFirestoreRest.patchDoc(
                "frostUsers/${session.uid}",
                fields,
                listOf("eosProductUserId", "updatedAt"),
                token,
            )
            check(ok) { "Failed to link EOS PUID" }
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
        val docs = FrostFirestoreRest.runQuery(
            collectionId = "messages",
            token = token,
            parentDocPath = "frostChats/$dmKey",
            orderByField = "sentAt",
            descending = true,
            limit = 50,
        ).getOrNull() ?: return
        for (doc in docs) {
            val inv = FrostFirestoreRest.mapFields(doc.fields, "sessionInvite") ?: continue
            val sid = FrostFirestoreRest.str(inv, "sessionId") ?: continue
            val invId = FrostFirestoreRest.long(inv, "id")?.toInt() ?: stableIntId(sid)
            if (sid == invite.sessionId || invId == invite.id) {
                val updatedMap = inv.toMutableMap().apply {
                    put("status", FrostFirestoreRest.fsString(newStatus))
                }
                val patchFields = buildJsonObject {
                    put("sessionInvite", FrostFirestoreRest.fsMap(updatedMap))
                }
                FrostFirestoreRest.patchDoc(
                    "frostChats/$dmKey/messages/${doc.id}",
                    patchFields,
                    listOf("sessionInvite"),
                    token,
                )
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

    private suspend fun refreshUsersDirectory(token: String) {
        val docs = FrostFirestoreRest.listDocs("frostUsers", pageSize = 200, token = token).getOrNull() ?: return
        val now = System.currentTimeMillis()
        val names = LinkedHashMap<String, String>()
        for (doc in docs) {
            val fields = doc.fields
            val uid = FrostFirestoreRest.str(fields, "uid")?.takeIf { it.isNotBlank() } ?: doc.id
            val displayName = FrostFirestoreRest.str(fields, "displayName").orEmpty()
            val lastSeen = FrostFirestoreRest.long(fields, "lastSeen") ?: 0L
            val onlineRaw = FrostFirestoreRest.bool(fields, "online") ?: false
            val record = FrostUserRecord(
                uid = uid,
                displayName = displayName,
                email = FrostFirestoreRest.str(fields, "email").orEmpty(),
                friendCode = FrostFirestoreRest.str(fields, "friendCode") ?: FrostAuthService.deriveFriendCode(uid),
                mcUsername = FrostFirestoreRest.str(fields, "mcUsername"),
                mcUuid = FrostFirestoreRest.str(fields, "mcUuid"),
                eosProductUserId = FrostFirestoreRest.str(fields, "eosProductUserId")?.takeIf { it.isNotBlank() },
                online = isUserOnline(onlineRaw, lastSeen, now),
                lastSeen = lastSeen,
            )
            usersCache[uid] = record
            if (displayName.isNotBlank()) names[uid] = displayName
        }
        if (names.isNotEmpty()) PlayerNamesRepository.seed(names)
    }

    private suspend fun fetchRelations(myUid: String, token: String): Result<List<ParsedRelation>> = runSuspendCatching {
        val docs = FrostFirestoreRest.runQuery(
            collectionId = "friendRequests",
            token = token,
            fieldPath = "participants",
            op = "ARRAY_CONTAINS",
            filterValue = FrostFirestoreRest.fsString(myUid),
        ).getOrThrow()
        val out = mutableListOf<ParsedRelation>()
        for (doc in docs) {
            val fields = doc.fields
            val pairId = doc.id
            val fromUid = FrostFirestoreRest.str(fields, "fromUid").orEmpty()
            val toUid = FrostFirestoreRest.str(fields, "toUid").orEmpty()
            if (fromUid != myUid && toUid != myUid) continue
            val intId = stableIntId(pairId)
            requestPairsByIntId[intId] = pairId
            out += ParsedRelation(
                pairId = pairId,
                intId = intId,
                fromUid = fromUid,
                fromName = FrostFirestoreRest.str(fields, "fromName").orEmpty(),
                fromEmail = FrostFirestoreRest.str(fields, "fromEmail").orEmpty(),
                fromCode = FrostFirestoreRest.str(fields, "fromCode").orEmpty(),
                toUid = toUid,
                toName = FrostFirestoreRest.str(fields, "toName").orEmpty(),
                toEmail = FrostFirestoreRest.str(fields, "toEmail").orEmpty(),
                toCode = FrostFirestoreRest.str(fields, "toCode").orEmpty(),
                status = FrostFirestoreRest.str(fields, "status").orEmpty(),
                updatedAt = FrostFirestoreRest.long(fields, "updatedAt") ?: 0L,
            )
        }
        out
    }

    private fun stableMessageId(key: String, sentAtMs: Long): Long =
        (sentAtMs shl 16) or ((key.hashCode().toLong()) and 0xFFFFL)
}
