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
import com.dokar.quickjs.binding.function
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.ProtocolException
import java.net.Proxy
import java.net.UnknownHostException
import java.nio.charset.CharacterCodingException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.*
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

internal class TransientWatchFailure(message: String, cause: Throwable? = null) : Exception(message, cause)

// Dns.lookup runs on OkHttp's dispatcher. Use its checked failure channel, then
// translate this policy rejection before classifying ordinary network failures.
private class PrivateAddress : UnknownHostException("HTTP requires a public address")

internal fun httpFailure(e: IOException): Exception = when (e) {
    is PrivateAddress -> IllegalArgumentException("HTTP requires a public address", e)
    is CharacterCodingException -> IllegalArgumentException("HTTP response is not valid UTF-8", e)
    is SSLException -> IllegalArgumentException("HTTP TLS verification failed", e)
    is ProtocolException, is java.util.zip.ZipException -> IllegalArgumentException("Invalid HTTP response", e)
    is InterruptedIOException -> TransientWatchFailure("HTTP request timed out", e)
    else -> TransientWatchFailure("HTTP connection failed", e)
}

private const val WIRE = 4 * 1024 * 1024

// Length framing allows synchronous observation round trips over the same two pipes.
private fun DataInputStream.readJson(): JSONObject {
    val size = readInt()
    require(size in 1..WIRE)
    return JSONObject(ByteArray(size).also { readFully(it) }.decodeToString(throwOnInvalidSequence = true))
}

private fun DataOutputStream.send(o: JSONObject) {
    val bytes = o.toString().toByteArray()
    require(bytes.size <= WIRE)
    writeInt(bytes.size)
    write(bytes)
}

class ProbeService : Service() {
    private val executor = Executors.newSingleThreadExecutor()
    private val binder =
        object : IWatchProbe.Stub() {
            override fun pid() = Process.myPid()

            override fun evaluate(input: Pipe, output: Pipe) {
                executor.execute {
                    DataInputStream(Pipe.AutoCloseInputStream(input)).use { reader ->
                        DataOutputStream(Pipe.AutoCloseOutputStream(output)).use { writer ->
                            val answer = runCatching {
                                runBlocking {
                                    WatchProbe.evaluate(reader.readJson()) { call ->
                                        writer.send(JSONObject().put("call", call))
                                        reader.readJson().get("result")
                                    }
                                }
                            }.getOrElse { JSONObject().put("error", it.message?.take(512) ?: "Invalid watch check") }
                            runCatching { writer.send(answer) }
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
    // The body is compiled separately. Only live evaluations have an observation bridge.
    suspend fun evaluate(request: JSONObject, observe: suspend (JSONObject) -> Any = { error("No observations") }): JSONObject {
        val js = QuickJs.create(Dispatchers.Default)
        try {
            js.memoryLimit = 16L shl 20
            val live = request.optString("mode") == "live"
            if (live) js.function("_observe") { args ->
                val raw = args.single() as String
                require(raw.length <= 8192)
                JSONObject().put("value", runBlocking { observe(JSONObject(raw)) }).toString()
            }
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
                        for(let i=0;i<x.length;i++) {
                          const d=Object.getOwnPropertyDescriptor(x,i)
                          if(!d || !d.enumerable || !('value' in d)) throw Error()
                          validate(d.value,depth+1)
                        }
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
                  if (r.mode === 'live') {
                    const freeze = x => {
                      if (x && typeof x === 'object') {
                        Object.values(x).forEach(freeze)
                        Object.freeze(x)
                      }
                      return x
                    }
                    const call = args => JSON.parse(_observe(JSON.stringify(args))).value
                    const state = JSON.parse(r.state)
                    const fn = new Function('event','state','ui','http','linux','notifications','"use strict";\n'+r.code)
                    const v = fn(freeze(r.event), state,
                      Object.freeze({snapshot() {
                        if (!r.sample) throw Error('ui.snapshot requires on.screen')
                        return freeze(r.sample)
                      }}),
                      (...args) => {
                        if (args.length !== 1) throw Error('Use http(url) without options')
                        return call({op:'http',url:args[0]})
                      },
                      Object.freeze({read:(path,opts)=>call({op:'read',path,opts}),stat:path=>call({op:'stat',path})}),
                      Object.freeze({recent:(app,limit=5)=>call({op:'recent',app,limit})}))
                    if (v === false) {
                      try { return JSON.stringify({triggered:false,state:json(state)}) }
                      catch (_) { throw Error('Keep state a plain JSON object up to 64 KiB') }
                    }
                    try {
                      if (v !== true && (!v || typeof v !== 'object' || Array.isArray(v))) throw Error()
                      return JSON.stringify({triggered:true,value:json(v)})
                    } catch (_) {
                      throw Error('Explicitly return false, true or a plain JSON object (up to 4 KiB)')
                    }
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
                if (live) {
                    if (it.getBoolean("triggered")) {
                        val value = it.getString("value")
                        require(value.toByteArray().size <= 4096) { "Observation exceeds 4 KiB" }
                        if (value != "true") JSONObject(value)
                    } else {
                        val state = it.getString("state")
                        require(state.toByteArray().size <= 65536) { "Watch state exceeds 64 KiB" }
                        JSONObject(state)
                    }
                }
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

    internal suspend fun get(url: String): JSONObject = get(url, Dns.SYSTEM)

    internal suspend fun get(url: String, dns: Dns): JSONObject = try {
        request(url, dns)
    } catch (e: IOException) {
        throw httpFailure(e)
    }

    internal fun response(code: Int, stream: java.io.InputStream): JSONObject {
        require(code !in 300..399) { "HTTP redirects are not allowed" }
        val body = stream.readNBytes(65537)
        require(body.size <= 65536) { "HTTP response exceeds 64 KiB" }
        return JSONObject().put("status", code).put("body", body.decodeToString(throwOnInvalidSequence = true))
    }

    private suspend fun request(url: String, dns: Dns): JSONObject {
        val client =
            OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .callTimeout(8, TimeUnit.SECONDS)
                .dns(
                    object : Dns {
                        override fun lookup(hostname: String) = dns.lookup(hostname).also {
                            if (!it.all(::publicAddress)) throw PrivateAddress()
                        }
                    })
                .build()
        val request = Request.Builder().url(url).get().build()
        // OkHttp may bypass DNS for literal addresses.
        val host = request.url.host
        if (':' in host || host.all { it.isDigit() || it == '.' }) require(publicAddress(InetAddress.getByName(host))) {
            "HTTP requires a public address"
        }
        return suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    continuation.resumeWithException(e)
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    continuation.resumeWith(runCatching {
                        response.use { WatchProbe.response(it.code, it.body!!.byteStream()) }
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

    private val slot = kotlinx.coroutines.sync.Mutex()

    suspend fun submit(app: Context, request: JSONObject, observe: (suspend (JSONObject) -> Any)? = null): JSONObject {
        val owner = Any()
        try {
            withTimeoutOrNull(8000) { slot.lock(owner) } ?: throw TransientWatchFailure("Probe busy")
            return transport(app, request, observe)
        } finally {
            if (slot.holdsLock(owner)) slot.unlock(owner)
        }
    }

    private suspend fun transport(app: Context, request: JSONObject, observe: (suspend (JSONObject) -> Any)?): JSONObject {
        val connected = CompletableDeferred<IWatchProbe>()
        val connection =
            object : ServiceConnection {
                @Volatile private var disconnected = false

                fun ensureConnected() {
                    if (disconnected) throw TransientWatchFailure("Probe disconnected")
                }

                override fun onServiceConnected(name: ComponentName, service: IBinder) {
                    connected.complete(IWatchProbe.Stub.asInterface(service))
                }

                // After connection, binder death closes the remote pipe ends.
                override fun onServiceDisconnected(name: ComponentName) {
                    disconnected = true
                    connected.completeExceptionally(TransientWatchFailure("Probe disconnected"))
                }

                override fun onBindingDied(name: ComponentName) = onServiceDisconnected(name)
                override fun onNullBinding(name: ComponentName) = onServiceDisconnected(name)
            }
        val bound = try {
            app.bindService(Intent(app, ProbeService::class.java), connection, Context.BIND_AUTO_CREATE)
        } catch (e: RuntimeException) {
            throw TransientWatchFailure("Probe binding failed", e)
        }
        if (!bound) throw TransientWatchFailure("Probe unavailable")
        try {
            val service = withTimeoutOrNull(5000) { connected.await() } ?: throw TransientWatchFailure("Probe unavailable")
            val pid = service.pid()
            check(pid > 0 && pid != Process.myPid())
            val input = Pipe.createPipe()
            var output = emptyArray<Pipe>()
            try {
                output = Pipe.createPipe()
                service.evaluate(input[0], output[1])
                input[0].close()
                output[1].close()
                val writer = DataOutputStream(Pipe.AutoCloseOutputStream(input[1]))
                val reader = DataInputStream(Pipe.AutoCloseInputStream(output[0]))
                // JS can run only between a write and the next reply. Bound these
                // slices separately so network latency never consumes the JS watchdog.
                fun kill() {
                    if (service.asBinder().isBinderAlive) Process.killProcess(pid)
                }
                suspend fun exchange(message: JSONObject): JSONObject {
                    connection.ensureConnected()
                    val reply = watchdog(::kill) {
                        writer.send(message)
                        reader.readJson()
                    }
                    connection.ensureConnected()
                    return reply
                }
                val answer = withTimeoutOrNull(40_000) {
                    var reply = exchange(request)
                    while (reply.has("call")) {
                        val result = try {
                            requireNotNull(observe)(reply.getJSONObject("call"))
                        } catch (e: Throwable) {
                            // Never leave a child running unmonitored after a failed host call.
                            kill()
                            throw e
                        }
                        reply = exchange(JSONObject().put("result", result))
                    }
                    reply
                } ?: error("Watch check exceeded 40 seconds")
                check(!answer.has("error")) { answer.optString("error") }
                return answer
            } finally {
                (input + output).forEach { runCatching { it.close() } }
            }
        } catch (e: android.os.RemoteException) {
            throw TransientWatchFailure("Probe disconnected", e)
        } catch (e: CharacterCodingException) {
            throw IllegalArgumentException("Invalid probe encoding", e)
        } catch (e: IOException) {
            throw TransientWatchFailure("Probe communication failed", e)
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
