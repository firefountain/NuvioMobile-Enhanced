package com.nuvio.app.features.downloads

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay

/**
 * Smoothed per-download speed for the UI. Fork (firefountain): uses [ThroughputEstimator] so speed
 * and ETA do not jump around, and ticks once a second so a stalled transfer stops showing its last
 * speed (it reports 0, which the row shows as "waiting for data").
 */
@Composable
internal fun rememberDownloadSpeeds(items: List<DownloadItem>): Map<String, Long> {
    val tracker = remember { DownloadSpeedTracker() }
    LaunchedEffect(items) {
        tracker.update(items)
    }
    val anyDownloading = items.any { it.status == DownloadStatus.Downloading }
    LaunchedEffect(anyDownloading) {
        while (anyDownloading) {
            delay(1_000L)
            tracker.tick(DownloadsClock.nowEpochMs())
        }
    }
    return tracker.speeds
}

private class DownloadSpeedTracker {
    private val estimators = mutableMapOf<String, ThroughputEstimator>()
    val speeds = mutableStateMapOf<String, Long>()

    fun update(items: List<DownloadItem>) {
        val downloading = items.filter { it.status == DownloadStatus.Downloading }
        downloading.forEach { item ->
            val estimator = estimators.getOrPut(item.id) { ThroughputEstimator() }
            publish(item.id, estimator.sample(item.downloadedBytes, item.updatedAtEpochMs))
        }
        val downloadingIds = downloading.mapTo(mutableSetOf()) { it.id }
        estimators.keys.retainAll(downloadingIds)
        speeds.keys.filterNot { it in downloadingIds }.forEach(speeds::remove)
    }

    fun tick(nowEpochMs: Long) {
        estimators.forEach { (id, estimator) -> publish(id, estimator.tick(nowEpochMs)) }
    }

    private fun publish(id: String, bytesPerSecond: Long?) {
        if (bytesPerSecond == null) speeds.remove(id) else if (speeds[id] != bytesPerSecond) speeds[id] = bytesPerSecond
    }
}
