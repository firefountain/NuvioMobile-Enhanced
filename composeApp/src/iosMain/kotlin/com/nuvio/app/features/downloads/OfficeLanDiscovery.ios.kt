package com.nuvio.app.features.downloads

import com.nuvio.app.core.logging.InAppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import platform.Foundation.NSData
import platform.Foundation.NSNetService
import platform.Foundation.NSNetServiceBrowser
import platform.Foundation.NSNetServiceBrowserDelegateProtocol
import platform.Foundation.NSNetServiceDelegateProtocol
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.darwin.NSObject

/**
 * Fork (firefountain): finds OFFICE on the home network by Bonjour. NuvioRelay v1.5 announces
 * `_nuvio-relay._tcp` with its address in the TXT record `base` (e.g. `http://192.168.1.20:8792`).
 * The service type is listed under NSBonjourServices in Info.plist, as iOS requires.
 */
internal actual object OfficeLanDiscovery {
    actual suspend fun find(timeoutMs: Long): List<String> = withContext(Dispatchers.Main) {
        val search = OfficeBonjourSearch()
        search.start()
        try {
            val deadline = DownloadsClock.nowEpochMs() + timeoutMs
            while (search.bases.isEmpty() && DownloadsClock.nowEpochMs() < deadline) delay(100)
            if (search.bases.isNotEmpty()) delay(150) // let a second address of the same OFFICE arrive
        } finally {
            search.stop()
        }
        search.bases.toList().also {
            InAppLogger.info("Downloads/OFFICE", if (it.isEmpty()) "OFFICE not announced on this network" else "OFFICE found on this network: ${it.joinToString()}")
        }
    }
}

private class OfficeBonjourSearch : NSObject(), NSNetServiceBrowserDelegateProtocol, NSNetServiceDelegateProtocol {
    private val browser = NSNetServiceBrowser()
    private val resolving = mutableListOf<NSNetService>()
    val bases = linkedSetOf<String>()

    fun start() {
        browser.delegate = this
        browser.searchForServicesOfType("_nuvio-relay._tcp.", inDomain = "local.")
    }

    fun stop() {
        browser.stop()
        browser.delegate = null
        resolving.forEach { it.stop(); it.delegate = null }
        resolving.clear()
    }

    override fun netServiceBrowser(browser: NSNetServiceBrowser, didFindService: NSNetService, moreComing: Boolean) {
        didFindService.delegate = this
        resolving += didFindService
        didFindService.resolveWithTimeout(2.0)
    }

    override fun netServiceDidResolveAddress(sender: NSNetService) {
        val txt = sender.TXTRecordData() ?: return
        val raw = NSNetService.dictionaryFromTXTRecordData(txt)["base"] as? NSData ?: return
        val base = (NSString.create(data = raw, encoding = NSUTF8StringEncoding) as String?)?.trim()?.trimEnd('/') ?: return
        if (isPlausibleOfficeBase(base)) bases += base
    }
}
