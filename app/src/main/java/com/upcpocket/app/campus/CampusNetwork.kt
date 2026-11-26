package com.upcpocket.app.campus

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.CancellationSignal
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.InetSocketAddress
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.coroutines.resume

object CampusNetwork {
    const val VPN_PACKAGE = "com.topsec.topsap"
    private const val SCHOOL_HOST = "jwxt.upc.edu.cn"

    internal enum class Access { CAMPUS_WIFI, SCHOOL_VPN, PRIVATE_CAMPUS_ROUTE, UNAVAILABLE }

    suspend fun ready(context: Context): Boolean = access(context) != Access.UNAVAILABLE

    internal suspend fun access(context: Context): Access = withContext(Dispatchers.IO) {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val network = manager.activeNetwork ?: return@withContext Access.UNAVAILABLE
        val capabilities = manager.getNetworkCapabilities(network) ?: return@withContext Access.UNAVAILABLE
        val wifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val vpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        if (!vpn) {
            val ssid = if (wifi) currentSsid(context) else null
            if (wifi && isCampusSsid(ssid)) return@withContext Access.CAMPUS_WIFI
            val hiddenSsid = ssid == null || ssid == WifiManager.UNKNOWN_SSID
            return@withContext if (wifi && hiddenSsid && schoolReachable(context, network, privateOnly = true))
                Access.PRIVATE_CAMPUS_ROUTE else Access.UNAVAILABLE
        }
        val owner = capabilities.ownerUid
        val schoolUid = runCatching { context.packageManager.getApplicationInfo(VPN_PACKAGE, 0).uid }.getOrNull()
        if (owner != Process.INVALID_UID && owner != schoolUid) return@withContext Access.UNAVAILABLE
        val known = (owner != Process.INVALID_UID && owner == schoolUid) ||
            network == CampusNavigationService.confirmedNetwork
        verifiedVpnAccess(known) { privateOnly -> schoolReachable(context, network, privateOnly) }
    }

    internal suspend fun verifiedVpnAccess(known: Boolean, reachable: suspend (privateOnly: Boolean) -> Boolean): Access {
        if (!reachable(!known)) return Access.UNAVAILABLE
        return if (known) Access.SCHOOL_VPN else Access.PRIVATE_CAMPUS_ROUTE
    }
    @Suppress("DEPRECATION")
    private fun currentSsid(context: Context): String? = runCatching {
        context.applicationContext.getSystemService(WifiManager::class.java)?.connectionInfo?.ssid
    }.getOrNull()

    internal fun isCampusSsid(ssid: String?): Boolean = ssid?.removeSurrounding("\"")?.startsWith("UPC") == true

    internal fun privateAddress(address: InetAddress): Boolean =
        address.isSiteLocalAddress || (address.address.size == 16 && (address.address[0].toInt() and 0xfe) == 0xfc)

    internal suspend fun schoolReachable(context: Context, network: Network, privateOnly: Boolean): Boolean = withContext(Dispatchers.IO) {
        val addresses = withTimeoutOrNull(2200L) {
            suspendCancellableCoroutine<List<InetAddress>> { continuation ->
                val signal = CancellationSignal()
                continuation.invokeOnCancellation { signal.cancel() }
                val callback = object : DnsResolver.Callback<List<InetAddress>> {
                    override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                        if (continuation.isActive) continuation.resume(if (rcode == 0) answer else emptyList())
                    }
                    override fun onError(error: DnsResolver.DnsException) {
                        if (continuation.isActive) continuation.resume(emptyList())
                    }
                }
                try {
                    DnsResolver.getInstance().query(network, SCHOOL_HOST, 0, Runnable::run, signal, callback)
                } catch (_: RuntimeException) {
                    if (continuation.isActive) continuation.resume(emptyList())
                }
            }
        }.orEmpty()
        val eligible = addresses.filter { address ->
            !address.isLoopbackAddress && !address.isAnyLocalAddress && !address.isLinkLocalAddress &&
                !address.isMulticastAddress && (!privateOnly || privateAddress(address))
        }
        val deadline = SystemClock.elapsedRealtime() + 3_600L
        val verified = eligible.take(2).any { address ->
            tlsHandshake(network, address, deadline)
        }
        verified && context.getSystemService(ConnectivityManager::class.java).activeNetwork == network
    }

    private fun tlsHandshake(network: Network, address: InetAddress, deadline: Long): Boolean = runCatching {
        fun remaining() = (deadline - SystemClock.elapsedRealtime()).coerceIn(0L, 1800L).toInt()
        val connectTimeout = remaining().takeIf { it > 0 } ?: return false
        network.socketFactory.createSocket().use { tcp ->
            tcp.connect(InetSocketAddress(address, 443), connectTimeout)
            tcp.soTimeout = remaining().takeIf { it > 0 } ?: return false
            val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
            (factory.createSocket(tcp, SCHOOL_HOST, 443, true) as SSLSocket).use { tls ->
                tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                tls.startHandshake()
            }
        }
        true
    }.getOrDefault(false)

    internal fun activeVpn(context: Context): Network? {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        return manager.activeNetwork?.takeIf { network ->
            manager.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }
}
