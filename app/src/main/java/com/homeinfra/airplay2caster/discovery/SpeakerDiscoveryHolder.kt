package com.homeinfra.airplay2caster.discovery

import android.content.Context

/**
 * Shared process-level speaker discovery manager so MainActivity and QuickPickerActivity
 * reuse the live mDNS cache without duplicate NsdManager scans or blank "Scanning..." delays.
 */
object SpeakerDiscoveryHolder {
    @Volatile
    private var instance: MdnsDiscoveryManager? = null

    fun get(context: Context): MdnsDiscoveryManager {
        val current = instance
        if (current != null) return current
        return synchronized(this) {
            instance ?: MdnsDiscoveryManager(context.applicationContext).also {
                it.startScanning()
                instance = it
            }
        }
    }
}
