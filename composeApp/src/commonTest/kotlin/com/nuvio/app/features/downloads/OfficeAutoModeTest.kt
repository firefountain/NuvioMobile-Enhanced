package com.nuvio.app.features.downloads

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaVideo
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Fork (firefountain): "Download through OFFICE" (contract v1.3) rules that need no network.
class OfficeAutoModeTest {
    private fun episodeItem(season: Int? = 2, episode: Int? = 5, status: DownloadStatus = DownloadStatus.Queued, office: OfficeLink? = null) = DownloadItem(
        id = "d1", contentType = "series", parentMetaId = "tt0903747", parentMetaType = "series",
        videoId = "tt0903747:$season:$episode", title = "Breaking Bad", seasonNumber = season, episodeNumber = episode,
        episodeTitle = "Episode", poster = "https://img.test/p.jpg", streamTitle = "OFFICE 720p", providerName = "OFFICE",
        sourceUrl = "", fileName = "bb.mp4", status = status, createdAtEpochMs = 1, updatedAtEpochMs = 1, office = office,
    )

    private fun encode(request: OfficeCreateJobRequest): JsonObject =
        OfficeRelay.json.parseToJsonElement(OfficeRelay.json.encodeToString(OfficeCreateJobRequest.serializer(), request)).jsonObject

    @Test fun autoJobBodyAsksOfficeToFindTheSource() {
        val link = OfficeLink("c1", targetDeviceIds = listOf("ipad"), auto = true)
        val body = encode(buildOfficeAutoJobRequest(episodeItem(), link, setOf(OfficeFeature.AUTO_SOURCE)))
        val source = body.getValue("source").jsonObject
        assertEquals("true", source.getValue("auto").jsonPrimitive.content)
        assertFalse("url" in source)
        assertFalse("headers" in source)
        val meta = body.getValue("meta").jsonObject
        assertEquals("series", meta.getValue("type").jsonPrimitive.content)
        assertEquals("tt0903747", meta.getValue("parentMetaId").jsonPrimitive.content)
        assertEquals("2", meta.getValue("season").jsonPrimitive.content)
        assertEquals("5", meta.getValue("episode").jsonPrimitive.content)
        assertEquals("Breaking Bad", meta.getValue("title").jsonPrimitive.content)
        assertEquals("c1", body.getValue("clientJobId").jsonPrimitive.content)
        assertEquals("ipad", body.getValue("targetDeviceIds").toString().trim('[', ']', '"'))
        assertEquals(OfficeQuality.HEVC_720P, body.getValue("quality").jsonPrimitive.content)
    }

    @Test fun autoJobUsesTheSmallPresetWhenOfficeHasIt() {
        val body = encode(buildOfficeAutoJobRequest(episodeItem(), OfficeLink("c1", auto = true), setOf(OfficeFeature.AUTO_SOURCE, OfficeFeature.SMALL_PRESET)))
        assertEquals("720p-hevc-small", body.getValue("quality").jsonPrimitive.content)
    }

    @Test fun autoMovieJobHasMovieTypeAndNoEpisode() {
        val movie = episodeItem(season = null, episode = null).copy(contentType = "movie", parentMetaType = "movie")
        val meta = encode(buildOfficeAutoJobRequest(movie, OfficeLink("c1", auto = true), emptySet())).getValue("meta").jsonObject
        assertEquals("movie", meta.getValue("type").jsonPrimitive.content)
        assertFalse("season" in meta)
        assertFalse("episode" in meta)
    }

    @Test fun streamJobBodyStillCarriesTheUrl() {
        val request = OfficeCreateJobRequest(
            clientJobId = "c2",
            source = OfficeSourceDto("https://cdn.test/a.mkv", mapOf("User-Agent" to "x")),
            meta = episodeItem().toOfficeMeta(),
        )
        val source = encode(request).getValue("source").jsonObject
        assertEquals("https://cdn.test/a.mkv", source.getValue("url").jsonPrimitive.content)
        assertFalse("auto" in source)
    }

    @Test fun healthFeaturesAreParsed() {
        val health = parseOfficeHealth("""{"ok":true,"version":"1.3.0","gpuEncoder":"hevc_nvenc","features":["auto-source","small-preset","multi-connection"]}""")
        assertEquals(setOf(OfficeFeature.AUTO_SOURCE, OfficeFeature.SMALL_PRESET, OfficeFeature.MULTI_CONNECTION), health?.features?.toSet())
    }

    @Test fun olderHealthWithoutFeaturesReportsNone() {
        assertEquals(emptyList(), parseOfficeHealth("""{"ok":true,"version":"1.2","queue":{"queued":0,"active":0}}""")?.features)
        assertNull(parseOfficeHealth("<html>nope</html>"))
    }

    @Test fun officeAutoNeedsTheSettingAndReachableOfficeAndTheFeature() {
        val auto = setOf(OfficeFeature.AUTO_SOURCE)
        assertTrue(shouldUseOfficeAuto(settingEnabled = true, officeReachable = true, features = auto))
        assertFalse(shouldUseOfficeAuto(settingEnabled = false, officeReachable = true, features = auto))
        assertFalse(shouldUseOfficeAuto(settingEnabled = true, officeReachable = false, features = auto))
        assertFalse(shouldUseOfficeAuto(settingEnabled = true, officeReachable = true, features = setOf(OfficeFeature.SMALL_PRESET)))
        assertFalse(shouldUseOfficeAuto(settingEnabled = true, officeReachable = true, features = emptySet()))
    }

    @Test fun streamDownloadsGoThroughOfficeOnlyForWebLinksWhileActive() {
        assertTrue(shouldSendStreamDownloadToOffice(true, "https://deepbrid.test/dl/file.mkv"))
        assertTrue(shouldSendStreamDownloadToOffice(true, "http://10.0.0.2/file.mp4"))
        assertFalse(shouldSendStreamDownloadToOffice(false, "https://deepbrid.test/dl/file.mkv"))
        assertFalse(shouldSendStreamDownloadToOffice(true, "magnet:?xt=urn:btih:abc"))
        assertFalse(shouldSendStreamDownloadToOffice(true, null))
    }

    @Test fun searchingJobWithSourceLabelIsMergedAndUnknownStatesParse() {
        val json = """{"id":"j1","clientJobId":"c1","state":"searching","progress":0.0,"sourceLabel":"Deepbrid · Usenet · 1.38 GB","attempt":2,
            "meta":{"type":"series","parentMetaId":"tt1","videoId":"tt1:1:1","title":"Show"},"future":"field"}"""
        val job = OfficeRelay.json.decodeFromString(OfficeJobDto.serializer(), json)
        val merged = OfficeLink("c1", auto = true).mergedWith(job)
        assertEquals(OfficeJobState.SEARCHING, merged.state)
        assertEquals("Deepbrid · Usenet · 1.38 GB", merged.sourceLabel)
        assertEquals(2, merged.attempt)
        assertTrue(merged.auto)
        val later = merged.mergedWith(job.copy(state = "verifying-something-new", sourceLabel = null, attempt = null))
        assertEquals("verifying-something-new", later.state)
        assertEquals("Deepbrid · Usenet · 1.38 GB", later.sourceLabel)
        assertTrue(episodeItem(office = later).isAwaitingOffice)
    }

    @Test fun autoLinkSurvivesPersistence() {
        val original = episodeItem(office = OfficeLink("c1", auto = true, targetDeviceIds = listOf("ipad"), quality = OfficeQuality.HEVC_720P_SMALL, sourceLabel = "x"))
        val decoded = DownloadsCodec.decodePayload(DownloadsCodec.encodePayload(listOf(original))).items.single()
        assertEquals(original, decoded)
    }

    @Test fun officeErrorTextIsReadFromTheAnswer() {
        assertEquals("No downloadable source found", officeErrorMessage("""{"error":"No downloadable source found"}"""))
        assertEquals("bad", officeErrorMessage("""{"message":"bad"}"""))
        assertNull(officeErrorMessage("Internal Server Error"))
    }

    private val show = MetaDetails(
        id = "tt0903747", type = "series", name = "Breaking Bad",
        videos = listOf(
            MetaVideo(id = "tt0903747:1:1", title = "Pilot", season = 1, episode = 1),
            MetaVideo(id = "tt0903747:1:2", title = "Two", season = 1, episode = 2),
            MetaVideo(id = "tt0903747:1:3", title = "Three", season = 1, episode = 3),
            MetaVideo(id = "tt0903747:2:1", title = "S2", season = 2, episode = 1),
        ),
    )

    private fun plan(selected: Set<String>, singleTitle: Boolean = false) = BatchDownloadPlan(
        meta = show,
        availableSeasons = listOf(1, 2),
        episodesBySeason = show.videos.groupBy { it.season!! },
        selectedEpisodeKeys = selected,
        seasonsToSource = listOf(1, 2),
        isSingleTitle = singleTitle,
        officeAuto = true,
    )

    @Test fun officeAutoPlanQueuesSelectedEpisodesWithoutLoadingSources() {
        val plan = plan(setOf(batchEpisodeKey(2, 1), batchEpisodeKey(1, 3), batchEpisodeKey(1, 1)))
        val queued = planOfficeAutoQueue(plan, emptyList())
        assertEquals(listOf(1 to 1, 1 to 3, 2 to 1), queued.map { it.first to it.second.episode })
        assertTrue(plan.seasonPlans.isEmpty())
        val target = show.batchTargetFor(queued.first().second, queued.first().first)
        assertEquals("tt0903747:1:1", target.streamVideoId)
    }

    @Test fun officeAutoPlanSkipsEpisodesAlreadyHereButRetriesFailedOnes() {
        val downloading = episodeItem(season = 1, episode = 1, status = DownloadStatus.Downloading)
        val failed = episodeItem(season = 1, episode = 3, status = DownloadStatus.Failed).copy(id = "d2")
        val plan = plan(setOf(batchEpisodeKey(1, 1), batchEpisodeKey(1, 3)))
        val queued = planOfficeAutoQueue(plan, listOf(downloading, failed))
        assertEquals(listOf(3), queued.map { it.second.episode })
    }

    @Test fun officeAutoPlanForASingleTitleTakesIt() {
        val movie = MetaDetails(id = "tt0133093", type = "movie", name = "The Matrix")
        val video = MetaVideo(id = "tt0133093", title = "The Matrix")
        val plan = BatchDownloadPlan(
            meta = movie, availableSeasons = listOf(1), episodesBySeason = mapOf(1 to listOf(video)),
            seasonsToSource = listOf(1), isSingleTitle = true, officeAuto = true,
        )
        val queued = planOfficeAutoQueue(plan, emptyList())
        assertEquals(1, queued.size)
        val target = movie.batchTargetFor(queued.single().second, 1)
        assertNull(target.season)
        assertNull(target.episode)
        assertEquals("tt0133093", target.streamVideoId)
    }
}
