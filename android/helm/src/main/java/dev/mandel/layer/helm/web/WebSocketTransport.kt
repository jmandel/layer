package dev.mandel.layer.helm.web

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process

internal object LocalSocketCdpTransport : CdpTransport {
    override fun connect(timeoutMs: Int): CdpStream {
        val sock = LocalSocket()
        try {
            sock.connect(LocalSocketAddress("webview_devtools_remote_${Process.myPid()}", LocalSocketAddress.Namespace.ABSTRACT))
            sock.soTimeout = timeoutMs
            return object : CdpStream {
                override val input = sock.inputStream
                override val output = sock.outputStream
                override fun upgraded() { sock.soTimeout = 0 }
                override fun close() {
                    runCatching { sock.shutdownInput() }
                    runCatching { sock.shutdownOutput() }
                    runCatching { sock.close() }
                }
            }
        } catch (e: Throwable) {
            sock.close()
            throw e
        }
    }
}
