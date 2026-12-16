package com.nuvio.app.features.downloads

import com.nuvio.app.core.logging.InAppLogger
import com.nuvio.app.core.storage.ProfileScopedKey
import com.nuvio.app.core.sync.AppForegroundMonitor
import com.nuvio.app.core.sync.AppVisibility
import com.nuvio.app.core.sync.SyncClientIdentity
import com.nuvio.app.features.addons.httpRequestRaw
import com.nuvio.app.features.plugins.PluginRepository
import com.nuvio.app.features.profiles.ProfileRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

// Fork (firefountain): "Download via OFFICE". OFFICE (a home PC with a GPU, on ZeroTier/LAN)
// downloads the chosen source, shrinks it to 720p HEVC and serves it back. Contract:
// fork-docs/OFFICE-RELAY-API.md. Each Nuvio profile installs its own OFFICE plugin URL (which
// carries the profile's token), so every device on a profile sees that profile's OFFICE downloads
// and nothing else.

/** Per-download link to an OFFICE job. Present only for downloads that go through OFFICE. */
@Serializable
data class OfficeLink(
    val clientJobId: String,
    val jobId: String? = null,
    /** submitting | queued | downloading | transcoding | ready | failed | cancelled */
    val state: String = OfficeJobState.SUBMITTING,
    val progress: Float = 0f,
    val message: String? = null,
    val delivered: Boolean = false,
    /** Devices this download is meant for; empty = every device of the profile. */
    val targetDeviceIds: List<String> = emptyList(),
    /** Fork (firefountain): OFFICE picks the source itself (contract v1.3 "auto" source). */
    val auto: Boolean = false,
    /** Safe description of the source OFFICE picked, e.g. "Deepbrid · Usenet · 1.38 GB". */
    val sourceLabel: String? = null,
    /** Which source OFFICE is trying (1 = first choice). */
    val attempt: Int? = null,
    /** Output preset to ask for; null = OFFICE's standard 720p-hevc. */
    val quality: String? = null,
    /**
     * Fork (firefountain): OFFICE v1.4 "wait-file" URL this download was handed to the system's
     * background download service with. OFFICE holds it until the file is ready, so the file arrives
     * while the app is suspended, with no polling and no notifications.
     */
    val waitUrl: String? = null,
)

object OfficeJobState {
    const val SUBMITTING = "submitting"
    /** v1.3: OFFICE is looking for a source for an auto job. */
    const val SEARCHING = "searching"
    const val QUEUED = "queued"
    const val DOWNLOADING = "downloading"
    const val TRANSCODING = "transcoding"
    const val READY = "ready"
    const val FAILED = "failed"
    const val CANCELLED = "cancelled"
}

/** True while OFFICE still has to produce the file. */
val DownloadItem.isAwaitingOffice: Boolean
    get() = office != null && office.state != OfficeJobState.READY

/**
 * Fork (firefountain): waiting on OFFICE with nothing to start yet. A download handed over with
 * OFFICE's wait-file URL is started right away instead: the system holds it until OFFICE is done.
 */
val DownloadItem.isBlockedOnOffice: Boolean
    get() = isAwaitingOffice && !isOfficeWait

/** Fork (firefountain): this download is (or will be) a held OFFICE wait-file request. */
val DownloadItem.isOfficeWait: Boolean
    get() = office?.waitUrl != null && sourceUrl == office.waitUrl

/** How long OFFICE holds one wait-file request before answering "not yet, ask again". */
internal const val OFFICE_WAIT_SECONDS = 1200

internal fun officeWaitFileUrl(api: String, jobId: String): String =
    "${api.trimEnd('/')}/jobs/$jobId/file?wait=$OFFICE_WAIT_SECONDS"

private val officeWaitFilePattern = Regex("""/jobs/j_[0-9A-Z]{26}/file\?wait=\d+$""")

/** True for an OFFICE wait-file URL: such a request may be held for minutes and answers 503 = "ask again". */
internal fun isOfficeWaitFileUrl(url: String): Boolean = officeWaitFilePattern.containsMatchIn(url)

// ---------------------------------------------------------------------- wire format (contract v1)

/** OFFICE on the family ZeroTier network. Fork-private build, so the address is built in. */
internal const val OFFICE_BASE_URL = "http://10.242.133.206:8792"

/**
 * Fork (firefountain): finds OFFICE on the home network. NuvioRelay v1.5 announces itself by Bonjour
 * as `_nuvio-relay._tcp` with its address in the TXT record `base`, so devices without ZeroTier
 * (family phones and iPads at home) reach it too.
 */
internal expect object OfficeLanDiscovery {
    /** Base URLs (`http://ip:port`) OFFICE announces on the local network; empty when none answers in time. */
    suspend fun find(timeoutMs: Long): List<String>
}

/** Addresses to try, best first: home network, then the one that worked last, then ZeroTier. */
internal fun officeBaseCandidates(lan: List<String>, lastWorking: String?): List<String> =
    (lan.map { it.trimEnd('/') }.filter(::isPlausibleOfficeBase) +
        listOfNotNull(lastWorking?.trimEnd('/')?.takeIf(::isPlausibleOfficeBase)) +
        OFFICE_BASE_URL).distinct()

private val officeBasePattern = Regex("""^http://[0-9A-Za-z.-]{1,253}(:\d{1,5})?$""")

internal fun isPlausibleOfficeBase(url: String): Boolean = officeBasePattern.matches(url)

@Serializable
internal data class OfficeProvisionRequest(
    val accountId: String,
    val profileIndex: Int,
    val profileName: String,
    val deviceId: String,
    val deviceName: String,
    val platform: String,
)

@Serializable
internal data class OfficeProvisionResponse(val token: String? = null, val pluginUrl: String, val api: String, val profileName: String? = null)

@Serializable
internal data class OfficeAddonDto(val manifestUrl: String, val name: String? = null)

@Serializable
internal data class OfficeAddonsRequest(val addons: List<OfficeAddonDto>)

@Serializable
data class OfficeDevice(val id: String, val name: String, val platform: String? = null, val lastSeen: Long = 0L)

@Serializable
internal data class OfficeDevicesResponse(val devices: List<OfficeDevice> = emptyList())

@Serializable
internal data class OfficeRelayManifestField(val version: Int = 1, val api: String, val profile: String? = null)

@Serializable
internal data class OfficeSourceDto(
    val url: String? = null,
    val headers: Map<String, String>? = null,
    /** v1.3: `{"auto": true}` asks OFFICE to find the source itself. */
    val auto: Boolean? = null,
)

@Serializable
internal data class OfficeMetaDto(
    val type: String,
    val parentMetaId: String,
    val videoId: String,
    val title: String,
    val season: Int? = null,
    val episode: Int? = null,
    val episodeTitle: String? = null,
    val poster: String? = null,
    val background: String? = null,
    val logo: String? = null,
    val episodeThumbnail: String? = null,
)

@Serializable
internal data class OfficeSubtitleDto(val url: String, val language: String? = null, val name: String? = null)

@Serializable
internal data class OfficeCreateJobRequest(
    val clientJobId: String,
    val source: OfficeSourceDto,
    val meta: OfficeMetaDto,
    val quality: String = OfficeQuality.HEVC_720P,
    val subtitles: List<OfficeSubtitleDto> = emptyList(),
    /** Devices that should receive the file; empty = every device of the profile. */
    val targetDeviceIds: List<String> = emptyList(),
)

@Serializable
internal data class OfficeFileDto(
    val url: String,
    val name: String,
    val size: Long? = null,
    val sha256: String? = null,
    val subtitles: List<OfficeSubtitleDto> = emptyList(),
)

@Serializable
internal data class OfficeJobDto(
    val id: String,
    val clientJobId: String? = null,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val state: String,
    val progress: Double = 0.0,
    val message: String? = null,
    val meta: OfficeMetaDto,
    val file: OfficeFileDto? = null,
    val deliveredTo: List<String> = emptyList(),
    val targetDeviceIds: List<String> = emptyList(),
    val sourceLabel: String? = null,
    val attempt: Int? = null,
)

@Serializable
internal data class OfficeJobsResponse(val jobs: List<OfficeJobDto> = emptyList(), val serverTime: Long = 0L)

/** OFFICE as configured for the active profile. */
data class OfficeEndpoint(val api: String, val profileName: String?)

@Serializable
private data class OfficeLocalState(
    val lastSyncServerTime: Long = 0L,
    /** Jobs the user removed on this device; they are not brought back by the next sync. */
    val dismissedJobIds: List<String> = emptyList(),
    /** Remote cancellations that could not be sent yet (OFFICE unreachable). */
    val pendingCancels: List<String> = emptyList(),
)

object OfficeRelay {
    private const val TAG = "Downloads/OFFICE"
    private const val RECEIVE_KEY = "office_receive_on_device"
    private const val STATE_KEY = "office_relay_state"
    private const val ACTIVE_SYNC_INTERVAL_MS = 20_000L
    private const val IDLE_SYNC_INTERVAL_MS = 5 * 60_000L
    private const val DISCOVERY_TTL_MS = 60 * 60_000L
    private const val HEALTH_TTL_MS = 10 * 60_000L
    /** Fork (firefountain): device-wide; the OFFICE address (home network or ZeroTier) that answered last. */
    private const val LAST_BASE_KEY = "office_last_base_url"
    private const val LAN_DISCOVERY_TIMEOUT_MS = 2_500L
    private const val PROVISION_TIMEOUT_MS = 8_000L

    internal val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val syncMutex = Mutex()
    private var started = false
    private var loopJob: Job? = null

    private val _endpoint = MutableStateFlow<OfficeEndpoint?>(null)
    /** Non-null when the active profile has an OFFICE plugin installed and it answered. */
    val endpoint: StateFlow<OfficeEndpoint?> = _endpoint.asStateFlow()
    private var discoveredAtMs = 0L
    private var discoveredForProfile = -1
    private var lastUploadedAddons: String? = null

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val _reachable = MutableStateFlow(false)
    /** Whether the last sync with OFFICE succeeded. */
    val reachable: StateFlow<Boolean> = _reachable.asStateFlow()

    private val _features = MutableStateFlow<Set<String>>(emptySet())
    /** Optional features OFFICE reported in its health (v1.3), e.g. [OfficeFeature.AUTO_SOURCE]. */
    val features: StateFlow<Set<String>> = _features.asStateFlow()
    private var healthCheckedAtMs = 0L

    fun start() {
        if (started) return
        started = true
        InAppLogger.info(TAG, "OFFICE relay client started (fork build with OFFICE support)")
        PluginRepository.uiState
            .map { state -> state.repositories.map { it.manifestUrl }.sorted() }
            .distinctUntilChanged()
            .onEach { discoveredAtMs = 0L; syncSoon() }
            .launchIn(scope)
        AppForegroundMonitor.events()
            .onEach { visibility -> if (visibility == AppVisibility.Foreground) syncSoon() }
            .launchIn(scope)
        // Set up as soon as a profile is active (the app can start before profiles are loaded).
        ProfileRepository.state
            .map { state -> state.activeProfile?.let { it.profileIndex to it.userId } }
            .distinctUntilChanged()
            .onEach { if (it != null) { discoveredAtMs = 0L; syncSoon() } }
            .launchIn(scope)
        // The profile's add-ons let OFFICE find sources itself when a TV or computer sends a title.
        com.nuvio.app.features.addons.AddonRepository.uiState
            .map { state -> state.addons.filter { it.enabled }.map { it.manifestUrl }.sorted() }
            .distinctUntilChanged()
            .onEach { lastUploadedAddons = null; syncSoon() }
            .launchIn(scope)
        loopJob = scope.launch {
            while (true) {
                syncNow()
                val pending = DownloadsRepository.uiState.value.items.any { it.isAwaitingOffice }
                delay(if (pending) ACTIVE_SYNC_INTERVAL_MS else IDLE_SYNC_INTERVAL_MS)
            }
        }
    }

    fun syncSoon() {
        if (!started) return
        scope.launch { syncNow() }
    }

    fun onProfileChanged() {
        _endpoint.value = null
        _reachable.value = false
        _features.value = emptySet()
        healthCheckedAtMs = 0L
        discoveredAtMs = 0L
        syncSoon()
    }

    /** Whether finished OFFICE downloads of this profile are collected on this device. */
    fun receivesOnThisDevice(): Boolean =
        DownloadsSettingsStorage.loadString(ProfileScopedKey.of(RECEIVE_KEY)) != "false"

    fun setReceivesOnThisDevice(enabled: Boolean) {
        DownloadsSettingsStorage.saveString(ProfileScopedKey.of(RECEIVE_KEY), enabled.toString())
        if (enabled) syncSoon()
    }

    // ------------------------------------------------------------------ automatic setup

    /**
     * Introduces this profile and device to OFFICE (no manual setup): OFFICE returns the profile's
     * private plugin link, which is added to the profile's plugins so it syncs to its other devices.
     */
    private suspend fun discover(force: Boolean = false): OfficeEndpoint? {
        val profileId = ProfileRepository.activeProfileId
        val now = DownloadsClock.nowEpochMs()
        if (!force && profileId == discoveredForProfile && now - discoveredAtMs < DISCOVERY_TTL_MS && _endpoint.value != null) {
            return _endpoint.value
        }
        val profile = ProfileRepository.state.value.activeProfile ?: run {
            InAppLogger.info(TAG, "OFFICE setup waiting: no active profile yet")
            return null
        }
        // Stored profiles can lack user_id; the signed-in session always has the account id.
        val accountId = profile.userId.ifBlank {
            com.nuvio.app.core.auth.AuthRepository.state.value.let { state ->
                (state as? com.nuvio.app.core.auth.AuthState.Authenticated)?.userId.orEmpty()
            }
        }
        if (accountId.isBlank()) {
            InAppLogger.info(TAG, "OFFICE setup waiting: not signed in to a Nuvio account")
            return null
        }
        val device = com.nuvio.app.core.auth.currentDeviceClientMetadata()
        val request = OfficeProvisionRequest(
            accountId = accountId,
            profileIndex = profile.profileIndex,
            profileName = profile.name,
            deviceId = SyncClientIdentity.currentClientId(),
            deviceName = "${profile.name.ifBlank { "Profile ${profile.profileIndex}" }} · ${device.deviceName}",
            platform = device.platform,
        )
        // Fork (firefountain): OFFICE on the home network (found by Bonjour, NuvioRelay v1.5) first, so
        // devices without ZeroTier work at home; then the address that worked last; then ZeroTier.
        val lan = runCatching { OfficeLanDiscovery.find(LAN_DISCOVERY_TIMEOUT_MS) }.getOrDefault(emptyList())
        val candidates = officeBaseCandidates(lan, DownloadsSettingsStorage.loadString(LAST_BASE_KEY))
        val body = json.encodeToString(OfficeProvisionRequest.serializer(), request)
        var provisioned: OfficeProvisionResponse? = null
        var lastProblem = "OFFICE did not answer (home Wi-Fi or ZeroTier)"
        for (base in candidates) {
            InAppLogger.info(TAG, "OFFICE setup: registering profile ${profile.name.ifBlank { "#${profile.profileIndex}" }} with $base")
            val response = withTimeoutOrNull(PROVISION_TIMEOUT_MS) {
                runCatching {
                    httpRequestRaw(
                        method = "POST",
                        url = "$base/provision",
                        headers = mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
                        body = body,
                    )
                }.getOrNull()
            }
            if (response == null) {
                InAppLogger.info(TAG, "OFFICE not reachable at $base")
                continue
            }
            if (response.status == 403) error("OFFICE belongs to another Nuvio account")
            if (response.status !in 200..299) {
                lastProblem = "OFFICE answered HTTP ${response.status}"
                continue
            }
            provisioned = json.decodeFromString(OfficeProvisionResponse.serializer(), response.body)
            DownloadsSettingsStorage.saveString(LAST_BASE_KEY, base)
            break
        }
        if (provisioned == null) error(lastProblem)
        if (ProfileRepository.activeProfileId != profileId) return null
        val known = PluginRepository.uiState.value.repositories.any { it.manifestUrl == provisioned.pluginUrl }
        if (!known) {
            // Install OFFICE's plugin into this profile; Nuvio syncs it to the profile's other devices.
            runCatching { PluginRepository.addRepository(provisioned.pluginUrl) }
                .onFailure { InAppLogger.warn(TAG, "could not add the OFFICE plugin: ${it.message}") }
        }
        val endpoint = OfficeEndpoint(provisioned.api.trimEnd('/'), provisioned.profileName ?: profile.name)
        discoveredForProfile = profileId
        discoveredAtMs = now
        _endpoint.value = endpoint
        healthCheckedAtMs = 0L
        InAppLogger.info(TAG, "OFFICE ready for profile ${endpoint.profileName}")
        return endpoint
    }

    /**
     * Copies this profile's enabled add-ons (manifest URLs, which can include debrid keys) to OFFICE,
     * which is the family's own machine on ZeroTier. OFFICE uses them only to find a source when a
     * title is sent from another Nuvio app (TV, computer) through the OFFICE plugin.
     */
    private suspend fun uploadAddons(endpoint: OfficeEndpoint) {
        val addons = com.nuvio.app.features.addons.AddonRepository.uiState.value.addons
            .filter { it.enabled }
            .map { OfficeAddonDto(it.manifestUrl, it.manifest?.name) }
        val body = json.encodeToString(OfficeAddonsRequest.serializer(), OfficeAddonsRequest(addons))
        val key = endpoint.api + body
        if (key == lastUploadedAddons || addons.isEmpty()) return
        val response = httpRequestRaw(
            method = "PUT",
            url = "${endpoint.api}/addons",
            headers = mapOf("Content-Type" to "application/json"),
            body = body,
        )
        if (response.status in 200..299) {
            lastUploadedAddons = key
            InAppLogger.info(TAG, "shared ${addons.size} add-on(s) with OFFICE")
        }
    }

    /** This profile's devices on OFFICE, for "where do you want it offline?". */
    suspend fun devices(): Result<List<OfficeDevice>> = runCatching {
        val endpoint = discover() ?: error("OFFICE is not reachable")
        val response = httpRequestRaw("GET", "${endpoint.api}/devices", mapOf("Accept" to "application/json"), "")
        if (response.status !in 200..299) error("OFFICE answered HTTP ${response.status}")
        json.decodeFromString(OfficeDevicesResponse.serializer(), response.body).devices
    }

    fun thisDeviceId(): String = SyncClientIdentity.currentClientId()

    // ------------------------------------------------------------------ sync

    suspend fun syncNow() {
        syncMutex.withLock {
            val profile = ProfileRepository.activeProfileId
            runCatching {
                val endpoint = discover() ?: return
                refreshHealth(endpoint)
                uploadAddons(endpoint)
                retryPendingCancels(endpoint)
                submitPending(endpoint)
                pullJobs(endpoint, profile)
                reportDeliveries(endpoint)
                _lastError.value = null
                _reachable.value = true
            }.onFailure { error ->
                // Usually: not on home Wi-Fi / ZeroTier. Not an error for the downloads themselves.
                InAppLogger.warn(TAG, "OFFICE sync failed: ${error.message ?: error::class.simpleName}")
                // Fork (firefountain): look for OFFICE again next time (home network <-> ZeroTier).
                discoveredAtMs = 0L
                _lastError.value = error.message
                _reachable.value = false
                markUnreachable("Waiting for OFFICE (home Wi-Fi or ZeroTier)")
            }
        }
    }

    /** Reads OFFICE's optional features; an older OFFICE without them simply reports none. */
    private suspend fun refreshHealth(endpoint: OfficeEndpoint) {
        val now = DownloadsClock.nowEpochMs()
        if (healthCheckedAtMs != 0L && now - healthCheckedAtMs < HEALTH_TTL_MS) return
        val response = httpRequestRaw("GET", "${endpoint.api}/health", mapOf("Accept" to "application/json"), "")
        val features = if (response.status in 200..299) {
            parseOfficeHealth(response.body)?.features.orEmpty().toSet()
        } else {
            emptySet()
        }
        healthCheckedAtMs = now
        if (features != _features.value) InAppLogger.info(TAG, "OFFICE features: ${features.sorted().joinToString().ifEmpty { "none" }}")
        _features.value = features
    }

    private fun markUnreachable(message: String) {
        DownloadsRepository.updateOfficeItems { item ->
            val link = item.office ?: return@updateOfficeItems item
            if (link.state == OfficeJobState.SUBMITTING && link.message != message) {
                item.copy(office = link.copy(message = message))
            } else {
                item
            }
        }
    }

    private suspend fun submitPending(endpoint: OfficeEndpoint) {
        val pending = DownloadsRepository.uiState.value.items.filter {
            it.office?.jobId == null && it.office?.state == OfficeJobState.SUBMITTING && it.status != DownloadStatus.Paused
        }
        for (item in pending) {
            val link = item.office ?: continue
            val request = if (link.auto) {
                buildOfficeAutoJobRequest(item, link, _features.value)
            } else {
                OfficeCreateJobRequest(
                    clientJobId = link.clientJobId,
                    source = OfficeSourceDto(item.sourceUrl, item.sourceHeaders),
                    meta = item.toOfficeMeta(),
                    quality = link.quality ?: OfficeQuality.HEVC_720P,
                    subtitles = item.sourceSubtitles.map { OfficeSubtitleDto(it.url, it.language, it.name) },
                    targetDeviceIds = link.targetDeviceIds,
                )
            }
            val response = httpRequestRaw(
                method = "POST",
                url = "${endpoint.api}/jobs",
                headers = mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
                body = json.encodeToString(OfficeCreateJobRequest.serializer(), request),
            )
            if (response.status !in 200..299) {
                val message = officeErrorMessage(response.body) ?: "OFFICE refused the download (HTTP ${response.status})"
                InAppLogger.warn(TAG, "${item.id}: $message")
                DownloadsRepository.applyOfficeFailure(item.id, message)
                continue
            }
            val job = json.decodeFromString(OfficeJobDto.serializer(), response.body)
            InAppLogger.info(TAG, "${item.id}: sent to OFFICE as ${job.id}")
            DownloadsRepository.applyOfficeJob(job, endpoint, createIfMissing = false)
        }
    }

    private suspend fun pullJobs(endpoint: OfficeEndpoint, profile: Int) {
        val state = loadState()
        val response = httpRequestRaw(
            "GET",
            "${endpoint.api}/jobs?deviceId=${SyncClientIdentity.currentClientId()}",
            mapOf("Accept" to "application/json"),
            "",
        )
        if (response.status !in 200..299) error("OFFICE answered HTTP ${response.status}")
        val jobs = json.decodeFromString(OfficeJobsResponse.serializer(), response.body)
        if (ProfileRepository.activeProfileId != profile) return
        val receive = receivesOnThisDevice()
        jobs.jobs.forEach { job ->
            if (job.id in state.dismissedJobIds) return@forEach
            DownloadsRepository.applyOfficeJob(job, endpoint, createIfMissing = receive)
        }
        saveState(state.copy(lastSyncServerTime = jobs.serverTime))
    }

    private suspend fun reportDeliveries(endpoint: OfficeEndpoint) {
        val deviceId = SyncClientIdentity.currentClientId()
        DownloadsRepository.uiState.value.items
            .filter { it.status == DownloadStatus.Completed && it.office?.jobId != null && it.office?.delivered == false }
            .forEach { item ->
                val jobId = item.office?.jobId ?: return@forEach
                val response = httpRequestRaw(
                    method = "POST",
                    url = "${endpoint.api}/jobs/$jobId/delivered",
                    headers = mapOf("Content-Type" to "application/json"),
                    body = """{"deviceId":"${deviceId.replace("\"", "")}"}""",
                )
                if (response.status in 200..299) DownloadsRepository.markOfficeDelivered(item.id)
            }
    }

    /**
     * Sends a download to OFFICE for other devices only (this device is not a target), so nothing
     * is added to this device's downloads. Calls [onDone] with null on success or an error message.
     */
    internal fun submitForOtherDevices(item: DownloadItem, targetDeviceIds: List<String>, onDone: (String?) -> Unit) {
        scope.launch {
            val error = runCatching {
                val endpoint = discover() ?: error("OFFICE is not reachable")
                val request = OfficeCreateJobRequest(
                    clientJobId = newOfficeClientJobId(),
                    source = OfficeSourceDto(item.sourceUrl, item.sourceHeaders),
                    meta = item.toOfficeMeta(),
                    subtitles = item.sourceSubtitles.map { OfficeSubtitleDto(it.url, it.language, it.name) },
                    targetDeviceIds = targetDeviceIds,
                )
                val response = httpRequestRaw(
                    method = "POST",
                    url = "${endpoint.api}/jobs",
                    headers = mapOf("Content-Type" to "application/json", "Accept" to "application/json"),
                    body = json.encodeToString(OfficeCreateJobRequest.serializer(), request),
                )
                if (response.status !in 200..299) error("OFFICE refused it (HTTP ${response.status})")
            }.exceptionOrNull()?.message
            onDone(error)
        }
    }

    /** The user removed an OFFICE download on this device. */
    fun onItemRemoved(item: DownloadItem) {
        val jobId = item.office?.jobId ?: return
        val state = loadState()
        // Not finished here yet: the profile no longer wants it, so stop OFFICE's work.
        val cancelRemote = item.status != DownloadStatus.Completed
        saveState(
            state.copy(
                dismissedJobIds = (state.dismissedJobIds + jobId).takeLast(500),
                pendingCancels = if (cancelRemote) (state.pendingCancels + jobId).distinct() else state.pendingCancels,
            ),
        )
        if (cancelRemote) syncSoon()
    }

    private suspend fun retryPendingCancels(endpoint: OfficeEndpoint) {
        val state = loadState()
        if (state.pendingCancels.isEmpty()) return
        val remaining = state.pendingCancels.filterNot { jobId ->
            val status = httpRequestRaw("DELETE", "${endpoint.api}/jobs/$jobId", emptyMap(), "").status
            status in 200..299 || status == 404
        }
        saveState(state.copy(pendingCancels = remaining))
    }

    private fun loadState(): OfficeLocalState =
        DownloadsSettingsStorage.loadString(ProfileScopedKey.of(STATE_KEY))
            ?.let { runCatching { json.decodeFromString(OfficeLocalState.serializer(), it) }.getOrNull() }
            ?: OfficeLocalState()

    private fun saveState(state: OfficeLocalState) {
        DownloadsSettingsStorage.saveString(ProfileScopedKey.of(STATE_KEY), json.encodeToString(OfficeLocalState.serializer(), state))
    }
}

internal fun DownloadItem.toOfficeMeta() = OfficeMetaDto(
    type = contentType,
    parentMetaId = parentMetaId,
    videoId = videoId,
    title = title,
    season = seasonNumber,
    episode = episodeNumber,
    episodeTitle = episodeTitle,
    poster = poster,
    background = background,
    logo = logo,
    episodeThumbnail = episodeThumbnail,
)

/** Maps an OFFICE job onto the local link; pure so it can be unit tested. */
internal fun OfficeLink.mergedWith(job: OfficeJobDto): OfficeLink = copy(
    jobId = job.id,
    state = job.state,
    progress = job.progress.toFloat().coerceIn(0f, 1f),
    message = job.message,
    sourceLabel = job.sourceLabel ?: sourceLabel,
    attempt = job.attempt ?: attempt,
)
