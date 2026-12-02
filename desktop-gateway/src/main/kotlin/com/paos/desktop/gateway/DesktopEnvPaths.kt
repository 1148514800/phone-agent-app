package com.paos.desktop.gateway

import com.paos.network.DeviceCertificateGenerator
import java.io.File

/**
 * Isolated directory layout for PAOS Desktop Gateway under `$PAOS_ENV_ROOT/desktop`.
 * Never stores keys, pairing data, or logs in the repo root or global home directories.
 */
data class DesktopEnvPaths(val desktopRoot: File) {
    val identityDir: File = File(desktopRoot, "identity")
    val pairingDir: File = File(desktopRoot, "pairing")
    val demoDataDir: File = File(desktopRoot, "demo-data")
    val logsDir: File = File(desktopRoot, "logs")
    val trustStoreFile: File = File(pairingDir, "trusted-devices.json")
    val permissionStoreFile: File = File(pairingDir, "device-permissions.json")
    val remoteOpLedgerFile: File = File(pairingDir, "remote-op-ledger.json")
    val stateFile: File = File(desktopRoot, "gateway-state.json")
    val pidFile: File = File(desktopRoot, "gateway.pid")
    val logFile: File = File(logsDir, "desktop-gateway.log")

    fun ensureDirectories() {
        desktopRoot.mkdirs()
        identityDir.mkdirs()
        pairingDir.mkdirs()
        demoDataDir.mkdirs()
        logsDir.mkdirs()
        DeviceCertificateGenerator.setPosixPermissionsQuietly(identityDir, "rwx------")
        DeviceCertificateGenerator.setPosixPermissionsQuietly(pairingDir, "rwx------")
    }

    companion object {
        fun resolve(overrideRoot: String? = null): DesktopEnvPaths {
            val base = when {
                !overrideRoot.isNullOrBlank() -> File(overrideRoot)
                !System.getenv("PAOS_ENV_ROOT").isNullOrBlank() -> File(System.getenv("PAOS_ENV_ROOT"), "desktop")
                else -> File(System.getProperty("user.dir"), ".dev-env/desktop")
            }
            return DesktopEnvPaths(base.absoluteFile)
        }
    }
}
