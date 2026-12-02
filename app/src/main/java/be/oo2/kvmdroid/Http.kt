package be.oo2.kvmdroid

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.IOException
import java.net.Socket
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager
import kotlin.coroutines.resumeWithException

enum class RouteKind(val label: String) { Local("Local network"), Tailscale("Tailscale"), ZeroTier("ZeroTier") }

data class Route(val kind: RouteKind, val host: String)

fun Device.routes() = listOf(RouteKind.Local to host, RouteKind.Tailscale to tailscaleHost, RouteKind.ZeroTier to zeroTierHost)
    .filter { it.second.isNotBlank() }.map { Route(it.first, it.second.trim()) }

class Resp(val code: Int, val body: String, val url: HttpUrl) {
    val ok get() = code in 200..299
    val json: JSONObject? get() = runCatching { JSONObject(body) }.getOrNull()
}

/** One HTTP(S) client per route: own cookie store, Origin header, self-signed trust for this host only. */
class KvmHttp(val route: Route, https: Boolean) {
    val base: HttpUrl = "${if (https) "https" else "http"}://${route.host}/".toHttpUrl()
    private val origin = base.toString().trimEnd('/')
    private val cookies = ArrayList<Cookie>()

    private val jar = object : CookieJar {
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = synchronized(this@KvmHttp.cookies) {
            for (c in cookies) { this@KvmHttp.cookies.removeAll { it.name == c.name }; this@KvmHttp.cookies += c }
        }

        override fun loadForRequest(url: HttpUrl) = synchronized(cookies) {
            val now = System.currentTimeMillis()
            cookies.removeAll { it.expiresAt < now }
            cookies.filter { it.matches(url) }
        }
    }

    val client: OkHttpClient = run {
        val tm = trustFor(base.host)
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        val defaultVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(10, TimeUnit.SECONDS)
            .cookieJar(jar)
            .sslSocketFactory(ssl.socketFactory, tm)
            .hostnameVerifier { h, s -> h == base.host || defaultVerifier.verify(h, s) }
            // The observed firmware rejects POSTs without Origin; same value on WebSocket upgrades.
            .addInterceptor { it.proceed(it.request().newBuilder().header("Origin", origin).build()) }
            .build()
    }

    /** Sockets stay open indefinitely; pings detect dead links after network changes. */
    private val wsClient = client.newBuilder().readTimeout(0, TimeUnit.SECONDS).callTimeout(0, TimeUnit.SECONDS)
        .pingInterval(15, TimeUnit.SECONDS).build()

    fun setToken(token: String) = jar.saveFromResponse(
        base, listOf(Cookie.Builder().name("nano-kvm-token").value(token).hostOnlyDomain(base.host).path("/").build())
    )

    suspend fun get(path: String, timeoutMs: Long = 10_000) = call(Request.Builder().url(base.resolve(path)!!).build(), timeoutMs)

    suspend fun post(path: String, json: JSONObject, timeoutMs: Long = 10_000) = call(
        Request.Builder().url(base.resolve(path)!!)
            .post(json.toString().toRequestBody("application/json".toMediaType())).build(), timeoutMs
    )

    private suspend fun call(req: Request, timeoutMs: Long): Resp {
        val c = client.newCall(req)
        c.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS)
        return c.await().use { Resp(it.code, it.body.string(), it.request.url) }
    }

    fun webSocket(path: String, listener: WebSocketListener): WebSocket =
        wsClient.newWebSocket(Request.Builder().url(base.resolve(path)!!).build(), listener)

    fun close() {
        client.dispatcher.cancelAll()
        wsClient.dispatcher.cancelAll()
    }

    companion object {
        /**
         * Probes every route in parallel with GET / (any HTTP answer counts) and returns the most
         * preferred one that answered, plus whether it ended on https after redirects.
         */
        suspend fun select(routes: List<Route>, https: Boolean): Pair<KvmHttp, Boolean>? = coroutineScope {
            val clients = routes.map { KvmHttp(it, https) }
            val probes = clients.map { c -> async { runCatching { c.get("/", 2_500) }.getOrNull() } }
            var picked: Pair<KvmHttp, Boolean>? = null
            for ((i, p) in probes.withIndex()) {
                val r = p.await() ?: continue
                picked = clients[i] to r.url.isHttps
                break
            }
            probes.forEach { it.cancel() }
            clients.filter { it !== picked?.first }.forEach { it.close() }
            picked
        }
    }
}

suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
        override fun onResponse(call: Call, response: Response) = cont.resume(response) { _, _, _ -> response.close() }
    })
}

/** Accepts any certificate presented by [host] (self-signed KVM); platform validation for everyone else. */
private fun trustFor(host: String): X509ExtendedTrustManager {
    val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }
    val def = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    val ext = def as? X509ExtendedTrustManager
    return object : X509ExtendedTrustManager() {
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) {
            if ((socket as? SSLSocket)?.handshakeSession?.peerHost == host) return
            ext?.checkServerTrusted(chain, authType, socket) ?: def.checkServerTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) {
            if (engine?.peerHost == host) return
            ext?.checkServerTrusted(chain, authType, engine) ?: def.checkServerTrusted(chain, authType)
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = def.checkServerTrusted(chain, authType)
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) = def.checkClientTrusted(chain, authType)
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) = def.checkClientTrusted(chain, authType)
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = def.checkClientTrusted(chain, authType)
        override fun getAcceptedIssuers(): Array<X509Certificate> = def.acceptedIssuers
    }
}
