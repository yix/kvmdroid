package be.oo2.kvmdroid

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

data class Found(val ip: String, val https: Boolean, val hostname: String?) {
    val suggestedName get() = hostname?.substringBefore('.')?.takeIf { it.isNotBlank() } ?: "NanoKVM"
}

data class Subnet(val network: Int, val prefix: Int, val self: Int) {
    val label get() = "${ipString(network)}/$prefix"
    fun hosts(): List<Int> {
        val size = 1 shl (32 - prefix)
        return (1 until size - 1).map { network + it }.filter { it != self }
    }
}

fun ipString(v: Int) = "${v ushr 24 and 255}.${v ushr 16 and 255}.${v ushr 8 and 255}.${v and 255}"

/** "Find KVMs": sweeps the Wi-Fi/Ethernet IPv4 subnets for NanoKVMs (design §10). */
object Scanner {
    fun subnets(ctx: Context): List<Subnet> {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION")
        return cm.allNetworks.mapNotNull { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@mapNotNull null
            val lan = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            if (!lan || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) null else cm.getLinkProperties(n)
        }.flatMap { it.linkAddresses }.mapNotNull { la ->
            val a = la.address as? Inet4Address ?: return@mapNotNull null
            val b = a.address
            val ip = (b[0].toInt() and 255 shl 24) or (b[1].toInt() and 255 shl 16) or (b[2].toInt() and 255 shl 8) or (b[3].toInt() and 255)
            val first = ip ushr 24; val second = ip ushr 16 and 255
            if (first == 169 && second == 254) return@mapNotNull null // link-local
            if (first == 100 && second in 64..127) return@mapNotNull null // Tailscale CGNAT
            var prefix = la.prefixLength
            if (prefix >= 31) return@mapNotNull null
            if (prefix < 22) prefix = 24
            val mask = -1 shl (32 - prefix)
            Subnet(ip and mask, prefix, ip)
        }.distinctBy { it.network to it.prefix }
    }

    suspend fun scan(subnets: List<Subnet>, onProgress: (Float) -> Unit): List<Found> = coroutineScope {
        val hosts = subnets.flatMap { it.hosts() }
        val sem = Semaphore(96)
        var done = 0
        hosts.map { ip ->
            async(Dispatchers.IO) {
                sem.withPermit { probe(ipString(ip)) }.also {
                    withContext(Dispatchers.Main) { done++; onProgress(done.toFloat() / hosts.size) }
                }
            }
        }.awaitAll().filterNotNull().sortedBy { f -> f.ip.split('.').fold(0L) { a, p -> a * 256 + p.toLong() } }
    }

    private suspend fun probe(ip: String): Found? = coroutineScope {
        val p443 = async { open(ip, 443) }
        val p80 = async { open(ip, 80) }
        val https = p443.await(); val http = p80.await()
        // HTTPS first: WebSockets don't follow the http→https redirect.
        val useHttps = when {
            https && detect(ip, true) -> true
            http && detect(ip, false) -> false
            else -> return@coroutineScope null
        }
        val name = withTimeoutOrNull(1_500) {
            withContext(Dispatchers.IO) { InetAddress.getByName(ip).canonicalHostName.takeIf { it != ip } }
        }
        Found(ip, useHttps, name)
    }

    private fun open(ip: String, port: Int) = runCatching {
        Socket().use { it.connect(InetSocketAddress(ip, port), 1_200) }
        true
    }.getOrDefault(false)

    /** 401 "unauthorized" (JSON string) or a {code, msg} envelope means NanoKVM. */
    suspend fun detect(ip: String, https: Boolean): Boolean {
        val h = KvmHttp(Route(RouteKind.Local, ip), https)
        return try {
            val r = h.get("/api/vm/info", 3_000)
            if (r.code == 401) r.body.trim() == "\"unauthorized\""
            else r.json?.let { it.opt("code") is Int && it.opt("msg") is String } == true
        } catch (_: Exception) {
            false
        } finally {
            h.close()
        }
    }
}
