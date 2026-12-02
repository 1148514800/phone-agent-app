package com.paos.gateway

import android.content.Context
import com.paos.network.DevicePermissionSnapshot
import com.paos.network.InMemoryDevicePermissionStore
import com.paos.network.InMemoryDeviceTrustStore
import com.paos.network.TrustedPeerDevice
import com.paos.protocol.AapCodec
import kotlinx.serialization.Serializable
import java.io.IOException

@Serializable
private data class StoredPeersList(val peers: List<TrustedPeerDevice> = emptyList())

class SharedPrefsDeviceTrustStore(context: Context) : InMemoryDeviceTrustStore(
    initial = loadPeers(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun persistUpdated(current: List<TrustedPeerDevice>) {
        val raw = AapCodec.json.encodeToString(StoredPeersList.serializer(), StoredPeersList(current))
        val committed = prefs.edit().putString(KEY_PEERS, raw).commit()
        if (!committed) {
            throw IOException("Failed to durably persist trusted device store; mutation rejected (default-deny).")
        }
    }

    companion object {
        private const val PREFS_NAME = "paos_trusted_devices"
        private const val KEY_PEERS = "peers_json"

        private fun loadPeers(prefs: android.content.SharedPreferences): List<TrustedPeerDevice> {
            val raw = prefs.getString(KEY_PEERS, null) ?: return emptyList()
            // Fail closed on corrupt JSON
            return runCatching {
                AapCodec.json.decodeFromString(StoredPeersList.serializer(), raw).peers
            }.getOrDefault(emptyList())
        }
    }
}

class SharedPrefsDevicePermissionStore(context: Context) : InMemoryDevicePermissionStore(
    initial = loadSnapshot(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun persistUpdated(current: DevicePermissionSnapshot) {
        val raw = AapCodec.json.encodeToString(DevicePermissionSnapshot.serializer(), current)
        val committed = prefs.edit().putString(KEY_SNAPSHOT, raw).commit()
        if (!committed) {
            throw IOException("Failed to durably persist device permission store; mutation rejected (default-deny).")
        }
    }

    companion object {
        private const val PREFS_NAME = "paos_device_permissions"
        private const val KEY_SNAPSHOT = "snapshot_json"

        private fun loadSnapshot(prefs: android.content.SharedPreferences): DevicePermissionSnapshot {
            val raw = prefs.getString(KEY_SNAPSHOT, null) ?: return DevicePermissionSnapshot()
            // Fail closed on corrupt JSON
            return runCatching {
                AapCodec.json.decodeFromString(DevicePermissionSnapshot.serializer(), raw)
            }.getOrDefault(DevicePermissionSnapshot())
        }
    }
}
