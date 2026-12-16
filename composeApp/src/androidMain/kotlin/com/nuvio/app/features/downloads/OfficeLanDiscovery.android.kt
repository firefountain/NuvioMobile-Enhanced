package com.nuvio.app.features.downloads

// Fork (firefountain): the fork ships for iOS only; Android keeps reaching OFFICE over ZeroTier.
internal actual object OfficeLanDiscovery {
    actual suspend fun find(timeoutMs: Long): List<String> = emptyList()
}
