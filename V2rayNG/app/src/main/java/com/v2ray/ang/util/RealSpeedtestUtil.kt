package com.v2ray.ang.util

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.core.CoreNativeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import libv2ray.CoreCallbackHandler
import libv2ray.Libv2ray
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit

object RealSpeedtestUtil {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _resultsFlow = MutableStateFlow>(emptyMap())
    val resultsFlow: StateFlow> = _resultsFlow.asStateFlow()

    private const val DL_BYTES = 2_000_000L
    private const val UL_BYTES = 262_144L
    private const val STALL_TIMEOUT_MS = 8000L

    fun updateResult(guid: String, statusText: String) {
        _resultsFlow.update { current -> current + (guid to statusText) }
    }

    fun testSingleAsync(context: Context, guid: String) {
        scope.launch {
            runRealSpeedTest(context.applicationContext, guid)
        }
    }

    fun testBatchAsync(context: Context, guids: List<String>, concurrency: Int = 3) {
        if (guids.isEmpty()) return
        scope.launch {
            val semaphore = Semaphore(concurrency)
            guids.map { guid ->
                async {
                    semaphore.withPermit {
                        runRealSpeedTest(context.applicationContext, guid)
                    }
                }
            }.awaitAll()
        }
    }

    suspend fun runRealSpeedTest(context: Context, guid: String) {
        updateResult(guid, "Starting core...")
        var controller: libv2ray.CoreController? = null
        try {
            CoreNativeManager.initCoreEnv(context)
            val configResult = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
            if (!configResult.status || configResult.content.isBlank()) {
                updateResult(guid, "FAILED: Invalid config")
                return
            }

            val socksPort = Utils.findRandomFreePort()
            val gson = Gson()
            val rootObj = gson.fromJson(configResult.content, JsonObject::class.java)

            val socksInbound = JsonObject().apply {
                addProperty("tag", "speedtest-socks-in")
                addProperty("port", socksPort)
                addProperty("listen", "127.0.0.1")
                addProperty("protocol", "socks")
                add("settings", JsonObject().apply {
                    addProperty("auth", "noauth")
                    addProperty("udp", false)
                })
            }
            val inbounds = JsonArray().apply { add(socksInbound) }
            rootObj.add("inbounds", inbounds)
            val patchedJson = gson.toJson(rootObj)

            controller = Libv2ray.newCoreController(object : CoreCallbackHandler {
                override fun shutdown(): Long = 0L
                override fun startup(): Long = 0L
                override fun onEmitStatus(l: Long, s: String?): Long = 0L
            })
            controller.startLoop(patchedJson, 0)
            kotlinx.coroutines.delay(250)

            val proxy = Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
            val client = OkHttpClient.Builder()
                .proxy(proxy)
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(12, TimeUnit.SECONDS)
                .writeTimeout(12, TimeUnit.SECONDS)
                .callTimeout(35, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build()

            updateResult(guid, "Testing DL...")
            val dlMbps = measureDownload(client)
            if (dlMbps < 0.0) {
                updateResult(guid, "FAILED: DL Stalled/Timeout")
                return
            }

            val dlFormatted = String.format(java.util.Locale.US, "%.2f", dlMbps)
            updateResult(guid, "DL: $dlFormatted Mbps | Testing UL...")
            val ulMbps = try {
                measureUpload(client)
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "RealSpeedtest UL failed for $guid", e)
                0.0
            }
            val safeUlMbps = if (ulMbps < 0.0) 0.0 else ulMbps
            val ulFormatted = String.format(java.util.Locale.US, "%.2f", safeUlMbps)
            updateResult(guid, "DL: $dlFormatted Mbps | UL: $ulFormatted Mbps")
        } catch (e: Exception) {
            LogUtil.e(AppConfig.TAG, "RealSpeedtest failed for $guid", e)
            val msg = e.message?.take(28) ?: "Connection error"
            updateResult(guid, "FAILED: $msg")
        } finally {
            try {
                if (controller?.isRunning == true) {
                    controller.stopLoop()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun measureDownload(client: OkHttpClient): Double {
        val req = Request.Builder()
            .url("https://speed.cloudflare.com/__down?bytes=$DL_BYTES")
            .header("User-Agent", "Mozilla/5.0")
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return -1.0
            val body = resp.body ?: return -1.0
            val source = body.source()
            val buffer = ByteArray(16384)
            var totalRead = 0L
            val startNs = System.nanoTime()
            var lastProgressNs = startNs

            while (true) {
                val read = source.read(buffer)
                val nowNs = System.nanoTime()
                if (read == -1) break
                if (read > 0) {
                    totalRead += read
                    lastProgressNs = nowNs
                } else if ((nowNs - lastProgressNs) / 1_000_000L > STALL_TIMEOUT_MS) {
                    return -1.0
                }
            }
            val elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0
            if (totalRead < 32768L || elapsedSec <= 0.0) return -1.0
            return (totalRead * 8.0) / (elapsedSec * 1_000_000.0)
        }
    }

    private fun measureUpload(client: OkHttpClient): Double {
        val chunk = ByteArray(16384) { 0x41 }
        var writtenBytes = 0L
        val uploadBody = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength(): Long = UL_BYTES
            override fun writeTo(sink: BufferedSink) {
                var written = 0L
                var lastProgressNs = System.nanoTime()
                while (written < UL_BYTES) {
                    val toWrite = minOf(chunk.size.toLong(), UL_BYTES - written).toInt()
                    sink.write(chunk, 0, toWrite)
                    written += toWrite
                    writtenBytes = written
                    val nowNs = System.nanoTime()
                    if ((nowNs - lastProgressNs) / 1_000_000L > STALL_TIMEOUT_MS) {
                        throw IOException("Upload stalled")
                    }
                    lastProgressNs = nowNs
                }
                sink.flush()
            }
        }

        val req = Request.Builder()
            .url("https://speed.cloudflare.com/__up")
            .post(uploadBody)
            .header("User-Agent", "Mozilla/5.0")
            .build()

        val startNs = System.nanoTime()
        return try {
            client.newCall(req).execute().use { resp ->
                val elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0
                if (writtenBytes <= 0L || elapsedSec <= 0.0) return 0.0
                if (!resp.isSuccessful && writtenBytes < 32768L) return 0.0
                (writtenBytes * 8.0) / (elapsedSec * 1_000_000.0)
            }
        } catch (e: IOException) {
            val elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0
            if (writtenBytes >= 32768L && elapsedSec > 0.0) {
                (writtenBytes * 8.0) / (elapsedSec * 1_000_000.0)
            } else {
                0.0
            }
        }
    }
}
