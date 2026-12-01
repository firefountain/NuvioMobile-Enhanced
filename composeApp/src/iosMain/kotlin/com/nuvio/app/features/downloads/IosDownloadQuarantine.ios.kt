package com.nuvio.app.features.downloads

import com.nuvio.app.core.logging.InAppLogger
import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSDate
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileModificationDate
import platform.Foundation.NSHomeDirectory
import platform.Foundation.timeIntervalSince1970

// Fork (firefountain): finished transfers that no journal record claims are parked here instead of
// being deleted (upstream deleted them, which threw away downloads that completed while the app was
// not running). They are matched to their download on the next start, and pruned after a week.

@OptIn(ExperimentalForeignApi::class)
internal object IosDownloadQuarantine {
    private const val TAG = "Downloads/iOS"
    private const val MAX_AGE_SECONDS = 7.0 * 24.0 * 60.0 * 60.0

    private val directory: String by lazy {
        val path = "${NSHomeDirectory().trimEnd('/')}/Library/Application Support/nuvio_download_unclaimed"
        NSFileManager.defaultManager.createDirectoryAtPath(path, true, null, null)
        path
    }

    private fun pathFor(id: String) = "$directory/${id.replace(Regex("[^A-Za-z0-9._-]"), "_")}.download"

    /** Called on the URLSession delegate queue; must finish before the callback returns. */
    fun keep(temporaryPath: String, id: String) {
        val target = pathFor(id)
        removePathIfExists(target)
        if (moveOrCopy(temporaryPath, target)) {
            InAppLogger.warn(TAG, "kept an unclaimed finished download for $id")
        }
    }

    fun restoreInto(id: String, destinationPath: String): Boolean {
        val source = pathFor(id)
        if (!NSFileManager.defaultManager.fileExistsAtPath(source)) return false
        return moveOrCopy(source, destinationPath)
    }

    fun remove(id: String) {
        removePathIfExists(pathFor(id))
    }

    fun prune() {
        val manager = NSFileManager.defaultManager
        @Suppress("UNCHECKED_CAST")
        val names = manager.contentsOfDirectoryAtPath(directory, null) as? List<String> ?: return
        val now = NSDate().timeIntervalSince1970
        names.forEach { name ->
            val path = "$directory/$name"
            val modified = (manager.attributesOfItemAtPath(path, null)?.get(NSFileModificationDate) as? NSDate)
                ?.timeIntervalSince1970 ?: return@forEach
            if (now - modified > MAX_AGE_SECONDS) {
                InAppLogger.info(TAG, "pruning unclaimed download $name")
                removePathIfExists(path)
            }
        }
    }
}
