package com.wuzhu.treedownloader.demo

import android.util.Log
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.Okio
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal object OssNetwork {
    val base = HttpUrl.parse("https://tietie-static-res.oss-cn-hangzhou.aliyuncs.com/games/game/test/")!!
    private const val TAG = "OssTiming"
    private class Batch(val click: Long = System.nanoTime(), val calls: AtomicInteger = AtomicInteger())
    @Volatile private var batch: Batch? = null
    private val active = ConcurrentHashMap<Call, Trace>()
    private val connections = WeakHashMap<Connection, Int>()
    private var nextConnection = 0

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .eventListenerFactory {
            if (it.request().method() == "HEAD") Trace(null)
            else batch?.let(::Trace) ?: EventListener.NONE
        }
        .addInterceptor { chain ->
            val trace = active[chain.call()]
            val response = chain.proceed(chain.request())
            val body = response.body()
            if (trace == null || body == null || !response.isSuccessful || body.contentLength() == 0L) response
            else {
                // In OkHttp 3.11 responseBodyStart fires before the first read can block.
                val source = object : ForwardingSource(body.source()) {
                    private var reported = false
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        val count = super.read(sink, byteCount)
                        if (!reported && count > 0) {
                            reported = true
                            trace.record("body", System.nanoTime())
                        }
                        return count
                    }
                }
                response.newBuilder().body(ResponseBody.create(body.contentType(), body.contentLength(), Okio.buffer(source))).build()
            }
        }.build()

    fun beginBatch() {
        batch = Batch()
    }

    private class Trace(private val batch: Batch?) : EventListener() {
        private var ordinal = 0
        private var start = 0L
        private var connects = 0
        private var connectionId = 0
        private var protocol = ""
        private var code = 0
        private var range = "-"
        private var file = ""

        override fun callStart(call: Call) {
            start = System.nanoTime()
            ordinal = batch?.calls?.incrementAndGet() ?: 0
            if (ordinal <= 4) {
                range = call.request().header("Range") ?: "-"
                file = call.request().url().pathSegments().last()
                if (ordinal > 0) active[call] = this
            }
        }

        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            connects++
        }

        override fun connectionAcquired(call: Call, connection: Connection) {
            if (ordinal > 4) return
            connectionId = synchronized(connections) { connections.getOrPut(connection) { ++nextConnection } }
            protocol = connection.protocol().toString()
        }

        override fun responseHeadersEnd(call: Call, response: Response) {
            code = response.code()
            if (ordinal <= 4) record("headers", System.nanoTime())
        }

        fun record(event: String, now: Long) {
            val callMs = TimeUnit.NANOSECONDS.toMillis(now - start)
            val clickMs = batch?.let { TimeUnit.NANOSECONDS.toMillis(now - it.click) } ?: -1
            Log.i(TAG, "req=$ordinal event=$event code=$code protocol=$protocol conn=$connectionId " +
                "connects=$connects callMs=$callMs clickMs=$clickMs startNs=$start eventNs=$now range=$range file=$file")
        }

        override fun callEnd(call: Call) {
            active.remove(call)
            if (ordinal == 0) Log.i(TAG, "HEAD finished code=$code")
        }
        override fun callFailed(call: Call, ioe: IOException) {
            active.remove(call)
            if (ordinal <= 4) Log.w(TAG, "req=$ordinal failed: ${ioe.message}")
        }
    }
}
