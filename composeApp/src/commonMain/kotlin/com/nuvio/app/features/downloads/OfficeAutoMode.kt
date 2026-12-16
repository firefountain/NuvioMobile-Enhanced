package com.nuvio.app.features.downloads

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

// Fork (firefountain): "Download through OFFICE" (contract v1.3). The user presses Download and
// OFFICE finds the source among the profile's add-ons, shrinks it and sends it to this device. The
// app loads no streams and shows no source picker. Without OFFICE (away from home, or an older
// OFFICE without "auto-source") the app falls back to picking sources itself.

/** Optional OFFICE features, reported in `GET {api}/health` as `features`. */
object OfficeFeature {
    const val AUTO_SOURCE = "auto-source"
    const val SMALL_PRESET = "small-preset"
    const val MULTI_CONNECTION = "multi-connection"
    /** v1.4: GET {api}/jobs/{id}/file?wait=N holds the request until the file is ready. */
    const val WAIT_FILE = "wait-file"
}

object OfficeQuality {
    const val HEVC_720P = "720p-hevc"
    /** ~300 MB per 45 minutes. */
    const val HEVC_720P_SMALL = "720p-hevc-small"
}

@Serializable
internal data class OfficeHealthDto(
    val ok: Boolean = false,
    val version: String? = null,
    val features: List<String> = emptyList(),
)

/** Parses OFFICE's health answer; null when it is not JSON OFFICE understands. */
internal fun parseOfficeHealth(body: String): OfficeHealthDto? =
    runCatching { OfficeRelay.json.decodeFromString(OfficeHealthDto.serializer(), body) }.getOrNull()

/** The error text of an OFFICE error answer (`{"error": "…"}` or `{"message": "…"}`), if any. */
internal fun officeErrorMessage(body: String): String? = runCatching {
    val obj = OfficeRelay.json.parseToJsonElement(body) as? JsonObject ?: return null
    listOf("error", "message").firstNotNullOfOrNull { key ->
        (obj[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    }?.take(200)
}.getOrNull()

/** Whether downloads go to OFFICE as auto jobs instead of picking a source in the app. */
internal fun shouldUseOfficeAuto(settingEnabled: Boolean, officeReachable: Boolean, features: Set<String>): Boolean =
    settingEnabled && officeReachable && OfficeFeature.AUTO_SOURCE in features

/** The output OFFICE makes for auto jobs: the small preset when it has one. */
internal fun officeAutoQuality(features: Set<String>): String =
    if (OfficeFeature.SMALL_PRESET in features) OfficeQuality.HEVC_720P_SMALL else OfficeQuality.HEVC_720P

/** The create-job body for an auto download: no URL, OFFICE finds the source from [item]'s ids. */
internal fun buildOfficeAutoJobRequest(item: DownloadItem, link: OfficeLink, features: Set<String>): OfficeCreateJobRequest {
    val isEpisode = item.seasonNumber != null && item.episodeNumber != null
    return OfficeCreateJobRequest(
        clientJobId = link.clientJobId,
        source = OfficeSourceDto(auto = true),
        meta = item.toOfficeMeta().copy(type = if (isEpisode) "series" else "movie"),
        quality = officeAutoQuality(features),
        targetDeviceIds = link.targetDeviceIds,
    )
}

/**
 * Whether a download of one specific stream (the Streams screen's "Download file") goes through
 * OFFICE with that stream as the source. OFFICE only takes http(s) links, so torrents stay local.
 */
internal fun shouldSendStreamDownloadToOffice(officeAutoActive: Boolean, directUrl: String?): Boolean {
    val url = directUrl?.trim()?.lowercase() ?: return false
    return officeAutoActive && (url.startsWith("https://") || url.startsWith("http://"))
}

object OfficeAutoMode {
    /** OFFICE is set up for this profile and can find sources itself; the setting is shown then. */
    fun isAvailable(): Boolean =
        OfficeRelay.endpoint.value != null && OfficeFeature.AUTO_SOURCE in OfficeRelay.features.value

    /** True when a download pressed now should go to OFFICE as an auto job. */
    fun isActive(): Boolean {
        DownloadsSettingsRepository.ensureLoaded()
        return shouldUseOfficeAuto(
            settingEnabled = DownloadsSettingsRepository.officeAuto.value,
            officeReachable = OfficeRelay.endpoint.value != null && OfficeRelay.reachable.value,
            features = OfficeRelay.features.value,
        )
    }

    /** True when a download of this exact stream should go through OFFICE (see [shouldSendStreamDownloadToOffice]). */
    fun routesStreamDownload(directUrl: String?): Boolean = shouldSendStreamDownloadToOffice(isActive(), directUrl)

    /** OFFICE output preset for downloads sent this way. */
    fun quality(): String = officeAutoQuality(OfficeRelay.features.value)
}
