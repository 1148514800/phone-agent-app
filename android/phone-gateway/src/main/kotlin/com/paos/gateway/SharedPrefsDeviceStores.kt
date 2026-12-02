package com.paos.gateway

import android.content.Context
import com.paos.network.DevicePermissionSnapshot
import com.paos.network.InMemoryDevicePermissionStore
import com.paos.network.InMemoryDeviceTrustStore
import com.paos.network.TrustedPeerDevice
import com.paos.protocol.AapCodec
import kotlinx.serialization.Serializable

@Serializable
private data class StoredPeersList(val peers: List<TrustedPeerDevice> = emptyList())

class SharedPrefsDeviceTrustStore(context: Context) : InMemoryDeviceTrustStore(
    initial = loadPeers(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun onMutated(current: List<TrustedPeerDevice>) {
        val raw = AapCodec.json.encodeToString(StoredPeersList.serializer(), StoredPeersList(current))
        prefs.edit().putString(KEY_PEERS, raw).apply()
    }

    companion object {
        private const val PREFS_NAME = "paos_trusted_devices"
        private const val KEY_PEERS = "peers_json"

        private fun loadPeers(prefs: android.content.SharedPreferences): List<TrustedPeerDevice> {
            val raw = prefs.getString(KEY_PEERS, null) ?: return emptyList()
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

    override fun onMutated(current: DevicePermissionSnapshot) {
        val raw = AapCodec.json.encodeToString(DevicePermissionSnapshot.serializer(), current)
        prefs.edit().putString(KEY_SNAPSHOT, raw).apply()
    }

    companion object {
        private const val PREFS_NAME = "paos_device_permissions"
        private const val KEY_SNAPSHOT = "snapshot_json"

        private fun loadSnapshot(prefs: android.content.SharedPreferences): DevicePermissionSnapshot {
            val raw = prefs.getString(KEY_SNAPSHOT, null) ?: return DevicePermissionSnapshot()
            return runCatching {
                AapCodec.json.decodeFromString(DevicePermissionSnapshot.serializer(), raw)
            }.getOrDefault(DevicePermissionSnapshot())
        }
    }
}
