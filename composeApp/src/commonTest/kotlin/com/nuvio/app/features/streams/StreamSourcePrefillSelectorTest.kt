package com.nuvio.app.features.streams

import com.nuvio.app.features.downloads.DownloadPreferredResolution
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StreamSourcePrefillSelectorTest {
    private fun stream(name: String, size: Long? = null) = StreamItem(
        name = name,
        url = "https://example.test/${name.replace(' ', '-')}.mkv",
        addonName = "Test",
        addonId = "test",
        behaviorHints = StreamBehaviorHints(videoSize = size),
    )

    @Test fun `chooses smallest at or above preferred resolution`() {
        val streams = listOf(stream("2160p", 80_000_000), stream("1080p", 30_000_000), stream("720p", 15_000_000))
        assertEquals("1080p", StreamSourcePrefillSelector.selectForBatch(streams, DownloadPreferredResolution.P1080)?.stream?.name)
    }

    @Test fun `falls back to highest lower resolution`() {
        val streams = listOf(stream("720p", 30_000_000), stream("1080p", 60_000_000))
        assertEquals("1080p", StreamSourcePrefillSelector.selectForBatch(streams, DownloadPreferredResolution.P2160)?.stream?.name)
    }

    @Test fun `unknown resolution falls back to smallest stream`() {
        val streams = listOf(stream("WEB-DL", 35_000_000), stream("BluRay", 20_000_000))
        assertEquals("BluRay", StreamSourcePrefillSelector.selectForBatch(streams)?.stream?.name)
    }

    @Test fun `known size beats unknown size`() {
        val streams = listOf(stream("720p", null), stream("720p", 25_000_000))
        assertEquals(25_000_000L, StreamSourcePrefillSelector.selectForBatch(streams)?.sizeBytes)
    }

    @Test fun `skips a smaller torrent when debrid cannot resolve it`() {
        // No debrid is configured in tests, so the torrent has no way to become a download.
        val torrent = StreamItem(
            name = "1080p torrent",
            infoHash = "0123456789abcdef0123456789abcdef01234567",
            addonName = "Test",
            addonId = "addon:test",
            behaviorHints = StreamBehaviorHints(videoSize = 20_000_000),
        )
        val streams = listOf(torrent, stream("1080p direct", 40_000_000))
        assertEquals("1080p direct", StreamSourcePrefillSelector.selectForBatch(streams, DownloadPreferredResolution.P1080)?.stream?.name)
    }

    // Fork (firefountain): size limit and sizes stated only in the add-on's text.

    @Test fun `size limit steps down to a smaller resolution`() {
        val streams = listOf(stream("1080p WEB-DL", 1_100_000_000), stream("720p x265", 350_000_000))
        val result = StreamSourcePrefillSelector.selectForBatch(streams, DownloadPreferredResolution.P1080, 600_000_000)
        assertEquals("720p x265", result?.stream?.name)
        assertFalse(result!!.exceedsSizeLimit)
    }

    @Test fun `size limit keeps the preferred resolution when one fits`() {
        val streams = listOf(stream("1080p x265", 500_000_000), stream("720p x265", 300_000_000), stream("1080p WEB-DL", 1_200_000_000))
        val result = StreamSourcePrefillSelector.selectForBatch(streams, DownloadPreferredResolution.P1080, 600_000_000)
        assertEquals("1080p x265", result?.stream?.name)
    }

    @Test fun `nothing under the limit picks the smallest known size and says so`() {
        val streams = listOf(stream("1080p REMUX", 4_000_000_000), stream("1080p WEB-DL", 1_100_000_000), stream("720p", null))
        val result = StreamSourcePrefillSelector.selectForBatch(streams, DownloadPreferredResolution.P1080, 400_000_000)
        assertEquals("1080p WEB-DL", result?.stream?.name)
        assertTrue(result!!.exceedsSizeLimit)
    }

    @Test fun `no limit keeps the original choice`() {
        val streams = listOf(stream("1080p WEB-DL", 1_100_000_000), stream("720p x265", 350_000_000))
        val result = StreamSourcePrefillSelector.selectForBatch(streams, DownloadPreferredResolution.P1080, null)
        assertEquals("1080p WEB-DL", result?.stream?.name)
        assertFalse(result!!.exceedsSizeLimit)
    }

    private fun textStream(title: String) = StreamItem(
        name = "Torrentio",
        title = title,
        url = "https://example.test/file.mkv",
        addonName = "Test",
        addonId = "test",
    )

    @Test fun `reads the size from the add-on text`() {
        assertEquals(1_230_000_000L, StreamSourcePrefillSelector.sizeBytes(textStream("Show.S01E01.1080p.WEB\n👤 41 💾 1.23 GB ⚙️ TPB")))
        assertEquals(850_000_000L, StreamSourcePrefillSelector.sizeBytes(textStream("Show S01E01 720p x265 💾 850 MB")))
        assertEquals(1_610_612_736L, StreamSourcePrefillSelector.sizeBytes(textStream("1080p | 1,5 GiB")))
    }

    @Test fun `takes the file size before a pack size`() {
        assertEquals(400_000_000L, StreamSourcePrefillSelector.sizeBytes(textStream("S01E03 💾 400 MB / 12 GB")))
    }

    @Test fun `ignores bitrates and texts without a size`() {
        assertNull(StreamSourcePrefillSelector.sizeBytes(textStream("1080p 5.1 DDP 8 Mbps")))
        assertNull(StreamSourcePrefillSelector.sizeBytes(textStream("1080p 20 MB/s")))
        assertNull(StreamSourcePrefillSelector.sizeBytes(textStream("Show.S01E01.1080p.WEB.H264")))
    }

    @Test fun `size limit uses sizes read from text`() {
        val streams = listOf(textStream("1080p WEB-DL 💾 1.4 GB"), textStream("720p x265 💾 380 MB"))
        val result = StreamSourcePrefillSelector.selectForBatch(streams, DownloadPreferredResolution.P1080, 600_000_000)
        assertEquals(380_000_000L, result?.sizeBytes)
    }

    // Fork (firefountain): source reliability. Shapes follow Deepbrid's add-on: Usenet links carry no
    // seeder count, torrents relayed on demand show "👥 N".

    private fun usenet(name: String, size: Long) = StreamItem(
        name = name,
        title = "⚡Premium / WEB-DL · H.264",
        url = "https://www.example.test/stremio/play/${name.replace(' ', '-')}",
        addonName = "Deepbrid",
        addonId = "deepbrid",
        behaviorHints = StreamBehaviorHints(bingeGroup = "deepbrid-usenet-tt1-720p", videoSize = size),
    )

    private fun relayedTorrent(name: String, size: Long, seeders: Int) = StreamItem(
        name = name,
        title = "⚡Premium / H.264 / 👥$seeders",
        url = "https://seed-1.example.test/stream_magnet?token=${name.replace(' ', '-')}",
        addonName = "Deepbrid",
        addonId = "deepbrid",
        behaviorHints = StreamBehaviorHints(bingeGroup = "deepbrid-torrent-tt1-720p", videoSize = size),
    )

    @Test fun `a torrent with one seeder loses to an oversized usenet file`() {
        val streams = listOf(relayedTorrent("tiny", 253_000_000, seeders = 1), usenet("usenet", 651_000_000))
        val result = StreamSourcePrefillSelector.selectForBatch(streams, DownloadPreferredResolution.P720, 600_000_000)
        assertEquals("usenet", result?.stream?.name)
        assertTrue(result!!.exceedsSizeLimit)
    }

    @Test fun `a healthy torrent within the limit beats an oversized usenet file`() {
        val streams = listOf(usenet("usenet", 1_400_000_000), relayedTorrent("healthy", 500_000_000, seeders = 48))
        val result = StreamSourcePrefillSelector.selectForBatch(streams, DownloadPreferredResolution.P720, 600_000_000)
        assertEquals("healthy", result?.stream?.name)
        assertFalse(result!!.exceedsSizeLimit)
    }

    @Test fun `within the limit usenet beats a smaller torrent`() {
        val streams = listOf(relayedTorrent("torrent", 300_000_000, seeders = 50), usenet("usenet", 550_000_000))
        assertEquals("usenet", StreamSourcePrefillSelector.selectForBatch(streams, maxSizeBytes = 600_000_000)?.stream?.name)
    }

    @Test fun `without a limit usenet beats a smaller torrent`() {
        val streams = listOf(relayedTorrent("torrent 720p", 800_000_000, seeders = 50), usenet("usenet 720p", 900_000_000))
        assertEquals("usenet 720p", StreamSourcePrefillSelector.selectForBatch(streams, DownloadPreferredResolution.P720)?.stream?.name)
    }

    @Test fun `more seeders win among torrents`() {
        val streams = listOf(relayedTorrent("weak", 200_000_000, seeders = 4), relayedTorrent("healthy", 400_000_000, seeders = 30))
        assertEquals("healthy", StreamSourcePrefillSelector.selectForBatch(streams, maxSizeBytes = 600_000_000)?.stream?.name)
    }

    @Test fun `dead torrents are still used when nothing else exists`() {
        val streams = listOf(relayedTorrent("dead big", 500_000_000, seeders = 1), relayedTorrent("dead small", 250_000_000, seeders = 0))
        assertEquals("dead small", StreamSourcePrefillSelector.selectForBatch(streams, maxSizeBytes = 600_000_000)?.stream?.name)
    }

    @Test fun `a debrid cached marker outranks the seeder count`() {
        val cached = StreamItem(
            name = "[RD+] Torrentio 720p",
            title = "Show.S01E01.720p 👤 1 💾 450 MB",
            url = "https://example.test/resolve/realdebrid/abc",
            addonName = "Torrentio",
            addonId = "torrentio",
            behaviorHints = StreamBehaviorHints(bingeGroup = "torrentio|720p"),
        )
        assertEquals(StreamSourcePrefillSelector.SourceReliability.Held, StreamSourcePrefillSelector.reliability(cached))
        val streams = listOf(relayedTorrent("torrent", 300_000_000, seeders = 20), cached)
        assertEquals(cached.name, StreamSourcePrefillSelector.selectForBatch(streams, maxSizeBytes = 600_000_000)?.stream?.name)
    }

    @Test fun `reads seeder counts as add-ons write them`() {
        fun seeders(title: String) = StreamSourcePrefillSelector.seedersFromText(stream("x").copy(title = title))
        assertEquals(48, seeders("⚡Premium / H.264 / 600.2 MB · 👥48"))
        assertEquals(12, seeders("💾 1.2 GB 👤 12 ⚙️ ThePirateBay"))
        assertEquals(30, seeders("Seeders: 30"))
        assertNull(seeders("WEB-DL 720p 1.2 GB"))
    }
}
