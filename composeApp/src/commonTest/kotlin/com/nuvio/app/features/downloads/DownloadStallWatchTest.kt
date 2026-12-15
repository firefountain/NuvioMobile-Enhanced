package com.nuvio.app.features.downloads

import com.nuvio.app.features.downloads.DownloadStallWatch.Mark
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadStallWatchTest {
    private val minute = 60_000L

    @Test fun `no first byte for four minutes is a stall`() {
        val mark = Mark(startBytes = 0, bytes = 0, atMs = 0)
        assertFalse(DownloadStallWatch.isStalled(mark, 3 * minute))
        assertTrue(DownloadStallWatch.isStalled(mark, 4 * minute))
    }

    @Test fun `a resumed transfer counts bytes from where it resumed`() {
        val mark = Mark(startBytes = 400_000_000, bytes = 400_000_000, atMs = 0)
        assertTrue(DownloadStallWatch.isStalled(mark, 4 * minute))
    }

    @Test fun `a transfer that received bytes gets ten minutes`() {
        val mark = Mark(startBytes = 0, bytes = 5_000_000, atMs = 0)
        assertFalse(DownloadStallWatch.isStalled(mark, 9 * minute))
        assertTrue(DownloadStallWatch.isStalled(mark, 10 * minute))
    }
}
