package com.yhirsh.nyxcast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Talks to the Nyx Cast receiver on the Apple TV (port 7788). */
object Tv {
    private const val PREFS = "nyxcast"
    private const val KEY_TV = "tv"
    const val DEFAULT_PORT = 7788

    fun saved(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TV, null)

    fun save(ctx: Context, address: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_TV, address).apply()
    }

    /** "10.0.0.5" → "10.0.0.5:7788"; leaves "host:port" alone. */
    fun normalize(address: String): String {
        val a = address.trim().removePrefix("http://").trimEnd('/')
        return if (a.contains(':')) a else "$a:$DEFAULT_PORT"
    }

    /** Blocking: call off the main thread. Returns the receiver's reply or throws. */
    fun play(address: String, url: String, title: String?): String {
        val body = JSONObject().put("url", url)
        if (!title.isNullOrBlank()) body.put("title", title)
        return request(address, "/play", body.toString())
    }

    fun stop(address: String): String = request(address, "/stop", "{}")

    fun status(address: String): String = request(address, "/", null)

    private fun request(address: String, path: String, json: String?): String {
        val conn = URL("http://${normalize(address)}$path").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 4000
            conn.readTimeout = 5000
            if (json != null) {
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(json.toByteArray()) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            if (code !in 200..299) throw IllegalStateException("TV said $code: $text")
            return text
        } finally {
            conn.disconnect()
        }
    }

    /** Pulls the first http(s) link out of shared text (Share sheets often add a title around it). */
    fun findUrl(text: String?): String? =
        text?.let { Regex("""https?://\S+""").find(it)?.value?.trimEnd(')', ']', '"', '\'', ',', '.') }
}

/** Finds Nyx Cast receivers on the Wi-Fi via Bonjour (_nyxcast._tcp). */
class TvFinder(context: Context, private val onFound: (name: String, address: String) -> Unit) {
    private val appContext = context.applicationContext
    private val nsd = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var listener: NsdManager.DiscoveryListener? = null
    private var lock: WifiManager.MulticastLock? = null

    fun start() {
        if (listener != null) return
        lock = wifi.createMulticastLock("nyxcast").apply { setReferenceCounted(false); acquire() }

        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceLost(service: NsdServiceInfo) {}

            override fun onServiceFound(service: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                nsd.resolveService(service, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                    override fun onServiceResolved(info: NsdServiceInfo) {
                        @Suppress("DEPRECATION")
                        val host = info.host?.hostAddress ?: return
                        if (host.contains(':')) return // skip IPv6 for now
                        onFound(info.serviceName, "$host:${info.port}")
                    }
                })
            }
        }
        listener = l
        nsd.discoverServices("_nyxcast._tcp", NsdManager.PROTOCOL_DNS_SD, l)
    }

    fun stop() {
        listener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        listener = null
        lock?.let { runCatching { it.release() } }
        lock = null
    }
}
