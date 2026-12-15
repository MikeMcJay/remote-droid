package com.mikemcjay.remotedroid.server

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import com.mikemcjay.remotedroid.data.DiscoveredHost
import java.net.Inet4Address
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Advertises RemoteDroid's local HTTPS/WSS host via Android NSD (_remotedroid._tcp.) and discovers
 * nearby RemoteDroid hosts on the same hotspot or Wi-Fi LAN for zero-typing Receiver setup.
 */
class HostDiscoveryManager(context: Context) {
    companion object {
        private const val TAG = "HostDiscoveryManager"
        private const val SERVICE_TYPE = "_remotedroid._tcp."
    }

    private val nsdManager: NsdManager? =
        context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager

    private val isAdvertising = AtomicBoolean(false)
    private var registrationListener: NsdManager.RegistrationListener? = null

    private val isDiscovering = AtomicBoolean(false)
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var discoveryCallback: ((List<DiscoveredHost>) -> Unit)? = null

    private val discoveredMap = ConcurrentHashMap<String, DiscoveredHost>()
    private val resolveLock = Any()
    private val pendingResolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolvingActive = false

    fun startAdvertising(port: Int, sourceMode: String) {
        val manager = nsdManager ?: return
        stopAdvertising()

        val info = NsdServiceInfo().apply {
            serviceName = "RemoteDroid-${Build.MODEL}".take(48)
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("source", sourceMode)
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(nsdServiceInfo: NsdServiceInfo) {
                Log.i(TAG, "NSD registered: ${nsdServiceInfo.serviceName} on :$port")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD registration failed ($errorCode)")
                isAdvertising.set(false)
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                isAdvertising.set(false)
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                isAdvertising.set(false)
            }
        }
        registrationListener = listener
        runCatching {
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            isAdvertising.set(true)
        }.onFailure { err ->
            Log.w(TAG, "Unable to advertise NSD service: ${err.message}")
            registrationListener = null
            isAdvertising.set(false)
        }
    }

    fun stopAdvertising() {
        val manager = nsdManager ?: return
        val listener = registrationListener ?: return
        registrationListener = null
        if (isAdvertising.getAndSet(false)) {
            runCatching { manager.unregisterService(listener) }
        }
    }

    fun startDiscovery(onHostsChanged: (List<DiscoveredHost>) -> Unit) {
        val manager = nsdManager ?: return
        stopDiscovery()
        discoveryCallback = onHostsChanged
        discoveredMap.clear()
        onHostsChanged(emptyList())

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.d(TAG, "NSD discovery started")
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (serviceInfo.serviceType?.contains("_remotedroid._tcp") != true) return
                enqueueResolve(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                if (discoveredMap.remove(serviceInfo.serviceName) != null) {
                    notifyHosts()
                }
            }

            override fun onDiscoveryStopped(serviceType: String) {
                isDiscovering.set(false)
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD discovery start failed ($errorCode)")
                isDiscovering.set(false)
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                isDiscovering.set(false)
            }
        }
        discoveryListener = listener
        runCatching {
            manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
            isDiscovering.set(true)
        }.onFailure { err ->
            Log.w(TAG, "Unable to start NSD discovery: ${err.message}")
            discoveryListener = null
            isDiscovering.set(false)
        }
    }

    fun stopDiscovery() {
        val manager = nsdManager
        val listener = discoveryListener
        discoveryListener = null
        discoveryCallback = null
        synchronized(resolveLock) {
            pendingResolveQueue.clear()
            resolvingActive = false
        }
        discoveredMap.clear()
        if (manager != null && listener != null && isDiscovering.getAndSet(false)) {
            runCatching { manager.stopServiceDiscovery(listener) }
        }
    }

    private fun enqueueResolve(serviceInfo: NsdServiceInfo) {
        synchronized(resolveLock) {
            pendingResolveQueue.addLast(serviceInfo)
            if (!resolvingActive) {
                resolvingActive = true
                resolveNextLocked()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun resolveNextLocked() {
        val manager = nsdManager
        val next = if (manager != null && isDiscovering.get()) pendingResolveQueue.pollFirst() else null
        if (next == null) {
            resolvingActive = false
            return
        }
        runCatching {
            manager!!.resolveService(next, object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.d(TAG, "NSD resolve failed for ${serviceInfo.serviceName}: $errorCode")
                    synchronized(resolveLock) { resolveNextLocked() }
                }

                override fun onServiceResolved(resolved: NsdServiceInfo) {
                    val addr = resolved.host
                    val hostIp = when {
                        addr == null || addr.isLoopbackAddress -> null
                        addr is Inet4Address -> addr.hostAddress
                        else -> null
                    }
                    if (!hostIp.isNullOrBlank() && resolved.port > 0) {
                        val sourceAttr = resolved.attributes["source"]
                            ?.toString(Charsets.UTF_8)
                            .orEmpty()
                        discoveredMap[resolved.serviceName] = DiscoveredHost(
                            serviceName = resolved.serviceName,
                            host = hostIp,
                            port = resolved.port,
                            sourceMode = sourceAttr
                        )
                        notifyHosts()
                    }
                    synchronized(resolveLock) { resolveNextLocked() }
                }
            })
        }.onFailure {
            synchronized(resolveLock) { resolveNextLocked() }
        }
    }

    private fun notifyHosts() {
        val sorted = discoveredMap.values.sortedBy { it.serviceName }
        discoveryCallback?.invoke(sorted)
    }
}
