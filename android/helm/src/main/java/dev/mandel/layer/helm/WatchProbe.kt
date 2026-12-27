package dev.mandel.layer.helm

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.ParcelFileDescriptor as Pipe
import android.os.Process
import com.dokar.quickjs.QuickJs
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

private const val WIRE = 4 * 1024 * 1024

private fun Pipe.readJson() =
    Pipe.AutoCloseInputStream(this).use {
        JSONObject(it.readNBytes(WIRE + 1).also { bytes -> require(bytes.size <= WIRE) }.decodeToString(throwOnInvalidSequence = true))
    }

private fun Pipe.send(o: JSONObject) =
    Pipe.AutoCloseOutputStream(this).use { it.write(o.toString().toByteArray().also { bytes -> require(bytes.size <= WIRE) }) }

class ProbeService : Service() {
    private val executor = Executors.newSingleThreadExecutor()
    private val binder =
        object : IWatchProbe.Stub() {
            override fun pid() = Process.myPid()

            override fun evaluate(input: Pipe, output: Pipe) {
                executor.execute {
                    input.use {
                        output.use {
                            val answer =
                                runCatching { runBlocking { WatchProbe.evaluate(input.readJson()) } }
                                    .getOrElse { JSONObject().put("error", "Invalid watch check") }
                            runCatching { output.send(answer) }
                        }
                    }
                }
            }
        }

    override fun onBind(intent: Intent) = binder

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }
}

internal object WatchProbe {
    // The body is compiled separately. It has no lexical access to the wire envelope or host functions.
    suspend fun evaluate(request: JSONObject): JSONObject {
        val js = QuickJs.create(Dispatchers.Default)
        try {
            js.memoryLimit = 16L shl 20
            val prelude =
                """
                (r => {
                  const changes = new Map(), values = new Map(Object.entries(r.scratch || {}))
                  function json(v) {
                    function validate(x, depth) {
                      if (depth > 64) throw Error()
                      if (x === null || typeof x === 'boolean' || typeof x === 'string') return
                      if (typeof x === 'number' && Number.isFinite(x) && !Object.is(x,-0)) return
                      if (typeof x !== 'object' || typeof x.then === 'function' || typeof x.toJSON === 'function') throw Error()
                      if (Array.isArray(x)) {
                        if (Reflect.ownKeys(x).length !== x.length+1) throw Error()
                        for(let i=0;i<x.length;i++) validate(x[i],depth+1)
                      } else {
                        if (![Object.prototype,null].includes(Object.getPrototypeOf(x))) throw Error()
                        for(const k of Reflect.ownKeys(x)) {
                          const d=Object.getOwnPropertyDescriptor(x,k)
                          if(typeof k!=='string'||!d.enumerable||!('value' in d)) throw Error()
                          validate(d.value,depth+1)
                        }
                      }
                    }
                    validate(v,0)
                    return JSON.stringify(v)
                  }
                  if (r.mode === 'screen') {
                    Object.freeze(r.sample.lines)
                    const v = new Function('sample','"use strict";\n'+r.check)(Object.freeze(r.sample))
                    if (v === false || v === null) return '{"triggered":false}'
                    if (v !== true && (typeof v !== 'object' || Array.isArray(v))) throw Error()
                    const value = json(v)
                    if (value.length > 4096) throw Error()
                    return JSON.stringify({triggered:true,value})
                  }
                  const scratch = Object.freeze({
                    keys:()=>Array.from(values.keys()).sort(),
                    get:k=>values.has(k)?JSON.parse(values.get(k)):undefined,
                    put:(k,v)=>{const s=json(v); values.set(k,s); changes.set(k,{key:k,json:s})},
                    remove:k=>{values.delete(k);changes.set(k,{key:k})}
                  })
                  const value = new Function('now','sample','scratch','"use strict";\n'+r.check)(r.now,Object.freeze(r.sample),scratch)
                  return JSON.stringify({triggered:!!value,value:value?json(value):undefined,changes:Array.from(changes.values())})
                })(JSON.parse(${JSONObject.quote(request.toString())}))
            """
            return JSONObject(js.evaluate<String>(prelude)).also {
                if (request.optString("mode") == "screen") require(it.optString("value").toByteArray().size <= 4096)
            }
        } finally {
            js.close()
        }
    }

    internal fun publicAddress(ip: InetAddress): Boolean {
        if (ip.isAnyLocalAddress || ip.isLinkLocalAddress || ip.isLoopbackAddress || ip.isSiteLocalAddress || ip.isMulticastAddress)
            return false
        val b = ip.address.map { it.toInt() and 255 }
        if (b.size == 16) return b[0] in 32..63 &&
            !(b[0] == 32 && (b[1] == 2 || b[1] == 1 && (b[2] < 2 || b[2] == 13 && b[3] == 184)))
        return b[0] in 1..223 &&
            !(b[0] == 100 && b[1] in 64..127) &&
            !(b[0] == 192 && b[1] in setOf(0, 88)) &&
            !(b[0] == 198 && (b[1] in 18..19 || b[1] == 51 && b[2] == 100)) &&
            !(b[0] == 203 && b[1] == 0 && b[2] == 113)
    }

    private suspend fun get(url: String): JSONObject {
        val client =
            OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .callTimeout(8, TimeUnit.SECONDS)
                .dns(
                    object : Dns {
                        override fun lookup(hostname: String) = Dns.SYSTEM.lookup(hostname).also { require(it.all(::publicAddress)) }
                    })
                .build()
        val request = Request.Builder().url(url).get().build()
        // OkHttp may bypass DNS for literal addresses.
        val host = request.url.host
        if (':' in host || host.all { it.isDigit() || it == '.' }) require(publicAddress(InetAddress.getByName(host)))
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    continuation.resumeWith(runCatching {
                        response.use {
                            require(it.code !in 300..399)
                            val body = it.body!!.byteStream().readNBytes(65537)
                            require(body.size <= 65536)
                            JSONObject().put("status", it.code).put("body", body.decodeToString(throwOnInvalidSequence = true))
                        }
                    })
                }
            })
        }
    }

    suspend fun check(app: Context, spec: JobSpec, now: Long, scratch: JSONObject): JSONObject {
        currentCoroutineContext().ensureActive()
        val request =
            JSONObject()
                .put("check", spec.check)
                .put("now", now)
                .put("scratch", scratch)
                .put("sample", spec.url?.let { get(it) } ?: JSONObject.NULL)
        currentCoroutineContext().ensureActive()
        return submit(app, request)
    }

    suspend fun checkScreen(app: Context, check: String, sample: JSONObject): String? {
        val answer = submit(app, JSONObject().put("mode", "screen").put("check", check).put("sample", sample))
        return if (answer.getBoolean("triggered")) answer.getString("value") else null
    }

    private val slot = kotlinx.coroutines.sync.Mutex()

    private suspend fun submit(app: Context, request: JSONObject): JSONObject {
        val owner = Any()
        try {
            withTimeoutOrNull(8000) { slot.lock(owner) } ?: error("Probe busy")
            return transport(app, request)
        } finally {
            if (slot.holdsLock(owner)) slot.unlock(owner)
        }
    }

    private suspend fun transport(app: Context, request: JSONObject): JSONObject {
        val connected = CompletableDeferred<IWatchProbe>()
        val connection =
            object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName, service: IBinder) {
                    connected.complete(IWatchProbe.Stub.asInterface(service))
                }

                override fun onServiceDisconnected(name: ComponentName) {
                    connected.cancel()
                }
            }
        check(app.bindService(Intent(app, ProbeService::class.java), connection, Context.BIND_AUTO_CREATE))
        try {
            val service = withTimeoutOrNull(5000) { connected.await() } ?: error("Probe unavailable")
            val pid = service.pid()
            check(pid > 0 && pid != Process.myPid())
            return watchdog({ Process.killProcess(pid) }) {
                val input = Pipe.createPipe()
                val output = Pipe.createPipe()
                try {
                    service.evaluate(input[0], output[1])
                    input[0].close()
                    output[1].close()
                    input[1].send(request)
                    output[0].readJson().also { require(!it.has("error")) }
                } finally {
                    (input + output).forEach { it.close() }
                }
            }
        } finally {
            app.unbindService(connection)
        }
    }

    suspend fun watchdog(kill: () -> Unit, evaluate: () -> JSONObject): JSONObject =
        withTimeoutOrNull(2000) {
            suspendCancellableCoroutine<JSONObject> { continuation ->
                continuation.invokeOnCancellation { kill() }
                kotlin.concurrent.thread(isDaemon = true, name = "probe-pipe") {
                    try {
                        continuation.resume(evaluate())
                    } catch (e: Exception) {
                        continuation.resumeWithException(e)
                    }
                }
            }
        } ?: error("Probe timeout")
}
