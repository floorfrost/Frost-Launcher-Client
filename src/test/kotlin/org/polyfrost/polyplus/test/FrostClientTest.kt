package org.polyfrost.polyplus.test

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.polyfrost.polyplus.client.frost.FrostAuthService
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
}
