package com.nuvio.app.features.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadQueuePolicyTest {
    private fun item(
        id: String,
        status: DownloadStatus = DownloadStatus.Queued,
        createdAt: Long = 0,
        show: String? = "show",
        episode: Int? = 1,
    ) = DownloadItem(
        id = id,
        contentType = if (episode == null) "movie" else "series",
        parentMetaId = show.orEmpty(),
        parentMetaType = if (episode == null) "movie" else "series",
        videoId = id,
        title = id,
        seasonNumber = episode?.let { 1 },
        episodeNumber = episode,
        streamTitle = "stream",
        providerName = "provider",
        sourceUrl = "https://example.test/video.mkv",
        fileName = "$id.mkv",
        status = status,
        createdAtEpochMs = createdAt,
        updatedAtEpochMs = createdAt,
    )

    @Test fun `network policy blocks starts`() {
        assertFalse(DownloadQueuePolicy(3, 2, 2, false).canStart("show", emptyList()))
    }

    @Test fun `queued items remain queued while network policy disallows downloads`() {
        val queued = listOf(item("first", createdAt = 1), item("second", createdAt = 2))
        assertEquals(null, DownloadQueuePolicy(3, 2, 2, false).nextToStart(queued))
        assertEquals(2, queued.count { it.status == DownloadStatus.Queued })
    }

    @Test fun `total limit blocks starts`() {
        val running = listOf(item("a", DownloadStatus.Downloading), item("b", DownloadStatus.Downloading, show = "other"))
        assertFalse(DownloadQueuePolicy(2, 3, 3, true).canStart("third", running))
    }

    @Test fun `per show limit blocks starts`() {
        assertFalse(DownloadQueuePolicy(4, 1, 3, true).canStart("show", listOf(item("a", DownloadStatus.Downloading))))
    }

    @Test fun `max shows blocks new show`() {
        assertFalse(DownloadQueuePolicy(4, 2, 1, true).canStart("other", listOf(item("a", DownloadStatus.Downloading))))
    }

    @Test fun `movie with null show key may start`() {
        assertTrue(DownloadQueuePolicy(1, 1, 1, true).canStart(null, emptyList()))
    }

    @Test fun `next queued is oldest eligible and skips blocked item`() {
        val items = listOf(
            item("blocked", createdAt = 1, show = "blocked"),
            item("newer", createdAt = 3, show = "active"),
            item("older", createdAt = 2, show = "active"),
            item("running", DownloadStatus.Downloading, show = "active"),
        )
        val policy = DownloadQueuePolicy(3, 2, 1, true)
        assertEquals("older", policy.nextToStart(items)?.id)
    }

    // Fork (firefountain): OFFICE wait-file downloads.
    private val waitUrl = "http://10.242.133.206:8792/p/tok/api/v1/jobs/j_01J00000000000000000000000/file?wait=1200"

    private fun officeItem(id: String, status: DownloadStatus = DownloadStatus.Queued, held: Boolean, state: String = OfficeJobState.TRANSCODING) =
        item(id, status).copy(
            sourceUrl = if (held) waitUrl else "",
            office = OfficeLink(clientJobId = id, jobId = "j_01J00000000000000000000000", state = state, waitUrl = if (held) waitUrl else null),
        )

    @Test fun `office job without a held request never starts`() {
        assertEquals(null, DownloadQueuePolicy(3, 2, 2, true).nextToStart(listOf(officeItem("a", held = false))))
    }

    @Test fun `held office request starts even when every slot is taken`() {
        val running = listOf(item("r1", DownloadStatus.Downloading), item("r2", DownloadStatus.Downloading))
        val held = officeItem("h", held = true)
        assertEquals("h", DownloadQueuePolicy(2, 2, 2, true).nextToStart(running + held)?.id)
    }

    @Test fun `held office requests do not take a slot while office works`() {
        val waiting = (1..4).map { officeItem("w$it", DownloadStatus.Downloading, held = true) }
        assertEquals("q", DownloadQueuePolicy(1, 1, 1, true).nextToStart(waiting + item("q"))?.id)
    }

    @Test fun `held office request still obeys the network policy`() {
        assertEquals(null, DownloadQueuePolicy(3, 2, 2, false).nextToStart(listOf(officeItem("h", held = true))))
    }

    @Test fun `wait file urls are recognised`() {
        assertEquals(waitUrl, officeWaitFileUrl("http://10.242.133.206:8792/p/tok/api/v1/", "j_01J00000000000000000000000"))
        assertTrue(isOfficeWaitFileUrl(waitUrl))
        assertFalse(isOfficeWaitFileUrl("http://10.242.133.206:8792/p/tok/files/j_01J00000000000000000000000/a.mp4"))
        assertFalse(isOfficeWaitFileUrl("https://example.test/video.mkv"))
    }
}
