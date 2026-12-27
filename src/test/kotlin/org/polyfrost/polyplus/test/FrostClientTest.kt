package org.polyfrost.polyplus.test

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.polyfrost.polyplus.client.frost.FirestoreDocument
import org.polyfrost.polyplus.client.frost.FrostAuthService
import org.polyfrost.polyplus.client.frost.FrostChatRetention
import org.polyfrost.polyplus.client.frost.FrostFirebaseConfig
import org.polyfrost.polyplus.client.frost.FrostFirestoreRest
import org.polyfrost.polyplus.client.frost.FrostSocialService
import org.polyfrost.polyplus.client.gui.news.NewsFeed
import org.polyfrost.polyplus.client.network.http.responses.GroupKind

class FrostClientTest {
    @Test
    fun `mojang news feed parses java articles and resolves relative assets`() {
        val sample = """
            {
              "version": 1,
              "entries": [
                {
                  "title": "Bedrock Beta",
                  "category": "Minecraft: Bedrock Edition",
                  "date": "2026-12-20",
                  "text": "Mobile update.",
                  "newsType": ["Bedrock"],
                  "readMoreLink": "https://www.minecraft.net/en-us/article/bedrock",
                  "newsPageImage": { "url": "/repository/images/bedrock.jpg" }
                },
                {
                  "title": "Old Java Snapshot",
                  "category": "Minecraft: Java Edition",
                  "date": "2026-12-10",
                  "text": "Bug fixes.",
                  "newsType": ["Java"],
                  "readMoreLink": "/en-us/article/old-snapshot",
                  "newsPageImage": { "url": "/repository/images/old.jpg" }
                },
                {
                  "title": "New Java Release",
                  "category": "Minecraft: Java Edition",
                  "date": "2026-12-22",
                  "text": "New features!",
                  "newsType": ["Java"],
                  "readMoreLink": "https://www.minecraft.net/en-us/article/new-release",
                  "playPageImage": { "url": "/repository/images/new.png" }
                }
              ]
            }
        """.trimIndent()

        val posts = NewsFeed.parse(sample)
        assertEquals(2, posts.size)
        assertEquals("New Java Release", posts[0].title)
        assertEquals("Minecraft: Java Edition — New features!", posts[0].summary)
        assertEquals("https://www.minecraft.net/en-us/article/new-release", posts[0].link)
        assertEquals("https://launchercontent.mojang.com/repository/images/new.png", posts[0].image)

        assertEquals("Old Java Snapshot", posts[1].title)
        assertEquals("https://www.minecraft.net/en-us/article/old-snapshot", posts[1].link)
        assertEquals("https://launchercontent.mojang.com/repository/images/old.jpg", posts[1].image)
    }

    @Test
    fun `frost friend code and symmetric dm chat keys stay consistent`() {
        assertEquals("AB12CD34", FrostAuthService.deriveFriendCode("ab12cd34xyz999"))
        assertEquals("", FrostAuthService.deriveFriendCode(null))
        assertEquals(
            FrostSocialService.dmChatKey("uid_alice", "uid_bob"),
            FrostSocialService.dmChatKey("uid_bob", "uid_alice"),
        )
        assertEquals("dm__uid_alice__uid_bob", FrostSocialService.dmChatKey("uid_alice", "uid_bob"))
    }

    @Test
    fun `frost messages parse numerically in chronological order with session invites`() {
        val raw = """
            {
              "m_late": {
                "sender": "uid_bob",
                "content": "Invited you to Hypixel",
                "sentAt": 1798000005000,
                "sessionInvite": {
                  "id": 77,
                  "sessionId": "mc_room1",
                  "status": "pending",
                  "serverAddress": "mc.hypixel.net",
                  "serverName": "Hypixel"
                }
              },
              "m_early": {
                "sender": "uid_alice",
                "content": "hey",
                "sentAt": 999999999999
              }
            }
        """.trimIndent()
        val obj = FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), raw)
        val parsed = FrostSocialService.parseMessagesObject(42, obj)
        assertEquals(2, parsed.size)
        assertEquals("hey", parsed[0].content)
        assertEquals("Invited you to Hypixel", parsed[1].content)
        assertNotNull(parsed[1].sessionInvite)
        assertEquals("mc.hypixel.net", parsed[1].sessionInvite?.serverAddress)
        assertEquals("Hypixel", parsed[1].sessionInvite?.serverName)
    }

    @Test
    fun `frost messages auto-expire strictly at 12 AM IST daily boundary and format countdown`() {
        // 2026-12-25T18:30:00Z == 2026-12-26 00:00:00 IST
        val dec26MidnightIst = 1798223400000L
        val dec26Morning1030Ist = dec26MidnightIst + 10L * 3600L * 1000L + 30L * 60L * 1000L
        assertEquals(dec26MidnightIst, FrostChatRetention.latestIstMidnightEpochMs(dec26Morning1030Ist))
        assertEquals(dec26MidnightIst + FrostChatRetention.ONE_DAY_MS, FrostChatRetention.nextIstMidnightEpochMs(dec26Morning1030Ist))
        assertEquals("13h 30m 00s", FrostChatRetention.formatCountdownRemaining(dec26Morning1030Ist))

        val raw = """
            {
              "m_before_midnight": { "sender": "uid_a", "content": "yesterday", "sentAt": ${dec26MidnightIst - 1_000L} },
              "m_older": { "sender": "uid_a", "content": "very old", "sentAt": ${dec26MidnightIst - 60_000L} },
              "m_exact_midnight": { "sender": "uid_b", "content": "midnight exact", "sentAt": $dec26MidnightIst },
              "m_today": { "sender": "uid_b", "content": "today", "sentAt": ${dec26MidnightIst + 60_000L} }
            }
        """.trimIndent()
        val obj = FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), raw)

        val expired = FrostSocialService.expiredMessageKeys(obj, nowMs = dec26Morning1030Ist)
        assertEquals(setOf("m_before_midnight", "m_older"), expired.toSet())

        val active = FrostSocialService.parseMessagesObject(42, obj, nowMs = dec26Morning1030Ist)
        assertEquals(listOf("midnight exact", "today"), active.map { it.content })

        val fsDocs = listOf(
            FirestoreDocument(
                "fs_old",
                buildJsonObject {
                    put("sender", FrostFirestoreRest.fsString("uid_a"))
                    put("content", FrostFirestoreRest.fsString("old fs"))
                    put("sentAt", FrostFirestoreRest.fsLong(dec26MidnightIst - 5_000L))
                },
            ),
            FirestoreDocument(
                "fs_new",
                buildJsonObject {
                    put("sender", FrostFirestoreRest.fsString("uid_b"))
                    put("content", FrostFirestoreRest.fsString("today fs"))
                    put("sentAt", FrostFirestoreRest.fsLong(dec26MidnightIst + 5_000L))
                },
            ),
        )
        assertEquals(listOf("fs_old"), FrostSocialService.expiredFirestoreDocIds(fsDocs, dec26Morning1030Ist))
        assertEquals(listOf("today fs"), FrostSocialService.parseFirestoreMessages(42, fsDocs, dec26Morning1030Ist).map { it.content })
    }

    @Test
    fun `togetherRooms parses server invites, eos p2p invites, and filters declined or closed`() {
        val raw = """
            {
              "room_server": {
                "hostUid": "uid_bob",
                "hostName": "Bob",
                "status": "open",
                "invitedUids": { "uid_alice": true },
                "hostedServer": {
                  "motd": "Frost SMP",
                  "directAddress": "play.frost.example:25565",
                  "mcVersion": "26.3",
                  "software": "fabric",
                  "active": true
                },
                "updatedAt": 1798000002000
              },
              "room_p2p": {
                "hostUid": "uid_carol",
                "hostName": "Carol",
                "status": "open",
                "eosProductUserId": "puid_carol",
                "eosSessionId": "sock_carol",
                "invitedUids": ["uid_alice"],
                "acceptedUids": { "uid_alice": true },
                "updatedAt": 1798000001000
              },
              "room_declined": {
                "hostUid": "uid_dave",
                "status": "open",
                "invitedUids": { "uid_alice": true },
                "declinedUids": { "uid_alice": true }
              },
              "room_closed": {
                "hostUid": "uid_eve",
                "status": "closed",
                "invitedUids": { "uid_alice": true }
              }
            }
        """.trimIndent()
        val obj = FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), raw)
        val invites = FrostSocialService.parseTogetherRooms("uid_alice", obj)
        assertEquals(2, invites.size)

        val serverInv = invites.first { it.sessionId == "room_server" }
        assertEquals("pending", serverInv.status)
        assertEquals("play.frost.example:25565", serverInv.serverAddress)
        assertEquals("Frost SMP", serverInv.serverName)

        val p2pInv = invites.first { it.sessionId == "room_p2p" }
        assertEquals("accepted", p2pInv.status)
        assertEquals("puid_carol", p2pInv.eosProductUserId)
        assertEquals("sock_carol", p2pInv.eosSessionId)
        assertNull(p2pInv.serverAddress)
    }

    @Test
    fun `frost auth json parser accepts launcher sso fields`() {
        val parsed = FrostAuthService.parseSessionJson(
            """
            {
              "localId": "uid_123",
              "email": "player@frost.test",
              "displayName": "",
              "id_token": "tok_abc",
              "refresh_token": "ref_xyz",
              "expiresAt": 1799999999000
            }
            """.trimIndent(),
        )
        assertNotNull(parsed)
        assertTrue(parsed?.uid == "uid_123")
        assertEquals("player", parsed?.displayName)
        assertEquals("tok_abc", parsed?.idToken)
        assertEquals("ref_xyz", parsed?.refreshToken)
        assertEquals(1799999999000L, parsed?.expiresAtMs)
        assertNull(FrostAuthService.parseSessionJson("""{"uid":""}"""))
    }

    @Test
    fun `rtdb members parser handles map array and dm key fallback`() {
        val mapMeta = buildJsonObject {
            putJsonObject("members") {
                put("uidA", true)
                put("uidB", false)
                put("uidC", true)
            }
        }
        assertEquals(
            listOf("uidA", "uidC"),
            FrostSocialService.parseMembersFromMeta("dm__uidA__uidC", mapMeta),
        )

        val arrayMeta = buildJsonObject {
            put(
                "members",
                buildJsonArray {
                    add("uidX")
                    add("uidY")
                    add("uidX")
                },
            )
        }
        assertEquals(
            listOf("uidX", "uidY"),
            FrostSocialService.parseMembersFromMeta("grp_123", arrayMeta),
        )

        val emptyMeta = buildJsonObject {}
        assertEquals(
            listOf("alice", "bob"),
            FrostSocialService.parseMembersFromMeta("dm__alice__bob", emptyMeta),
        )
    }

    @Test
    fun `rtdb chat meta summary tracks unread state and ist expiration`() {
        val nowMs = 1_700_000_000_000L
        val lastAtMs = nowMs - 1_000L
        val olderReadMs = nowMs - 5_000L
        val twoDaysAgoMs = nowMs - 172_800_000L

        val unreadMeta = buildJsonObject {
            put("kind", "dm")
            putJsonObject("members") {
                put("me", true)
                put("friend", true)
            }
            putJsonObject("lastMessage") {
                put("content", "Hello from launcher")
                put("sender", "friend")
                put("sentAt", lastAtMs)
            }
            putJsonObject("readAt") {
                put("me", olderReadMs)
            }
        }
        val unreadSummary = FrostSocialService.parseChatMetaSummary(
            chatKey = "dm__friend__me",
            obj = unreadMeta,
            selfUid = "me",
            nowMs = nowMs,
        )
        assertEquals(GroupKind.Dm, unreadSummary.kind)
        assertEquals(listOf("me", "friend"), unreadSummary.members)
        assertEquals("Hello from launcher", unreadSummary.lastMessage?.content)
        assertEquals("friend", unreadSummary.lastMessage?.sender)
        assertTrue(unreadSummary.unread)

        val readByMeMeta = buildJsonObject {
            put("kind", "dm")
            putJsonObject("lastMessage") {
                put("content", "Seen message")
                put("sender", "friend")
                put("sentAt", lastAtMs)
            }
            putJsonObject("readAt") {
                put("me", nowMs)
            }
        }
        assertFalse(
            FrostSocialService.parseChatMetaSummary(
                chatKey = "dm__friend__me",
                obj = readByMeMeta,
                selfUid = "me",
                nowMs = nowMs,
            ).unread,
        )

        val sentByMeMeta = buildJsonObject {
            put("kind", "dm")
            putJsonObject("lastMessage") {
                put("content", "Outgoing")
                put("sender", "me")
                put("sentAt", lastAtMs)
            }
        }
        assertFalse(
            FrostSocialService.parseChatMetaSummary(
                chatKey = "dm__friend__me",
                obj = sentByMeMeta,
                selfUid = "me",
                nowMs = nowMs,
            ).unread,
        )

        val expiredMeta = buildJsonObject {
            put("kind", "dm")
            putJsonObject("lastMessage") {
                put("content", "Yesterday chat")
                put("sender", "friend")
                put("sentAt", twoDaysAgoMs)
            }
        }
        val expiredSummary = FrostSocialService.parseChatMetaSummary(
            chatKey = "dm__friend__me",
            obj = expiredMeta,
            selfUid = "me",
            nowMs = nowMs,
        )
        assertNull(expiredSummary.lastMessage)
        assertFalse(expiredSummary.unread)
    }

    @Test
    fun `cloudflare messages array parser preserves valid messages and filters ist expired ones`() {
        val nowMs = 1_700_000_000_000L
        val messages = buildJsonArray {
            add(
                buildJsonObject {
                    put("id", "m_expired")
                    put("sender", "uid_a")
                    put("content", "Yesterday msg")
                    put("sentAt", nowMs - 172_800_000L)
                },
            )
            add(
                buildJsonObject {
                    put("id", "m_today")
                    put("sender", "uid_b")
                    put("content", "Live Cloudflare DM")
                    put("sentAt", nowMs - 1_000L)
                    putJsonObject("sessionInvite") {
                        put("id", 42)
                        put("sessionId", "ROOM42")
                        put("status", "pending")
                        put("serverAddress", "play.frost.example:25565")
                        put("serverName", "Frost SMP")
                    }
                },
            )
        }
        val parsed = FrostSocialService.parseCloudflareMessagesPayload(77, messages, nowMs)
        assertEquals(1, parsed.size)
        assertEquals("uid_b", parsed.single().sender)
        assertEquals("Live Cloudflare DM", parsed.single().content)
        assertEquals("ROOM42", parsed.single().sessionInvite?.sessionId)
        assertEquals("play.frost.example:25565", parsed.single().sessionInvite?.serverAddress)
        assertEquals("a%20b%2Fc", FrostFirebaseConfig.urlEncode("a b/c"))
    }
}
