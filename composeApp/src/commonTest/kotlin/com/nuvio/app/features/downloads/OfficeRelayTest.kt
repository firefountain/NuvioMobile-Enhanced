package com.nuvio.app.features.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Fork (firefountain): OFFICE relay rules that do not need a network.
class OfficeRelayTest {
    private fun item(id: String, office: OfficeLink? = null, status: DownloadStatus = DownloadStatus.Queued) = DownloadItem(
        id = id, contentType = "series", parentMetaId = "tt1", parentMetaType = "series", videoId = "tt1:1:$id",
        title = "Show", seasonNumber = 1, episodeNumber = id.length, streamTitle = "s", providerName = "p",
        sourceUrl = "https://example.test/$id.mkv", fileName = "$id.mkv", status = status,
        createdAtEpochMs = id.length.toLong(), updatedAtEpochMs = 0, office = office,
    )

    @Test fun downloadsWaitingOnOfficeAreNeverStartedLocally() {
        val waiting = item("a", OfficeLink("c1", state = OfficeJobState.TRANSCODING))
        val ready = item("bb", OfficeLink("c2", jobId = "j2", state = OfficeJobState.READY))
        val policy = DownloadQueuePolicy(maxDownloads = 3, maxEpisodesPerShow = 3, maxShows = 3, isNetworkAllowed = true)
        assertTrue(waiting.isAwaitingOffice)
        assertFalse(ready.isAwaitingOffice)
        assertEquals("bb", policy.nextToStart(listOf(waiting, ready))?.id)
        assertNull(policy.nextToStart(listOf(waiting)))
    }

    @Test fun jobStateIsMergedIntoTheLink() {
        val job = OfficeJobDto(
            id = "j1", clientJobId = "c1", state = OfficeJobState.TRANSCODING, progress = 1.7, message = "x",
            meta = OfficeMetaDto(type = "series", parentMetaId = "tt1", videoId = "tt1:1:1", title = "Show"),
        )
        val merged = OfficeLink("c1").mergedWith(job)
        assertEquals("j1", merged.jobId)
        assertEquals(OfficeJobState.TRANSCODING, merged.state)
        assertEquals(1f, merged.progress) // clamped
    }

    @Test fun officeLinkSurvivesPersistenceAndOldRecordsHaveNone() {
        val original = item("a", OfficeLink("c1", jobId = "j1", state = OfficeJobState.QUEUED))
        val decoded = DownloadsCodec.decodePayload(DownloadsCodec.encodePayload(listOf(original))).items.single()
        assertEquals(original, decoded)
        val withoutOffice = DownloadsCodec.encodePayload(listOf(item("b"))).replace(",\"office\":null", "")
        assertNull(DownloadsCodec.decodePayload(withoutOffice).items.single().office)
    }

    @Test fun manifestRelayFieldParses() {
        val manifest = """{"name":"OFFICE","version":"1","scrapers":[],"nuvioRelay":{"version":1,"api":"http://10.242.0.5:8792/p/t/api/v1","profile":"Ana"}}"""
        val relay = OfficeRelay.json.parseToJsonElement(manifest)
        val field = OfficeRelay.json.decodeFromJsonElement(
            OfficeRelayManifestField.serializer(),
            (relay as kotlinx.serialization.json.JsonObject)["nuvioRelay"]!!,
        )
        assertEquals("Ana", field.profile)
        assertTrue(field.api.endsWith("/api/v1"))
    }

    // Fork (firefountain): home network first, then the address that worked last, then ZeroTier.
    @Test
    fun officeCandidatesPreferTheHomeNetwork() {
        assertEquals(
            listOf("http://192.168.1.20:8792", OFFICE_BASE_URL),
            officeBaseCandidates(listOf("http://192.168.1.20:8792/"), OFFICE_BASE_URL),
        )
        assertEquals(
            listOf("http://192.168.1.20:8792", OFFICE_BASE_URL),
            officeBaseCandidates(emptyList(), "http://192.168.1.20:8792"),
        )
        assertEquals(listOf(OFFICE_BASE_URL), officeBaseCandidates(emptyList(), null))
    }

    @Test
    fun announcedAddressesMustBePlainHttpBases() {
        assertEquals(true, isPlausibleOfficeBase("http://192.168.1.20:8792"))
        assertEquals(false, isPlausibleOfficeBase("https://evil.example/x"))
        assertEquals(false, isPlausibleOfficeBase("http://192.168.1.20:8792/provision"))
        assertEquals(
            listOf(OFFICE_BASE_URL),
            officeBaseCandidates(listOf("javascript:alert(1)", "http://a b"), "file:///etc"),
        )
    }
}
