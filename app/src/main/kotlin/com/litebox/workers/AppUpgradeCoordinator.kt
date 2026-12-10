package com.litebox.workers

import com.litebox.core.prefs.PrefsRepository

/** Result returned by [AppUpgradeCoordinator.handleAppUpgrade] summarizing version transitions. */
data class UpgradeResult(
    val previousVersion: Long,
    val currentVersion: Long,
    val upgraded: Boolean,
)

/** Tracks installed `versionCode` transitions in `prefs.db` and emits debug diagnostics on change. */
class AppUpgradeCoordinator(
    private val prefsRepository: PrefsRepository,
    private val debugLogger: (String) -> Unit = {},
) {
    /** Compares stored `installed_version` against [currentVersionCode], persists updates, and logs transitions. */
    suspend fun handleAppUpgrade(currentVersionCode: Long): UpgradeResult {
        require(currentVersionCode >= 0L) { "currentVersionCode must be non-negative: $currentVersionCode" }
        val previousVersion = prefsRepository.getInstalledVersion()
        if (previousVersion == currentVersionCode) {
            return UpgradeResult(
                previousVersion = previousVersion,
                currentVersion = currentVersionCode,
                upgraded = false,
            )
        }
        prefsRepository.setInstalledVersion(currentVersionCode)
        debugLogger("lastVersion: $previousVersion; thisVersion: $currentVersionCode")
        return UpgradeResult(
            previousVersion = previousVersion,
            currentVersion = currentVersionCode,
            upgraded = currentVersionCode > previousVersion,
        )
    }
}
