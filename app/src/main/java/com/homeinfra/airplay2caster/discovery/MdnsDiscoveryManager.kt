package com.homeinfra.airplay2caster.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.Inet4Address
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque

/**
 * Manages mDNS discovery for _airplay._tcp. and _raop._tcp. with a sequential resolve queue
 * (preventing Android NsdManager FAILURE_ALREADY_ACTIVE drops) and IPv4 preference.
 */
class MdnsDiscoveryManager(context: Context) {
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val deduplicator = EndpointDeduplicator()

    private val _speakers = MutableStateFlow<List<SpeakerDevice>>(emptyList())
    val speakers: StateFlow<List<SpeakerDevice>> = _speakers.asStateFlow()

    private var multicastLock: WifiManager.MulticastLock? = null
    private var airplayListener: NsdManager.DiscoveryListener? = null
    private var raopListener: NsdManager.DiscoveryListener? = null
    private var speakerdListener: NsdManager.DiscoveryListener? = null
    private var scanning = false

    private val resolveQueue = ArrayDeque<Pair<String, NsdServiceInfo>>()
    private val pendingResolves = hashSetOf<Pair<String, String>>()
    private val lostRunnables = hashMapOf<Pair<String, String>, Runnable>()
    private val dedupLock = Any()
    private var resolving = false
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val publishRunnable = Runnable {
        val next = synchronized(dedupLock) { deduplicator.snapshot() }
        if (next != _speakers.value) {
            _speakers.value = next
        }
    }

    private fun schedulePublish() {
        mainHandler.removeCallbacks(publishRunnable)
        mainHandler.postDelayed(publishRunnable, 200L)
    }

    fun startScanning() {
        if (scanning) return
        scanning = true
        val lock = wifiManager.createMulticastLock("airplay2caster_mdns").apply {
            setReferenceCounted(false)
            acquire()
        }
        multicastLock = lock

        airplayListener = createDiscoveryListener("_airplay._tcp.")
        raopListener = createDiscoveryListener("_raop._tcp.")
        speakerdListener = createDiscoveryListener("_lithe-speaker._tcp.")
        runCatching { nsdManager.discoverServices("_airplay._tcp.", NsdManager.PROTOCOL_DNS_SD, airplayListener) }
        runCatching { nsdManager.discoverServices("_raop._tcp.", NsdManager.PROTOCOL_DNS_SD, raopListener) }
        runCatching { nsdManager.discoverServices("_lithe-speaker._tcp.", NsdManager.PROTOCOL_DNS_SD, speakerdListener) }
    }

    fun stopScanning() {
        if (!scanning) return
        scanning = false
        synchronized(resolveQueue) {
            resolveQueue.clear()
            pendingResolves.clear()
            resolving = false
        }
        synchronized(lostRunnables) {
            lostRunnables.values.forEach { mainHandler.removeCallbacks(it) }
            lostRunnables.clear()
        }
        mainHandler.removeCallbacksAndMessages(null)
        deduplicator.clear()
        airplayListener?.let { runCatching { nsdManager.stopServiceDiscovery(it) } }
        raopListener?.let { runCatching { nsdManager.stopServiceDiscovery(it) } }
        speakerdListener?.let { runCatching { nsdManager.stopServiceDiscovery(it) } }
        airplayListener = null
        raopListener = null
        speakerdListener = null
        multicastLock?.let { if (it.isHeld) runCatching { it.release() } }
        multicastLock = null
    }

    private fun enqueueResolve(serviceType: String, serviceInfo: NsdServiceInfo) {
        val key = serviceType to serviceInfo.serviceName
        synchronized(resolveQueue) {
            if (!pendingResolves.add(key)) {
                return
            }
            resolveQueue.addLast(serviceType to serviceInfo)
            if (!resolving) {
                resolving = true
                resolveNextLocked()
            }
        }
    }

    private fun resolveNextLocked() {
        val next = resolveQueue.pollFirst()
        if (next == null || !scanning) {
            resolving = false
            return
        }
        val (serviceType, info) = next
        val key = serviceType to info.serviceName
        @Suppress("DEPRECATION")
        runCatching {
            nsdManager.resolveService(info, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    mainHandler.postDelayed({
                        synchronized(resolveQueue) {
                            pendingResolves.remove(key)
                            resolveNextLocked()
                        }
                    }, 40L)
                }

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    handleResolved(serviceType, resolved)
                    mainHandler.postDelayed({
                        synchronized(resolveQueue) {
                            pendingResolves.remove(key)
                            resolveNextLocked()
                        }
                    }, 40L)
                }
            })
        }.onFailure {
            synchronized(resolveQueue) {
                pendingResolves.remove(key)
                resolveNextLocked()
            }
        }
    }

    private fun handleResolved(serviceType: String, resolved: NsdServiceInfo) {
        val hostAddr = pickBestIp(resolved) ?: return
        val txtMap = resolved.attributes.mapValues { (_, v) ->
            v?.let { String(it, StandardCharsets.UTF_8) } ?: ""
        }
        synchronized(dedupLock) {
            deduplicator.upsert(
                RawMdnsEndpoint(
                    serviceType = serviceType,
                    serviceName = resolved.serviceName,
                    host = hostAddr,
                    port = resolved.port,
                    txt = txtMap
                )
            )
        }
        schedulePublish()
    }

    private fun pickBestIp(resolved: NsdServiceInfo): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val addrs = resolved.hostAddresses
            val v4 = addrs.firstOrNull { it is Inet4Address }
            if (v4 != null) return v4.hostAddress
            val any = addrs.firstOrNull()?.hostAddress
            if (any != null) return any.substringBefore('%')
        }
        @Suppress("DEPRECATION")
        val legacy = resolved.host?.hostAddress ?: return null
        return legacy.substringBefore('%')
    }

    private fun createDiscoveryListener(serviceType: String): NsdManager.DiscoveryListener =
        object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                val key = serviceType to serviceInfo.serviceName
                synchronized(lostRunnables) {
                    lostRunnables.remove(key)?.let { mainHandler.removeCallbacks(it) }
                }
                enqueueResolve(serviceType, serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                val key = serviceType to serviceInfo.serviceName
                val runnable = Runnable {
                    synchronized(lostRunnables) {
                        lostRunnables.remove(key)
                    }
                    if (!scanning) return@Runnable
                    synchronized(dedupLock) {
                        deduplicator.removeService(serviceType, serviceInfo.serviceName)
                    }
                    schedulePublish()
                }
                synchronized(lostRunnables) {
                    lostRunnables.put(key, runnable)?.let { mainHandler.removeCallbacks(it) }
                }
                mainHandler.postDelayed(runnable, 2500L)
            }
        }
}
