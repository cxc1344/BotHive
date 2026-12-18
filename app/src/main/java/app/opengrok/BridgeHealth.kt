package app.opengrok

import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** Used only by the authenticated, numeric loopback transport, never for provider or download URLs. */
internal object BridgeHealth {
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private val healthHttp by lazy {
        client.newBuilder().connectTimeout(1, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS).callTimeout(2, TimeUnit.SECONDS).build()
    }

    private val readyLine = Regex("BRIDGE_READY ([0-9]{1,5})")
    fun readyPort(line: String): Int? = readyLine.matchEntire(line.trim())?.groupValues?.get(1)
        ?.toIntOrNull()?.takeIf { it in 1..65535 }

    fun probe(port: Int, token: String): Boolean {
        require(port in 1..65535 && token.isNotBlank())
        val req = Request.Builder().url("http://127.0.0.1:$port/v1/health")
            .header("Authorization", "Bearer $token").build()
        return healthHttp.newCall(req).execute().use { response ->
            if (!response.isSuccessful) throw IOException("本机健康检查失败")
            val reply = runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrNull()
            reply?.optBoolean("ok") == true && reply.optInt("port") == port
        }
    }

    /** Keep this exact server/port while PRoot settles. Exit, cancellation or a deadline stops probing. */
    fun await(
        port: Int, alive: () -> Boolean, probe: () -> Boolean,
        now: () -> Long = { System.nanoTime() / 1_000_000 },
        pause: (Long) -> Unit = { Thread.sleep(it) },
        timeout: Long = 12_000
    ) {
        require(port in 1..65535)
        val start = now()
        var wait = 100L
        var last = "无效的健康回应"
        var count = 0
        do {
            if (!alive()) throw IOException("CLI 桥在就绪前退出")
            count++
            try {
                if (probe() && alive()) return
            } catch (e: IOException) {
                // Do not include the response, request URL, proxy address or credentials in diagnostics.
                last = e.javaClass.simpleName
            }
            if (!alive()) throw IOException("CLI 桥在就绪前退出")
            val left = timeout - (now() - start)
            if (left <= 0) break
            pause(minOf(wait, left))
            wait = minOf(wait * 2, 1_000L)
        } while (now() - start < timeout)
        throw IOException("本机连接 127.0.0.1:$port 未就绪（$count 次，$last）。请检查系统是否允许本应用访问回环地址")
    }
}
