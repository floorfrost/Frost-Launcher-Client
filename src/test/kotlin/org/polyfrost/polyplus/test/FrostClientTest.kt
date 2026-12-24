package org.polyfrost.polyplus.test

import kotlinx.serialization.json.JsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.polyfrost.polyplus.client.frost.FrostAuthService
import org.polyfrost.polyplus.client.frost.FrostFirebaseConfig
import org.polyfrost.polyplus.client.frost.FrostSocialService
import org.polyfrost.polyplus.client.gui.news.NewsFeed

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
    fun `frost messages auto-expire after 24 hours`() {
        val now = 1_800_000_000_000L
        val ttl = FrostSocialService.MESSAGE_TTL_MS
        val raw = """
            {
              "m_exact_24h": { "sender": "uid_a", "content": "old exact", "sentAt": ${now - ttl} },
              "m_older": { "sender": "uid_a", "content": "very old", "sentAt": ${now - ttl - 60_000L} },
              "m_fresh": { "sender": "uid_b", "content": "recent", "sentAt": ${now - ttl + 1_000L} },
              "m_just_now": { "sender": "uid_b", "content": "new", "sentAt": ${now - 5_000L} }
            }
        """.trimIndent()
        val obj = FrostFirebaseConfig.JSON.decodeFromString(JsonObject.serializer(), raw)

        val expired = FrostSocialService.expiredMessageKeys(obj, nowMs = now)
        assertEquals(setOf("m_exact_24h", "m_older"), expired.toSet())

        val active = FrostSocialService.parseMessagesObject(42, obj, nowMs = now)
        assertEquals(listOf("recent", "new"), active.map { it.content })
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
}
