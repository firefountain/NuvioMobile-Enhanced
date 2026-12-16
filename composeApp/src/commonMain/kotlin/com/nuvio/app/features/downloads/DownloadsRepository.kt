package com.nuvio.app.features.downloads

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.core.sync.AppForegroundMonitor
import com.nuvio.app.core.sync.AppVisibility
import com.nuvio.app.features.p2p.P2pSettingsRepository
import com.nuvio.app.features.p2p.buildP2pMagnetUri
import com.nuvio.app.features.player.SubtitleRequestExtras
import com.nuvio.app.features.player.addonSubtitleRequests
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.StreamSubtitle
import com.nuvio.app.core.logging.InAppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString

object DownloadsRepository {
    private val _uiState = MutableStateFlow(DownloadsUiState())
    val uiState: StateFlow<DownloadsUiState> = _uiState.asStateFlow()

    private val _hasUnseenCompleted = MutableStateFlow(false)
    val hasUnseenCompleted: StateFlow<Boolean> = _hasUnseenCompleted.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val activeHandles = mutableMapOf<String, DownloadsTaskHandle>()
    private var hasLoaded = false
    private var isObservingInputs = false
    private var nextDownloadOrdinal = 0L
    private val lastProgressPersistAt = mutableMapOf<String, Long>()

    fun ensureLoaded() {
        if (hasLoaded) return
        loadFromDisk()
        observeInputs()
    }

    /** Restarts queued downloads when limits or network transport allow them again. */
    private fun observeInputs() {
        if (isObservingInputs) return
        isObservingInputs = true
        OfficeRelay.start()
        DownloadStallWatch.start(scope) // Fork (firefountain)
        var lastAllowMobile: Boolean? = null
        combine(DownloadsSettingsRepository.concurrencyLimits, DownloadsSettingsRepository.allowMobileDataDownloads, DownloadNetworkGuard.transportState) { limits, allowMobile, _ ->
            Triple(limits, allowMobile, isDownloadNetworkAllowed())
        }
            .distinctUntilChanged()
            .onEach { (_, allowMobile, networkAllowed) ->
                if (!hasLoaded) return@onEach
                // Running transfers keep the network rule they started with, so restart them when it
                // changes. Where a restart loses progress (iOS), only do so when the rule gets stricter.
                val ruleChanged = lastAllowMobile != null && lastAllowMobile != allowMobile
                val becameWifiOnly = lastAllowMobile == true && !allowMobile
                lastAllowMobile = allowMobile
                if (!networkAllowed || becameWifiOnly || (ruleChanged && DownloadsPlatformDownloader.restartKeepsProgress)) {
                    val runningIds = _uiState.value.items
                        .filter { it.status == DownloadStatus.Downloading }
                        .mapTo(mutableSetOf()) { it.id }
                    setStatus(runningIds, DownloadStatus.Queued)
                }
                advanceDownloadQueue()
            }
            .launchIn(scope)
        AppForegroundMonitor.events()
            .onEach { visibility -> if (visibility == AppVisibility.Foreground && hasLoaded) advanceDownloadQueue() }
            .launchIn(scope)
    }

    fun onProfileChanged() {
        loadFromDisk()
        // Fork (firefountain): selecting a profile at launch loads downloads before ensureLoaded()
        // runs, which then returned early and never started the network/foreground observers.
        observeInputs()
        OfficeRelay.onProfileChanged()
    }

    fun markCompletedSeen() {
        _hasUnseenCompleted.value = false
    }

    /**
     * Resets in-memory state on sign-out. Must not write storage: by the time this runs the
     * active profile has already been reset, so a write would land on another profile's key.
     * Unfinished records for every profile are removed by the platform storage wipe.
     */
    fun clearLocalState() {
        DownloadStallWatch.reset() // Fork (firefountain)
        activeHandles.values.forEach(DownloadsTaskHandle::cancel)
        activeHandles.clear()
        lastProgressPersistAt.clear()
        hasLoaded = false
        _hasUnseenCompleted.value = false
        OfflineMetadataRepository.clear()
        _uiState.value = DownloadsUiState()
        notifyLiveStatusPlatform()
    }

    fun getOfflineMetadata(showId: String): StoredOfflineMeta? {
        ensureLoaded()
        return OfflineMetadataRepository[showId]
    }

    fun findPlayableDownloadByVideoId(videoId: String?): DownloadItem? {
        ensureLoaded()
        val normalizedVideoId = videoId?.trim().orEmpty()
        if (normalizedVideoId.isBlank()) return null
        return _uiState.value.items.firstOrNull { item ->
            item.videoId == normalizedVideoId && item.hasPlayableLocalFile()
        }
    }

    fun findPlayableDownload(
        parentMetaId: String,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
        videoId: String? = null,
    ): DownloadItem? {
        ensureLoaded()
        val items = _uiState.value.items
        val normalizedParentMetaId = parentMetaId.trim()

        findPlayableDownloadByVideoId(videoId)?.let { return it }

        return if (seasonNumber != null && episodeNumber != null) {
            items.firstOrNull { item ->
                item.parentMetaId == normalizedParentMetaId &&
                    item.seasonNumber == seasonNumber &&
                    item.episodeNumber == episodeNumber &&
                    item.hasPlayableLocalFile()
            }
        } else {
            items.firstOrNull { item ->
                item.parentMetaId == normalizedParentMetaId &&
                    item.seasonNumber == null &&
                    item.episodeNumber == null &&
                    item.hasPlayableLocalFile()
            }
        }
    }

    fun playableLocalFileUri(item: DownloadItem): String? {
        ensureLoaded()
        if (item.status != DownloadStatus.Completed) return null
        val resolvedUri = DownloadsPlatformDownloader.resolveLocalFileUri(
            localFileUri = item.localFileUri,
            destinationFileName = item.fileName,
        ) ?: return null

        if (resolvedUri != item.localFileUri) {
            mutateItem(item.id) { current ->
                if (current.fileName == item.fileName) {
                    current.copy(
                        localFileUri = resolvedUri,
                        updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                    )
                } else {
                    current
                }
            }
        }

        return resolvedUri
    }

    fun enqueueFromStream(
        contentType: String,
        videoId: String,
        parentMetaId: String,
        parentMetaType: String,
        title: String,
        logo: String?,
        poster: String?,
        background: String?,
        seasonNumber: Int?,
        episodeNumber: Int?,
        episodeTitle: String?,
        episodeThumbnail: String?,
        stream: StreamItem,
        episodeOverview: String? = null,
        showMeta: MetaDetails? = null,
        // Fork (firefountain): let OFFICE download and shrink the file first.
        viaOffice: Boolean = false,
        /** With [viaOffice]: devices that should get the file; empty = every device of the profile. */
        officeTargetDeviceIds: List<String> = emptyList(),
        /** With [viaOffice]: OFFICE output preset; null = its standard one. */
        officeQuality: String? = null,
    ): DownloadEnqueueResult {
        ensureLoaded()

        val directUrl = stream.playableDirectUrl
            ?.trim()
            ?.takeIf { it.isNotBlank() }
        val torrentSource = if (directUrl == null) {
            val infoHash = stream.p2pInfoHash ?: return DownloadEnqueueResult.MissingUrl
            if (!P2pSettingsRepository.isVisible) {
                return DownloadEnqueueResult.UnsupportedFormat
            }
            P2pSettingsRepository.ensureLoaded()
            if (!P2pSettingsRepository.uiState.value.p2pEnabled) {
                return DownloadEnqueueResult.P2pDisabled
            }
            DownloadTorrentSource(
                infoHash = infoHash,
                fileIdx = stream.p2pFileIdx,
                filename = stream.behaviorHints.filename,
                trackers = stream.p2pTrackers,
            )
        } else {
            null
        }
        val sourceUrl = directUrl
            ?: torrentSource?.let { buildP2pMagnetUri(it.infoHash, it.trackers) }
            ?: return DownloadEnqueueResult.MissingUrl

        // A ClearKey file would be stored encrypted, with no keys to play it back.
        if ((torrentSource == null && !sourceUrl.isSupportedDownloadUrl()) || stream.behaviorHints.clearKeys != null) {
            return DownloadEnqueueResult.UnsupportedFormat
        }

        val now = DownloadsClock.nowEpochMs()
        val logicalKey = buildLogicalKey(
            parentMetaId = parentMetaId,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
        )

        updateOfflineMetadata(
            meta = showMeta,
            parentMetaId = parentMetaId,
            parentMetaType = parentMetaType,
            title = title,
            logo = logo,
            poster = poster,
            background = background,
            videoId = videoId,
            episodeTitle = episodeTitle,
            episodeThumbnail = episodeThumbnail,
            episodeOverview = episodeOverview,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
        )
        val resolvedEpisodeThumbnail = episodeThumbnail ?: showMeta?.videos
            ?.firstOrNull { it.season == seasonNumber && it.episode == episodeNumber }
            ?.thumbnail

        val sendOnlyToOtherDevices = viaOffice && officeTargetDeviceIds.isNotEmpty() &&
            OfficeRelay.thisDeviceId() !in officeTargetDeviceIds
        // Sending to other devices must never touch this device's own copy.
        val replacement = if (sendOnlyToOtherDevices) null else replaceExistingDownload(logicalKey)
        val replacedExisting = replacement != null
        val currentItems = _uiState.value.items.toMutableList()
        replacement?.let { currentItems.removeAll { item -> item.id == it.id } }
        val downloadId = nextDownloadId(now)
        val fileName = buildFileName(
            title = title,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            episodeTitle = episodeTitle,
            fallbackTitle = stream.streamLabel,
            sourceUrl = sourceUrl,
            sourceFileName = stream.behaviorHints.filename,
            downloadId = downloadId,
        )

        val queuedItem = DownloadItem(
            id = downloadId,
            contentType = contentType,
            parentMetaId = parentMetaId,
            parentMetaType = parentMetaType,
            videoId = videoId,
            title = title,
            logo = logo,
            poster = poster,
            background = background,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            episodeTitle = episodeTitle,
            episodeThumbnail = resolvedEpisodeThumbnail,
            streamTitle = stream.streamLabel,
            streamSubtitle = stream.streamSubtitle,
            providerName = stream.addonName,
            providerAddonId = stream.addonId,
            bingeGroup = stream.behaviorHints.bingeGroup?.trim()?.takeIf { it.isNotEmpty() },
            sourceUrl = sourceUrl,
            sourceHeaders = sanitizeRequestHeaders(stream.behaviorHints.proxyHeaders?.request),
            sourceResponseHeaders = sanitizeResponseHeaders(stream.behaviorHints.proxyHeaders?.response),
            torrentSource = torrentSource,
            subtitleRequests = addonSubtitleRequests(
                type = contentType,
                videoId = videoId,
                extras = SubtitleRequestExtras.from(stream.behaviorHints, sourceUrl),
            ),
            sourceSubtitles = stream.externalSubtitles,
            localFileUri = null,
            fileName = fileName,
            status = DownloadStatus.Queued,
            downloadedBytes = 0L,
            totalBytes = null,
            errorMessage = null,
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
        ).let { item ->
            if (viaOffice) {
                item.copy(
                    office = OfficeLink(clientJobId = newOfficeClientJobId(), targetDeviceIds = officeTargetDeviceIds, quality = officeQuality),
                    transfer = item.transfer.copy(phase = DownloadPhase.OnOffice.name),
                )
            } else {
                item
            }
        }
        if (sendOnlyToOtherDevices) {
            // Only other devices get it: hand it to OFFICE without a download on this device.
            OfficeRelay.submitForOtherDevices(queuedItem, officeTargetDeviceIds) { error ->
                scope.launch {
                    com.nuvio.app.core.ui.NuvioToastController.show(
                        error ?: runBlocking { getString(Res.string.downloads_fork_sent_to_office) },
                    )
                }
            }
            return DownloadEnqueueResult.Queued
        }
        currentItems.add(0, queuedItem)
        publish(currentItems)
        persist()
        advanceDownloadQueue()
        if (viaOffice) OfficeRelay.syncSoon()
        val item = _uiState.value.items.firstOrNull { it.id == downloadId } ?: queuedItem

        return if (item.status == DownloadStatus.Queued) {
            DownloadEnqueueResult.Queued
        } else if (replacedExisting) {
            DownloadEnqueueResult.Replaced
        } else {
            DownloadEnqueueResult.Started
        }
    }

    private fun updateOfflineMetadata(
        meta: MetaDetails?, parentMetaId: String, parentMetaType: String, title: String,
        logo: String?, poster: String?, background: String?, videoId: String, episodeTitle: String?,
        episodeThumbnail: String?, episodeOverview: String?, seasonNumber: Int?, episodeNumber: Int?,
    ) {
        if (meta != null) {
            OfflineMetadataRepository.merge(meta)
        } else {
            OfflineMetadataRepository.recordBasic(
                showId = parentMetaId, type = parentMetaType, title = title, logo = logo,
                poster = poster, background = background,
                episode = if (seasonNumber != null && episodeNumber != null) StoredDownloadedVideoMeta(
                    id = videoId, title = episodeTitle.orEmpty(), thumbnail = episodeThumbnail,
                    season = seasonNumber, episode = episodeNumber, overview = episodeOverview,
                ) else null,
            )
        }
    }

    private fun replaceExistingDownload(logicalKey: String): DownloadItem? {
        val existing = _uiState.value.items.firstOrNull { it.logicalContentKey == logicalKey } ?: return null
        dropHandle(existing.id)?.cancel()
        DownloadsPlatformDownloader.removeFile(playableLocalFileUri(existing) ?: existing.localFileUri)
        DownloadsPlatformDownloader.removePartialFile(existing.fileName)
        return existing
    }

    /** Starts queued downloads until the concurrency limits or network policy stop it. */
    fun advanceDownloadQueue() {
        ensureLoaded()
        val policy = DownloadQueuePolicy.current()
        val items = _uiState.value.items.toMutableList()
        val started = mutableListOf<DownloadItem>()
        while (true) {
            val next = policy.nextToStart(items) ?: break
            val replacement = next.copy(status = DownloadStatus.Downloading, updatedAtEpochMs = DownloadsClock.nowEpochMs(), errorMessage = null)
            val index = items.indexOfFirst { it.id == next.id }
            if (index < 0) break
            items[index] = replacement
            started += replacement
        }
        if (started.isNotEmpty()) {
            publish(items)
            persist()
            started.forEach(::startDownload)
        }
    }

    fun pauseDownload(downloadId: String) {
        pauseDownloads(listOf(downloadId))
    }

    fun pauseActiveDownloads() {
        pauseActiveDownloadsMatching { true }
    }

    /** Pauses the download if it is running or queued; otherwise resumes or retries it. */
    fun togglePause(downloadId: String) {
        ensureLoaded()
        val item = _uiState.value.items.firstOrNull { it.id == downloadId } ?: return
        if (item.isActive) pauseDownload(downloadId) else resumeDownload(downloadId)
    }

    /** Pauses every active episode of [showId], or resumes them all when none is active. */
    fun toggleShowPause(showId: String) {
        val isAnyActive = _uiState.value.items.any { it.parentMetaId == showId && it.isActive }
        if (isAnyActive) pauseActiveDownloadsMatching { it.parentMetaId == showId } else resumeOrRetrySeriesDownloads(showId)
    }

    /** Pauses every matching active item in one update before advancing the queue. */
    private fun pauseActiveDownloadsMatching(predicate: (DownloadItem) -> Boolean) {
        ensureLoaded()
        val current = _uiState.value.items
        val targets = current.filter { it.isActive && predicate(it) }
        if (targets.isEmpty()) return
        val ids = targets.mapTo(mutableSetOf()) { it.id }
        setStatus(ids, DownloadStatus.Paused)
        advanceDownloadQueue()
    }

    private fun setStatus(ids: Set<String>, status: DownloadStatus) {
        if (ids.isEmpty()) return
        val current = _uiState.value.items
        ids.forEach { dropHandle(it)?.cancel() }
        val now = DownloadsClock.nowEpochMs()
        publish(current.map { item ->
            if (item.id in ids) item.copy(status = status, updatedAtEpochMs = now, errorMessage = null) else item
        })
        persist()
    }

    /** Resumes paused episodes of [seriesId] and retries its failed ones. */
    private fun resumeOrRetrySeriesDownloads(seriesId: String) {
        ensureLoaded()
        _uiState.value.items
            .filter { it.parentMetaId == seriesId && it.isResumable }
            .map { it.id }
            .let(::resumeDownloads)
    }

    /** Resumes every paused download and retries every failed one. */
    fun resumeOrRetryAllDownloads() {
        ensureLoaded()
        _uiState.value.items
            .filter { it.isResumable }
            .map { it.id }
            .let(::resumeDownloads)
    }

    fun resumePausedDownloads() {
        ensureLoaded()
        _uiState.value.items
            .filter { it.status == DownloadStatus.Paused }
            .map { it.id }
            .forEach(::resumeDownload)
    }

    fun resumeDownload(downloadId: String) {
        resumeDownloads(listOf(downloadId))
    }

    /** Requeues paused and failed downloads; the queue starts items in persisted creation order. */
    fun resumeDownloads(ids: Collection<String>) {
        ensureLoaded()
        val current = _uiState.value.items
        val itemsById = current.associateBy { it.id }
        val toResume = ids.distinct().mapNotNull { itemsById[it] }.filter { it.isResumable }
        if (toResume.isEmpty()) return

        val now = DownloadsClock.nowEpochMs()
        val resetById = toResume.associate { item ->
            val reset = item.copy(
                status = DownloadStatus.Queued,
                errorMessage = null,
                localFileUri = null,
                updatedAtEpochMs = now,
                transfer = item.transfer.copy(
                    phase = DownloadPhase.Queued.name,
                    retryAttempt = 0,
                    nextRetryAtEpochMs = null,
                    lastError = null,
                ),
                office = item.office?.let { link ->
                    when {
                        link.state == OfficeJobState.READY -> link
                        // OFFICE gave up (or never got it): send it again as a new job.
                        link.state == OfficeJobState.FAILED || link.jobId == null ->
                            // Fork (firefountain): keep who it is for and how OFFICE should find/make it.
                            OfficeLink(
                                clientJobId = newOfficeClientJobId(),
                                targetDeviceIds = link.targetDeviceIds,
                                auto = link.auto,
                                quality = link.quality,
                            )
                        else -> link
                    }
                },
            )
            item.id to reset
        }

        publish(current.map { resetById[it.id] ?: it })
        persist()
        advanceDownloadQueue()
    }

    fun pauseDownloads(downloadIds: Collection<String>) {
        pauseActiveDownloadsMatching { it.id in downloadIds }
    }

    internal fun reattachBackgroundDownload(downloadId: String) {
        if (!hasLoaded) return
        val item = _uiState.value.items.firstOrNull { it.id == downloadId } ?: return
        dropHandle(downloadId)?.cancel()
        val restored = DownloadsPlatformDownloader.restoreItem(item)
        replaceItem(restored)
        persist()
        if (restored.status == DownloadStatus.Downloading) startDownload(restored)
    }

    fun cancelDownload(downloadId: String) {
        cancelDownloads(listOf(downloadId))
    }

    fun cancelDownloads(downloadIds: Collection<String>) {
        ensureLoaded()
        val ids = downloadIds.toSet()
        val current = _uiState.value.items
        val targets = current.filter { it.id in ids }
        if (targets.isEmpty()) return
        targets.forEach { item ->
            if (item.office != null) OfficeRelay.onItemRemoved(item)
            dropHandle(item.id)?.cancel()
            val uri = DownloadsPlatformDownloader.resolveLocalFileUri(item.localFileUri, item.fileName) ?: item.localFileUri
            DownloadsPlatformDownloader.removeFile(uri)
            DownloadsPlatformDownloader.removePartialFile(item.fileName)
        }
        val remainingItems = current.filterNot { it.id in ids }
        targets.map { it.parentMetaId }.distinct().forEach { parentId ->
            if (remainingItems.none { it.parentMetaId == parentId }) OfflineMetadataRepository.remove(parentId)
        }
        val wasDownloading = targets.any { it.status == DownloadStatus.Downloading }
        publish(remainingItems)
        persist()
        if (wasDownloading) {
            advanceDownloadQueue()
        }
    }

    private fun loadFromDisk() {
        OfflineMetadataRepository.reload()
        _hasUnseenCompleted.value = false
        hasLoaded = true
        val payload = DownloadsStorage.loadPayload().orEmpty().trim()
        if (payload.isEmpty()) {
            OfflineMetadataRepository.ensureLoaded()
            _uiState.value = DownloadsUiState()
            OfflineMetadataRepository.setDownloads(emptyList())
            notifyLiveStatusPlatform()
            return
        }

        val decoded = DownloadsCodec.decodePayload(payload)
        OfflineMetadataRepository.migrateLegacy(decoded.showMetadata)

        var shouldPersistNormalized = false
        val normalized = decoded.items
            .map { item ->
                val statusNormalized = DownloadsPlatformDownloader.restoreItem(item)

                val localUriNormalized = normalizeCompletedLocalFileUri(statusNormalized)
                if (localUriNormalized != item) {
                    shouldPersistNormalized = true
                }
                localUriNormalized
            }

        val restorePolicy = DownloadQueuePolicy.current()
        val keptDownloading = mutableListOf<DownloadItem>()

        val queuedNormalized = normalized.map { item ->
            if (item.status == DownloadStatus.Downloading) {
                if (restorePolicy.canStart(item.showKey, keptDownloading)) {
                    keptDownloading += item
                    item
                } else {
                    shouldPersistNormalized = true
                    DownloadsPlatformDownloader.pauseRestoredItem(item)
                    item.copy(status = DownloadStatus.Queued)
                }
            } else {
                item
            }
        }

        _uiState.value = DownloadsUiState(queuedNormalized)
        OfflineMetadataRepository.setDownloads(queuedNormalized)
        notifyLiveStatusPlatform()
        if (shouldPersistNormalized) {
            persist()
        }
        queuedNormalized
            .filter { it.status == DownloadStatus.Downloading && it.id !in activeHandles }
            .forEach(::startDownload)
        advanceDownloadQueue()
    }

    private fun startDownload(item: DownloadItem) {
        val request = DownloadPlatformRequest(item)
        DownloadStallWatch.started(item.id, item.downloadedBytes) // Fork (firefountain)

        val handle = DownloadsPlatformDownloader.start(
            request = request,
            onProgress = { downloadedBytes, totalBytes ->
                scope.launch {
                    DownloadStallWatch.progressed(item.id, downloadedBytes) // Fork (firefountain)
                    mutateItem(item.id) { current ->
                        if (current.status != DownloadStatus.Downloading) {
                            current
                        } else {
                            current.copy(
                                downloadedBytes = downloadedBytes.coerceAtLeast(0L),
                                totalBytes = totalBytes?.takeIf { it > 0L },
                                updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                                errorMessage = null,
                            )
                        }
                    }
                }
            },
            onSuccess = { localFileUri, totalBytes ->
                scope.launch {
                    dropHandle(item.id)
                    mutateItem(item.id) { current ->
                        if (current.status != DownloadStatus.Downloading) return@mutateItem current
                        current.copy(
                            status = DownloadStatus.Completed,
                            localFileUri = localFileUri,
                            downloadedBytes = if (totalBytes != null && totalBytes > 0L) {
                                totalBytes
                            } else {
                                current.downloadedBytes
                            },
                            totalBytes = totalBytes?.takeIf { it > 0L } ?: current.totalBytes,
                            errorMessage = null,
                            updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                            transfer = current.transfer.copy(
                                phase = DownloadPhase.Completed.name,
                                nextRetryAtEpochMs = null,
                                lastError = null,
                            ),
                        )
                    }
                    _uiState.value.items.firstOrNull { it.id == item.id }?.let(::prepareOfficeSubtitles) // Fork (firefountain)
                    advanceDownloadQueue()
                }
            },
            onFailure = { message ->
                scope.launch {
                    dropHandle(item.id)
                    mutateItem(item.id) { current ->
                        if (current.status != DownloadStatus.Downloading) {
                            current
                        } else {
                            val error = message.ifBlank { runBlocking { getString(Res.string.download_failed) } }
                            current.copy(
                                status = DownloadStatus.Failed,
                                errorMessage = error,
                                updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                                transfer = current.transfer.copy(
                                    phase = DownloadPhase.Failed.name,
                                    nextRetryAtEpochMs = null,
                                    lastError = error,
                                ),
                            )
                        }
                    }
                    advanceDownloadQueue()
                }
            },
            onPaused = {
                scope.launch {
                    dropHandle(item.id)
                    mutateItem(item.id) { current ->
                        if (current.status != DownloadStatus.Downloading) return@mutateItem current
                        current.copy(status = DownloadStatus.Paused, errorMessage = null)
                    }
                    advanceDownloadQueue()
                }
            },
            onQueued = {
                scope.launch {
                    dropHandle(item.id)
                    mutateItem(item.id) { current ->
                        if (current.status == DownloadStatus.Downloading) current.copy(status = DownloadStatus.Queued, errorMessage = null) else current
                    }
                }
            },
        )

        activeHandles[item.id] = handle
    }

    private fun mutateItem(downloadId: String, transform: (DownloadItem) -> DownloadItem) {
        var changed = false
        val updated = _uiState.value.items.map { item ->
            if (item.id == downloadId) {
                changed = true
                transform(item)
            } else {
                item
            }
        }

        if (changed) {
            publish(updated)
            val item = updated.firstOrNull { it.id == downloadId }
            if (item == null || item.status != DownloadStatus.Downloading || shouldPersistProgress(item)) persist()
        }
    }

    /**
     * Fork (firefountain): stops a download that [DownloadStallWatch] found receiving nothing and
     * marks it failed with [message], freeing its slot. Updates only the message when it already failed.
     */
    internal fun abandonStalledDownload(downloadId: String, message: String) {
        val item = _uiState.value.items.firstOrNull { it.id == downloadId } ?: return
        if (item.status != DownloadStatus.Downloading && item.status != DownloadStatus.Failed) return
        if (item.status == DownloadStatus.Downloading) dropHandle(downloadId)?.cancel()
        mutateItem(downloadId) { current ->
            current.copy(
                status = DownloadStatus.Failed,
                errorMessage = message,
                updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                transfer = current.transfer.copy(phase = DownloadPhase.Failed.name, nextRetryAtEpochMs = null, lastError = message),
            )
        }
        persist()
        advanceDownloadQueue()
    }

    // ------------------------------------------------------------------ Fork (firefountain): OFFICE

    internal fun updateOfficeItems(transform: (DownloadItem) -> DownloadItem) {
        if (!hasLoaded) return
        val current = _uiState.value.items
        val updated = current.map { if (it.office != null) transform(it) else it }
        if (updated != current) {
            publish(updated)
            persist()
        }
    }

    internal fun applyOfficeFailure(downloadId: String, message: String) {
        mutateItem(downloadId) { item ->
            item.copy(
                status = DownloadStatus.Failed,
                errorMessage = message,
                updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                office = item.office?.copy(state = OfficeJobState.FAILED, message = message),
                transfer = item.transfer.copy(phase = DownloadPhase.Failed.name, lastError = message),
            )
        }
        persist()
    }

    internal fun markOfficeDelivered(downloadId: String) {
        mutateItem(downloadId) { it.copy(office = it.office?.copy(delivered = true)) }
        persist()
    }

    /**
     * Applies OFFICE's view of a job to this profile's downloads: progress while OFFICE works, then
     * a normal (resumable, background) download of the shrunk file once it is ready. Jobs queued from
     * another device of the same profile are added here when [createIfMissing].
     */
    internal fun applyOfficeJob(job: OfficeJobDto, endpoint: OfficeEndpoint, createIfMissing: Boolean) {
        if (!hasLoaded) return
        val items = _uiState.value.items
        val existing = items.firstOrNull { item ->
            val link = item.office ?: return@firstOrNull false
            link.jobId == job.id || (job.clientJobId != null && link.clientJobId == job.clientJobId)
        }
        if (existing == null) {
            if (!createIfMissing || job.state == OfficeJobState.CANCELLED || job.state == OfficeJobState.FAILED) return
            val key = buildLogicalKey(job.meta.parentMetaId, job.meta.season, job.meta.episode)
            if (items.any { it.logicalContentKey == key && it.status == DownloadStatus.Completed }) return
            addOfficeItem(job)
            return
        }
        if (existing.status == DownloadStatus.Completed) {
            // Fork (firefountain): a wait-file download can finish before this poll saw "ready".
            if (existing.office?.waitUrl != null && job.state == OfficeJobState.READY && existing.office.state != OfficeJobState.READY) {
                val subtitles = job.file?.subtitles.orEmpty().map { StreamSubtitle(it.url, it.language.orEmpty(), it.name) }
                mutateItem(existing.id) { it.copy(office = it.office?.mergedWith(job), sourceSubtitles = subtitles) }
                persist()
                _uiState.value.items.firstOrNull { it.id == existing.id }?.let(::prepareOfficeSubtitles)
                return
            }
            if (existing.office?.jobId != job.id) {
                mutateItem(existing.id) { it.copy(office = it.office?.copy(jobId = job.id)) }
                persist()
            }
            return
        }
        when (job.state) {
            OfficeJobState.CANCELLED -> {
                InAppLogger.info("Downloads/OFFICE", "${existing.id}: cancelled on OFFICE")
                val remaining = items.filterNot { it.id == existing.id }
                publish(remaining)
                persist()
            }
            OfficeJobState.FAILED -> applyOfficeFailure(existing.id, "OFFICE: ${job.message ?: "processing failed"}")
            OfficeJobState.READY -> {
                val file = job.file ?: return
                if (existing.office?.state == OfficeJobState.READY) return
                // Fork (firefountain): already fetching through the held wait-file request; keep it.
                if (existing.isOfficeWait && existing.status != DownloadStatus.Failed) {
                    mutateItem(existing.id) { item ->
                        item.copy(
                            office = item.office?.mergedWith(job),
                            totalBytes = file.size ?: item.totalBytes,
                            sourceSubtitles = file.subtitles.map { StreamSubtitle(it.url, it.language.orEmpty(), it.name) },
                            streamTitle = if (item.streamTitle.startsWith("OFFICE")) item.streamTitle else "OFFICE • ${item.streamTitle}",
                        )
                    }
                    persist()
                    return
                }
                mutateItem(existing.id) { item ->
                    item.copy(
                        status = if (item.status == DownloadStatus.Paused) DownloadStatus.Paused else DownloadStatus.Queued,
                        sourceUrl = file.url,
                        sourceHeaders = emptyMap(),
                        sourceResponseHeaders = emptyMap(),
                        subtitleRequests = emptyList(),
                        sourceSubtitles = file.subtitles.map { StreamSubtitle(it.url, it.language.orEmpty(), it.name) },
                        fileName = item.fileName.substringBeforeLast('.') + ".mp4",
                        streamTitle = "OFFICE • ${item.streamTitle}",
                        totalBytes = file.size ?: item.totalBytes,
                        downloadedBytes = 0L,
                        errorMessage = null,
                        updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                        office = item.office?.mergedWith(job),
                        transfer = item.transfer.copy(phase = DownloadPhase.Queued.name, restartReason = null, lastError = null),
                    )
                }
                persist()
                InAppLogger.info("Downloads/OFFICE", "${existing.id}: ready on OFFICE, downloading to this device")
                advanceDownloadQueue()
            }
            else -> {
                // Fork (firefountain): OFFICE v1.4 can hold the file request until it is done. Hand it
                // to the system's background downloads now, while the app is open, and let iOS wait.
                val waitUrl = officeWaitFileUrl(endpoint.api, job.id)
                // Also when a held request gave up and OFFICE is now reached another way (home Wi-Fi <-> ZeroTier).
                val rearm = existing.office?.waitUrl == null ||
                    (existing.isOfficeWait && existing.status == DownloadStatus.Failed && existing.office.waitUrl != waitUrl)
                if (rearm && OfficeFeature.WAIT_FILE in OfficeRelay.features.value &&
                    existing.status != DownloadStatus.Paused
                ) {
                    mutateItem(existing.id) { item ->
                        item.copy(
                            office = item.office?.mergedWith(job)?.copy(waitUrl = waitUrl),
                            sourceUrl = waitUrl,
                            sourceHeaders = emptyMap(),
                            sourceResponseHeaders = emptyMap(),
                            subtitleRequests = emptyList(),
                            sourceSubtitles = emptyList(),
                            fileName = item.fileName.substringBeforeLast('.') + ".mp4",
                            downloadedBytes = 0L,
                            status = if (item.status == DownloadStatus.Downloading) item.status else DownloadStatus.Queued,
                            errorMessage = null,
                            transfer = item.transfer.copy(phase = DownloadPhase.OnOffice.name),
                        )
                    }
                    persist()
                    InAppLogger.info("Downloads/OFFICE", "${existing.id}: handed to iOS to wait for OFFICE (${job.id})")
                    advanceDownloadQueue()
                    return
                }
                val merged = existing.office?.mergedWith(job)
                // Fork (firefountain): a held request that gave up (e.g. away from home) asks again.
                val retryWait = existing.isOfficeWait && existing.status == DownloadStatus.Failed
                if (merged != existing.office || retryWait) {
                    mutateItem(existing.id) { item ->
                        item.copy(
                            office = merged,
                            status = if (item.status == DownloadStatus.Failed) DownloadStatus.Queued else item.status,
                            errorMessage = null,
                            transfer = item.transfer.copy(phase = DownloadPhase.OnOffice.name),
                        )
                    }
                    persist()
                    if (retryWait) advanceDownloadQueue()
                }
            }
        }
    }

    /**
     * Fork (firefountain): "Download through OFFICE". Adds the download right away, waiting on
     * OFFICE, which finds the source itself; nothing is loaded in the app. Returns false when the
     * episode (or movie) is already downloading or downloaded here.
     */
    fun enqueueOfficeAuto(
        contentType: String,
        videoId: String,
        parentMetaId: String,
        parentMetaType: String,
        title: String,
        logo: String?,
        poster: String?,
        background: String?,
        seasonNumber: Int?,
        episodeNumber: Int?,
        episodeTitle: String?,
        episodeThumbnail: String?,
        episodeOverview: String? = null,
        showMeta: MetaDetails? = null,
    ): Boolean {
        ensureLoaded()
        val logicalKey = buildLogicalKey(parentMetaId, seasonNumber, episodeNumber)
        val existing = _uiState.value.items.firstOrNull { it.logicalContentKey == logicalKey }
        if (existing != null && existing.status != DownloadStatus.Failed) return false
        updateOfflineMetadata(
            meta = showMeta, parentMetaId = parentMetaId, parentMetaType = parentMetaType, title = title,
            logo = logo, poster = poster, background = background, videoId = videoId,
            episodeTitle = episodeTitle, episodeThumbnail = episodeThumbnail, episodeOverview = episodeOverview,
            seasonNumber = seasonNumber, episodeNumber = episodeNumber,
        )
        val resolvedEpisodeThumbnail = episodeThumbnail ?: showMeta?.videos
            ?.firstOrNull { it.season == seasonNumber && it.episode == episodeNumber }
            ?.thumbnail
        val current = _uiState.value.items.toMutableList()
        existing?.let { failed ->
            replaceExistingDownload(logicalKey)
            current.removeAll { it.id == failed.id }
        }
        val now = DownloadsClock.nowEpochMs()
        val downloadId = nextDownloadId(now)
        val item = DownloadItem(
            id = downloadId,
            contentType = contentType,
            parentMetaId = parentMetaId,
            parentMetaType = parentMetaType,
            videoId = videoId,
            title = title,
            logo = logo,
            poster = poster,
            background = background,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            episodeTitle = episodeTitle,
            episodeThumbnail = resolvedEpisodeThumbnail,
            streamTitle = "OFFICE 720p",
            providerName = "OFFICE",
            sourceUrl = "",
            fileName = buildFileName(
                title = title,
                seasonNumber = seasonNumber,
                episodeNumber = episodeNumber,
                episodeTitle = episodeTitle,
                fallbackTitle = "OFFICE",
                sourceUrl = "office.mp4",
                sourceFileName = null,
                downloadId = downloadId,
            ),
            status = DownloadStatus.Queued,
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
            office = OfficeLink(
                clientJobId = newOfficeClientJobId(),
                targetDeviceIds = listOf(OfficeRelay.thisDeviceId()),
                auto = true,
            ),
            transfer = DownloadTransferInfo(phase = DownloadPhase.OnOffice.name),
        )
        current.add(0, item)
        publish(current)
        persist()
        InAppLogger.info("Downloads/OFFICE", "$downloadId: asked OFFICE to find and send ${title} ${videoId}")
        OfficeRelay.syncSoon()
        return true
    }

    private fun addOfficeItem(job: OfficeJobDto) {
        val meta = job.meta
        val now = DownloadsClock.nowEpochMs()
        val downloadId = nextDownloadId(now)
        val ready = job.state == OfficeJobState.READY && job.file != null
        val item = DownloadItem(
            id = downloadId,
            contentType = meta.type,
            parentMetaId = meta.parentMetaId,
            parentMetaType = meta.type,
            videoId = meta.videoId,
            title = meta.title,
            logo = meta.logo,
            poster = meta.poster,
            background = meta.background,
            seasonNumber = meta.season,
            episodeNumber = meta.episode,
            episodeTitle = meta.episodeTitle,
            episodeThumbnail = meta.episodeThumbnail,
            streamTitle = "OFFICE 720p",
            providerName = "OFFICE",
            sourceUrl = job.file?.url.orEmpty(),
            sourceSubtitles = job.file?.subtitles.orEmpty().map { StreamSubtitle(it.url, it.language.orEmpty(), it.name) },
            fileName = buildFileName(
                title = meta.title,
                seasonNumber = meta.season,
                episodeNumber = meta.episode,
                episodeTitle = meta.episodeTitle,
                fallbackTitle = "OFFICE",
                sourceUrl = "office.mp4",
                sourceFileName = job.file?.name,
                downloadId = downloadId,
            ),
            status = DownloadStatus.Queued,
            totalBytes = job.file?.size,
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
            office = OfficeLink(
                clientJobId = job.clientJobId ?: job.id,
                jobId = job.id,
                state = job.state,
                progress = job.progress.toFloat().coerceIn(0f, 1f),
                message = job.message,
            ),
            transfer = DownloadTransferInfo(phase = if (ready) DownloadPhase.Queued.name else DownloadPhase.OnOffice.name),
        )
        updateOfflineMetadata(
            meta = null, parentMetaId = meta.parentMetaId, parentMetaType = meta.type, title = meta.title,
            logo = meta.logo, poster = meta.poster, background = meta.background, videoId = meta.videoId,
            episodeTitle = meta.episodeTitle, episodeThumbnail = meta.episodeThumbnail, episodeOverview = null,
            seasonNumber = meta.season, episodeNumber = meta.episode,
        )
        publish(listOf(item) + _uiState.value.items)
        persist()
        InAppLogger.info("Downloads/OFFICE", "added ${job.id} from OFFICE as $downloadId")
        if (ready) advanceDownloadQueue()
    }

    /**
     * Fork (firefountain): lets the platform downloader record transfer details (phase, retry
     * state, resume support, restart reasons). Phase changes are persisted immediately; anything
     * else rides on the regular throttled progress save.
     */
    internal fun updateTransfer(downloadId: String, transform: (DownloadTransferInfo) -> DownloadTransferInfo) {
        if (!hasLoaded) return
        val current = _uiState.value.items.firstOrNull { it.id == downloadId } ?: return
        val updated = transform(current.transfer)
        if (updated == current.transfer) return
        replaceItem(current.copy(transfer = updated))
        if (updated.phase != current.transfer.phase || updated.restartReason != current.transfer.restartReason) persist()
    }

    /**
     * Fork (firefountain): a native transfer finished while nothing in this process was tracking it
     * (typically after the app was relaunched). Marks the download completed instead of losing it.
     */
    internal fun reconcileFinishedDownload(downloadId: String, localFileUri: String, totalBytes: Long?) {
        if (!hasLoaded) return
        val current = _uiState.value.items.firstOrNull { it.id == downloadId } ?: return
        if (current.status == DownloadStatus.Completed) return
        dropHandle(downloadId)
        replaceItem(
            current.copy(
                status = DownloadStatus.Completed,
                localFileUri = localFileUri,
                downloadedBytes = totalBytes?.takeIf { it > 0L } ?: current.downloadedBytes,
                totalBytes = totalBytes?.takeIf { it > 0L } ?: current.totalBytes,
                errorMessage = null,
                updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                transfer = current.transfer.copy(phase = DownloadPhase.Completed.name, nextRetryAtEpochMs = null, lastError = null),
            ),
        )
        _hasUnseenCompleted.value = true
        persist()
        _uiState.value.items.firstOrNull { it.id == downloadId }?.let(::prepareOfficeSubtitles) // Fork (firefountain)
        advanceDownloadQueue()
    }

    /**
     * Fork (firefountain): a wait-file download starts before OFFICE has named its subtitle files, so
     * they are saved once both the video is here and OFFICE has listed them.
     */
    private fun prepareOfficeSubtitles(item: DownloadItem) {
        if (item.office?.waitUrl == null || item.status != DownloadStatus.Completed) return
        val localFileUri = item.localFileUri ?: return
        if (item.sourceSubtitles.isEmpty()) return
        scope.launch {
            runCatching { DownloadSubtitles.prepare(item, localFileUri) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
        }
    }

    /** Forgets a transfer's handle and its progress-save timestamp. */
    private fun dropHandle(downloadId: String): DownloadsTaskHandle? {
        lastProgressPersistAt.remove(downloadId)
        DownloadStallWatch.forget(downloadId) // Fork (firefountain)
        return activeHandles.remove(downloadId)
    }

    private fun shouldPersistProgress(item: DownloadItem): Boolean {
        val now = DownloadsClock.nowEpochMs()
        val previous = lastProgressPersistAt[item.id] ?: 0L
        if (now - previous < PROGRESS_PERSIST_INTERVAL_MS) return false
        lastProgressPersistAt[item.id] = now
        return true
    }

    private fun replaceItem(item: DownloadItem) {
        val updated = _uiState.value.items.map { existing ->
            if (existing.id == item.id) item else existing
        }
        publish(updated)
    }

    private fun publish(items: List<DownloadItem>) {
        val previousStatuses = _uiState.value.items.associate { it.id to it.status }
        if (items.any { it.status == DownloadStatus.Completed && previousStatuses[it.id].let { status -> status != null && status != DownloadStatus.Completed } }) {
            _hasUnseenCompleted.value = true
        }
        _uiState.value = DownloadsUiState(
            items = items,
        )
        OfflineMetadataRepository.setDownloads(items)
        notifyLiveStatusPlatform()
    }

    private fun notifyLiveStatusPlatform() {
        runCatching {
            DownloadsLiveStatusPlatform.onItemsChanged(_uiState.value.items)
        }
    }

    private fun persist() {
        DownloadsStorage.savePayload(DownloadsCodec.encodePayload(_uiState.value.items))
    }

    private fun nextDownloadId(nowEpochMs: Long): String {
        nextDownloadOrdinal += 1L
        return buildString {
            append(nowEpochMs.toString(36))
            append('_')
            append(nextDownloadOrdinal.toString(36))
        }
    }

    private fun normalizeCompletedLocalFileUri(item: DownloadItem): DownloadItem {
        if (item.status != DownloadStatus.Completed) return item
        val resolvedUri = DownloadsPlatformDownloader.resolveLocalFileUri(
            localFileUri = item.localFileUri,
            destinationFileName = item.fileName,
        ) ?: return item
        return if (resolvedUri != item.localFileUri) {
            item.copy(localFileUri = resolvedUri)
        } else {
            item
        }
    }
}

internal fun DownloadItem.hasPlayableLocalFile(): Boolean =
    status == DownloadStatus.Completed &&
        DownloadsPlatformDownloader.resolveLocalFileUri(
            localFileUri = localFileUri,
            destinationFileName = fileName,
        ) != null

@Serializable
internal data class StoredDownloadsPayload(
    val items: List<DownloadItem> = emptyList(),
    val showMetadata: Map<String, StoredOfflineMeta> = emptyMap(),
)

@Serializable
private data class StoredDownloadItemsPayload(val items: List<DownloadItem> = emptyList())

internal object DownloadsCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun decodePayload(payload: String): StoredDownloadsPayload = runCatching {
        val root = json.parseToJsonElement(payload) as? kotlinx.serialization.json.JsonObject
            ?: return StoredDownloadsPayload()
        val items = (root["items"] as? kotlinx.serialization.json.JsonArray).orEmpty()
            .mapNotNull { element -> runCatching { json.decodeFromJsonElement<DownloadItem>(element) }.getOrNull() }
        val metadata = runCatching {
            root["showMetadata"]?.let { json.decodeFromJsonElement<Map<String, StoredOfflineMeta>>(it) }.orEmpty()
        }.getOrDefault(emptyMap())
        StoredDownloadsPayload(items = items, showMetadata = metadata)
    }.getOrDefault(StoredDownloadsPayload())

    fun encodePayload(items: Collection<DownloadItem>): String =
        json.encodeToString(StoredDownloadItemsPayload(items = items.toList()))
}

private const val PROGRESS_PERSIST_INTERVAL_MS = 5_000L

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
internal fun newOfficeClientJobId(): String = kotlin.uuid.Uuid.random().toString()

private fun sanitizeRequestHeaders(headers: Map<String, String>?): Map<String, String> =
    headers
        .orEmpty()
        .mapNotNull { (key, value) ->
            val normalizedKey = key.trim()
            val normalizedValue = value.trim()
            if (
                normalizedKey.isBlank() ||
                normalizedValue.isBlank() ||
                normalizedKey.equals("Accept-Encoding", ignoreCase = true) ||
                normalizedKey.equals("Range", ignoreCase = true)
            ) {
                null
            } else {
                normalizedKey to normalizedValue
            }
        }
        .toMap()

private fun sanitizeResponseHeaders(headers: Map<String, String>?): Map<String, String> =
    headers
        .orEmpty()
        .mapNotNull { (key, value) ->
            val normalizedKey = key.trim()
            val normalizedValue = value.trim()
            if (normalizedKey.isBlank() || normalizedValue.isBlank()) {
                null
            } else {
                normalizedKey to normalizedValue
            }
        }
        .toMap()

internal fun buildLogicalKey(
    parentMetaId: String,
    seasonNumber: Int?,
    episodeNumber: Int?,
): String = if (seasonNumber != null && episodeNumber != null) {
    "${parentMetaId.trim()}|$seasonNumber|$episodeNumber"
} else {
    "${parentMetaId.trim()}|movie"
}

private fun buildFileName(
    title: String,
    seasonNumber: Int?,
    episodeNumber: Int?,
    episodeTitle: String?,
    fallbackTitle: String,
    sourceUrl: String,
    sourceFileName: String?,
    downloadId: String,
): String {
    val baseTitle = if (seasonNumber != null && episodeNumber != null) {
        buildString {
            append(title)
            append(" S")
            append(seasonNumber.toString().padStart(2, '0'))
            append('E')
            append(episodeNumber.toString().padStart(2, '0'))
            if (!episodeTitle.isNullOrBlank()) {
                append(' ')
                append(episodeTitle)
            }
        }
    } else {
        title.ifBlank { fallbackTitle }
    }

    val extension = sourceUrl.fileExtensionFromUrl()
        ?: sourceFileName?.fileExtensionFromUrl()
        ?: "mp4"
    return buildString {
        append(baseTitle.sanitizeFileName().ifBlank { "download" }.take(92))
        append('_')
        append(downloadId)
        append('.')
        append(extension)
    }
}

private fun String.sanitizeFileName(): String =
    trim().replace(Regex("[^A-Za-z0-9._ -]"), "_")

private fun String.fileExtensionFromUrl(): String? {
    val withoutQuery = substringBefore('?').substringBefore('#')
    val suffix = withoutQuery.substringAfterLast('.', missingDelimiterValue = "")
        .lowercase()
        .trim()

    return suffix.takeIf { it.length in 2..5 && it.all(Char::isLetterOrDigit) }
}

internal fun String.isSupportedDownloadUrl(): Boolean {
    val normalized = trim().lowercase()
    if (normalized.startsWith("magnet:")) return false
    if (normalized.endsWith(".m3u8") || normalized.contains(".m3u8?")) return false
    if (normalized.endsWith(".mpd") || normalized.contains(".mpd?")) return false
    if (normalized.endsWith(".torrent") || normalized.contains(".torrent?")) return false
    return normalized.startsWith("http://") || normalized.startsWith("https://")
}
