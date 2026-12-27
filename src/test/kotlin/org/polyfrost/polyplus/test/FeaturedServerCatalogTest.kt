package org.polyfrost.polyplus.test

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.polyfrost.polyplus.client.featured.FeaturedServerCachePolicy
import org.polyfrost.polyplus.client.featured.FeaturedServerCatalogCodec
import org.polyfrost.polyplus.client.featured.FeaturedServerColors
import org.polyfrost.polyplus.client.featured.FeaturedServers
import org.polyfrost.polyplus.client.featured.FeaturedServersSnapshot
import org.polyfrost.polyplus.client.featured.MainMenuFeaturedServer
import org.polyfrost.polyplus.client.featured.OutlineStyle
import org.polyfrost.polyplus.client.featured.PartnerServersCodec
import org.polyfrost.polyplus.client.featured.PartnerServersPayload
import org.polyfrost.polyplus.client.featured.normalizeServerAddress
import java.time.Instant
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject

class FeaturedServerCatalogTest {
    @Test
    fun `skips servers that do not support the running minecraft version`() {
        val body = """{"schema_version":1,"servers":[
          {"id":"all","name":"All","address":"all.example","outline_color":"#ffffff"},
          {"id":"modern","name":"Modern","address":"modern.example","outline_color":"#ffffff","minecraft_versions":[">=1.9"]},
          {"id":"legacy","name":"Legacy","address":"legacy.example","outline_color":"#ffffff","minecraft_versions":["1.8.9","26.1.x"]}
        ]}"""

        assertEquals(listOf("all", "legacy"), FeaturedServerCatalogCodec.decode(body, "1.8.9").servers.map { it.id })
        assertEquals(listOf("all", "modern"), FeaturedServerCatalogCodec.decode(body, "1.21.11").servers.map { it.id })
        assertEquals(listOf("all", "modern", "legacy"), FeaturedServerCatalogCodec.decode(body, "26.1.2").servers.map { it.id })
        assertEquals(listOf("all", "modern", "legacy"), FeaturedServerCatalogCodec.decode(body).servers.map { it.id })
    }

    @Test
    fun `decodes solid rainbow and future outline styles independently`() {
        val result = FeaturedServerCatalogCodec.decode(
            """
            {
              "schema_version": 1,
              "servers": [
                {"id":"solid","name":"Solid","address":"solid.example","outline_color":"#7C3AED"},
                {"id":"rainbow","name":"Rainbow","address":"rainbow.example","outline_color":"rainbow"},
                {"id":"none","name":"None","address":"none.example","outline_color":"none"},
                {"id":"future","name":"Future","address":"future.example","outline_color":{"type":"gradient","colors":["#f00","#00f"]}},
                {"id":"broken","outline_color":"#xyz"}
              ]
            }
            """.trimIndent(),
        )

        assertEquals(listOf("solid", "rainbow", "none", "future"), result.servers.map { it.id })
        assertEquals(0xFF7C3AED.toInt(), (result.servers[0].outlineStyle as OutlineStyle.Solid).argb)
        assertEquals(OutlineStyle.Rainbow, result.servers[1].outlineStyle)
        assertEquals(OutlineStyle.None, result.servers[2].outlineStyle)
        assertInstanceOf(OutlineStyle.Unsupported::class.java, result.servers[3].outlineStyle)
        assertInstanceOf(JsonObject::class.java, (result.servers[3].outlineStyle as OutlineStyle.Unsupported).raw)
        assertEquals(1, result.warnings.size)
    }

    @Test
    fun `bad campaign becomes sponsored instead of removing server`() {
        val result = FeaturedServerCatalogCodec.decode(
            """{"schema_version":1,"servers":[{
              "id":"server","name":"Server","address":"play.example","outline_color":"#ffffff",
              "featured":{"campaign_id":"campaign","starts_at":"bad","ends_at":"also-bad","title":"Title","description":"Body","cta_label":"Play"}
            }]}""",
        )
        assertEquals(1, result.servers.size)
        assertEquals(null, result.servers.single().featured)
        assertTrue(result.warnings.single().contains("featured ignored"))
    }

    @Test
    fun `bad optional image does not remove campaign`() {
        val result = FeaturedServerCatalogCodec.decode(
            """{"schema_version":1,"servers":[{
              "id":"server","name":"Server","address":"play.example","outline_color":"#ffffff",
              "featured":{"campaign_id":"campaign","starts_at":"2026-01-01T00:00:00Z","ends_at":"2027-01-01T00:00:00Z","title":"Title","description":"Body","cta_label":"Play","image_url":"http://example.invalid/banner.png"}
            }]}""",
        )
        assertEquals("campaign", result.servers.single().featured?.campaignId)
        assertEquals(null, result.servers.single().featured?.imageUrl)
    }

    @Test
    fun `selection partitions every visible server once`() {
        val decoded = FeaturedServerCatalogCodec.decode(
            """{"schema_version":1,"servers":[
              {"id":"a","name":"A","address":"a.example","outline_color":"#ffffff","featured":{"campaign_id":"one","starts_at":"2026-01-01T00:00:00Z","ends_at":"2027-01-01T00:00:00Z","title":"A","description":"A","cta_label":"Play"}},
              {"id":"b","name":"B","address":"b.example","outline_color":"#ffffff"},
              {"id":"c","name":"C","address":"c.example","outline_color":"#ffffff","featured":{"campaign_id":"three","starts_at":"2026-01-01T00:00:00Z","ends_at":"2027-01-01T00:00:00Z","title":"C","description":"C","cta_label":"Play"}}
            ]}""",
        )
        val now = Instant.parse("2026-09-05T00:00:00Z").toEpochMilli()
        val snapshot = FeaturedServersSnapshot(
            decoded.servers,
            mainMenuDismissedCampaignIds = setOf("one"),
            multiplayerDismissedCampaignIds = setOf("three"),
            expiresAtMillis = now + 1_000,
            revision = 1,
        )
        assertEquals(listOf("c"), snapshot.mainMenuFeaturedServers(now).map { it.id })
        assertEquals(listOf("a", "b"), snapshot.featuredServers(now).map { it.id })
        assertEquals(listOf("c"), snapshot.sponsoredServers(now).map { it.id })
        assertTrue(snapshot.isMultiplayerRestorable(decoded.servers[2], now))
        assertFalse(snapshot.isMultiplayerRestorable(decoded.servers[0], now))
        assertFalse(snapshot.isMultiplayerRestorable(decoded.servers[1], now))
        assertTrue(snapshot.visibleServers(now + 1_000).isEmpty())
    }

    @Test
    fun `campaigns are dismissible unless the catalog opts out`() {
        val decoded = FeaturedServerCatalogCodec.decode(
            """{"schema_version":1,"servers":[
              {"id":"sticky","name":"Sticky","address":"sticky.example","outline_color":"none","featured":{"campaign_id":"sticky","starts_at":"2026-01-01T00:00:00Z","ends_at":"2027-01-01T00:00:00Z","title":"Sticky","description":"Sticky","cta_label":"Play","dismissible_in_main_menu":true,"dismissible_in_server_list":false}},
              {"id":"default","name":"Default","address":"default.example","outline_color":"none","featured":{"campaign_id":"default","starts_at":"2026-01-01T00:00:00Z","ends_at":"2027-01-01T00:00:00Z","title":"Default","description":"Default","cta_label":"Play"}}
            ]}""",
        )
        val sticky = decoded.servers[0].featured!!
        val fallback = decoded.servers[1].featured!!
        assertTrue(sticky.dismissibleInMainMenu)
        assertFalse(sticky.dismissibleInServerList)
        assertTrue(fallback.dismissibleInMainMenu)
        assertTrue(fallback.dismissibleInServerList)

        val now = Instant.parse("2026-09-05T00:00:00Z").toEpochMilli()
        val snapshot = FeaturedServersSnapshot(
            decoded.servers,
            multiplayerDismissedCampaignIds = setOf("sticky", "default"),
            expiresAtMillis = now + 1_000,
            revision = 1,
        )
        assertEquals(emptyList<String>(), snapshot.featuredServers(now).map { it.id })
        assertEquals(listOf("sticky", "default"), snapshot.sponsoredServers(now).map { it.id })
        assertFalse(snapshot.isMultiplayerDismissible("sticky"))
        assertTrue(snapshot.isMultiplayerDismissible("default"))
        assertTrue(snapshot.isMultiplayerRestorable(decoded.servers[0], now))
        assertTrue(snapshot.isMultiplayerRestorable(decoded.servers[1], now))
    }

    @Test
    fun `main menu dismissal is independent of the server list`() {
        val decoded = FeaturedServerCatalogCodec.decode(
            """{"schema_version":1,"servers":[
              {"id":"sticky","name":"Sticky","address":"sticky.example","outline_color":"none","featured":{"campaign_id":"sticky","starts_at":"2026-01-01T00:00:00Z","ends_at":"2027-01-01T00:00:00Z","title":"Sticky","description":"Sticky","cta_label":"Play now","dismissible_in_main_menu":false,"dismissible_in_server_list":true}},
              {"id":"closable","name":"Closable","address":"closable.example","outline_color":"none","featured":{"campaign_id":"closable","starts_at":"2026-01-01T00:00:00Z","ends_at":"2027-01-01T00:00:00Z","title":"Closable","description":"Closable","cta_label":"Play now"}}
            ]}""",
        )
        val now = Instant.parse("2026-09-05T00:00:00Z").toEpochMilli()
        val snapshot = FeaturedServersSnapshot(
            decoded.servers,
            mainMenuDismissedCampaignIds = setOf("sticky", "closable"),
            expiresAtMillis = now + 1_000,
            revision = 1,
        )
        assertFalse(snapshot.isMainMenuDismissible("sticky"))
        assertTrue(snapshot.isMainMenuDismissible("closable"))
        assertEquals(listOf("sticky"), snapshot.mainMenuFeaturedServers(now).map { it.id })
        assertEquals("sticky", MainMenuFeaturedServer.current(snapshot, now)?.id)
        assertFalse(MainMenuFeaturedServer.isDismissible(decoded.servers[0]))
        assertTrue(MainMenuFeaturedServer.isDismissible(decoded.servers[1]))
        assertEquals(listOf("sticky", "closable"), snapshot.featuredServers(now).map { it.id })
    }

    @Test
    fun `catalog icons sit next to the catalog itself`() {
        val catalog = "https://data-v2.polyfrost.org/oneclient/servers.json"
        assertEquals(
            "https://data-v2.polyfrost.org/oneclient/servers/colorgens.png",
            FeaturedServers.iconUrl(catalog, "colorgens"),
        )
        assertEquals(
            "https://data-v2.polyfrost.org/oneclient/servers/a%2Fb%20c.png",
            FeaturedServers.iconUrl(catalog, "a/b c"),
        )
    }

    @Test
    fun `rainbow is deterministic distinct and wraps at four seconds`() {
        val start = FeaturedServerColors.rainbowAt(0f, 0L)
        assertEquals(start, FeaturedServerColors.rainbowAt(0f, 4_000L))
        assertFalse(start == FeaturedServerColors.rainbowAt(0.25f, 0L))
        assertFalse(start == FeaturedServerColors.rainbowAt(0f, 1_000L))
        assertEquals(0x00000000, FeaturedServerColors.colorAt(OutlineStyle.None, 0f, 0L))
        assertEquals(FeaturedServerColors.FALLBACK_ARGB, FeaturedServerColors.colorAt(OutlineStyle.Unsupported(JsonNull), 0f, 0L))
    }

    @Test
    fun `normalizes default ports and host casing`() {
        assertEquals("play.example.net:25565", normalizeServerAddress("PLAY.Example.Net."))
        assertEquals("play.example.net:25565", normalizeServerAddress("play.example.net:25565"))
        assertEquals("[2001:db8::1]:25565", normalizeServerAddress("[2001:DB8::1]"))
    }

    @Test
    fun `cache and refresh boundaries are exact`() {
        val fetchedAt = 1_000L
        assertTrue(FeaturedServerCachePolicy.isFresh(fetchedAt, fetchedAt))
        assertFalse(FeaturedServerCachePolicy.isFresh(fetchedAt, FeaturedServerCachePolicy.expiresAt(fetchedAt)))
        assertTrue(FeaturedServerCachePolicy.shouldRefresh(0L, fetchedAt, false))
        assertFalse(FeaturedServerCachePolicy.shouldRefresh(fetchedAt, fetchedAt + 1_000L, false))
        assertTrue(FeaturedServerCachePolicy.shouldRefresh(fetchedAt, fetchedAt + FeaturedServerCachePolicy.REFRESH_INTERVAL_MILLIS, false))
        assertTrue(FeaturedServerCachePolicy.shouldRefresh(fetchedAt, fetchedAt + 1L, true))
    }

    @Test
    fun `decodes default and custom partner server payloads from launcher and firestore`() {
        val defaultPayload = PartnerServersPayload(
            configured = false,
            updatedAt = 0L,
            servers = PartnerServersCodec.DEFAULT_SERVERS,
        )
        val defaultMapped = PartnerServersCodec.toFeaturedServers(defaultPayload)
        assertEquals(1, defaultMapped.size)
        assertEquals("Dark SMP", defaultMapped[0].name)
        assertEquals("dark.mcwrite.net:20024", defaultMapped[0].address)
        assertEquals(null, FeaturedServers.iconUrl("darksmp"))

        val launcherJson = """
            {
              "configured": true,
              "updatedAt": 1700000000000,
              "servers": [
                {"id": "darksmp", "name": "Dark SMP", "host": "dark.mcwrite.net", "port": 20024, "enabled": true},
                {"id": "paused", "name": "Paused SMP", "host": "paused.example.net", "port": 25565, "enabled": false}
              ]
            }
        """.trimIndent()
        val decodedLauncher = PartnerServersCodec.decodeLauncherJson(launcherJson)!!
        val activeFromLauncher = PartnerServersCodec.toFeaturedServers(decodedLauncher)
        assertEquals(1, activeFromLauncher.size)
        assertEquals("dark.mcwrite.net:20024", activeFromLauncher[0].address)

        val firestoreDocJson = """
            {
              "fields": {
                "configured": {"booleanValue": true},
                "updatedAt": {"integerValue": "1700000005000"},
                "servers": {
                  "arrayValue": {
                    "values": [
                      {
                        "mapValue": {
                          "fields": {
                            "id": {"stringValue": "darksmp"},
                            "name": {"stringValue": "Dark SMP"},
                            "host": {"stringValue": "dark.mcwrite.net"},
                            "port": {"integerValue": "20024"},
                            "enabled": {"booleanValue": true}
                          }
                        }
                      }
                    ]
                  }
                }
              }
            }
        """.trimIndent()
        val decodedFirestore = PartnerServersCodec.decodeFirestoreDocument(firestoreDocJson)!!
        assertEquals(1700000005000L, decodedFirestore.updatedAt)
        val activeFromFirestore = PartnerServersCodec.toFeaturedServers(decodedFirestore)
        assertEquals("Dark SMP", activeFromFirestore[0].name)
        assertEquals("dark.mcwrite.net:20024", activeFromFirestore[0].address)
    }

    @Test
    fun `partner servers are dismissible and respect hidden timestamps across updates`() {
        val launcherJson = """
            {
              "configured": true,
              "updatedAt": 1700000000000,
              "servers": [
                {"id": "darksmp", "name": "Dark SMP", "host": "dark.mcwrite.net", "port": 20024, "enabled": true, "updatedAt": 1700000000000},
                {"id": "hunter-mc", "name": "Hunter Mc", "host": "play.huntermc.online", "port": 25565, "enabled": true, "updatedAt": 1700000000000}
              ]
            }
        """.trimIndent()
        val payload = PartnerServersCodec.decodeLauncherJson(launcherJson)!!
        val initial = PartnerServersCodec.toFeaturedServers(payload)
        assertEquals(2, initial.size)
        assertTrue(initial.all { it.featured?.dismissibleInServerList == true })

        val hidden = mapOf("darksmp" to 1700000000000L)
        val filtered = PartnerServersCodec.toFeaturedServers(payload, hidden)
        assertEquals(listOf("hunter-mc"), filtered.map { it.id })

        val readdedPayload = PartnerServersCodec.decodeLauncherJson(
            """
            {
              "configured": true,
              "updatedAt": 1700000005000,
              "servers": [
                {"id": "darksmp", "name": "Dark SMP", "host": "dark.mcwrite.net", "port": 20024, "enabled": true, "updatedAt": 1700000005000},
                {"id": "hunter-mc", "name": "Hunter Mc", "host": "play.huntermc.online", "port": 25565, "enabled": true, "updatedAt": 1700000000000}
              ]
            }
            """.trimIndent(),
        )!!
        val restored = PartnerServersCodec.toFeaturedServers(readdedPayload, hidden)
        assertEquals(listOf("darksmp", "hunter-mc"), restored.map { it.id })
    }
}
