package dev.mandel.layer.pods.model

import java.io.EOFException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * Classifies feed refresh failures into transient device/network connectivity problems
 * versus genuine per-feed or remote server errors.
 */
enum class RefreshErrorKind {
    /** Device offline, Wi-Fi/5G handoff, DNS failure, timeout, or dropped socket. Ephemeral only. */
    TRANSIENT_CONNECTIVITY,

    /** Genuine feed or server error (HTTP 4xx/5xx, HTML/XML parse error, cleartext policy, TLS cert). */
    PERSISTENT_FEED_ERROR,
}

/**
 * Pure JVM classifier shared by [dev.mandel.layer.pods.refresh.RefreshEngine],
 * [dev.mandel.layer.pods.refresh.FeedRefreshCoordinator], [dev.mandel.layer.pods.db.PodsRepository],
 * and [dev.mandel.layer.pods.ui.Fmt] so backend persistence, startup SQLite cleanup, and UI banner
 * actions always agree on transient vs persistent errors.
 */
object RefreshErrorClassifier {
    private val HTTP_STATUS_CODE = Regex("""(?i)\bHTTP\s+(\d{3})\b""")

    /** Classifies a live exception caught during a feed refresh (inspecting its full cause chain). */
    fun classify(throwable: Throwable): RefreshErrorKind {
        var sawSsl = false
        var cur: Throwable? = throwable
        var depth = 0
        while (cur != null && depth < 10) {
            if (isUnambiguouslyPersistentThrowable(cur)) {
                return RefreshErrorKind.PERSISTENT_FEED_ERROR
            }
            if (cur is UnknownHostException ||
                cur is SocketTimeoutException ||
                cur is NoRouteToHostException ||
                cur is ConnectException ||
                cur is SocketException ||
                cur is InterruptedIOException ||
                cur is EOFException
            ) {
                return RefreshErrorKind.TRANSIENT_CONNECTIVITY
            }
            if (cur is SSLException) {
                sawSsl = true
                val low = cur.message.orEmpty().lowercase(Locale.ROOT)
                if (hasTransientSocketMarker(low)) {
                    return RefreshErrorKind.TRANSIENT_CONNECTIVITY
                }
                // Keep walking cause chain: Conscrypt often wraps SocketException / SocketTimeoutException /
                // EOFException inside SSLHandshakeException when Wi-Fi drops mid-handshake.
            }
            cur = cur.cause
            depth++
        }
        if (sawSsl) {
            return RefreshErrorKind.PERSISTENT_FEED_ERROR
        }
        // Fall back to message inspection across the cause chain.
        cur = throwable
        depth = 0
        while (cur != null && depth < 10) {
            val msg = cur.message
            if (!msg.isNullOrBlank()) {
                val low = msg.lowercase(Locale.ROOT)
                if (isExplicitFeedMessage(low)) return RefreshErrorKind.PERSISTENT_FEED_ERROR
                if (hasTransientConnectivityMarker(low)) return RefreshErrorKind.TRANSIENT_CONNECTIVITY
            }
            cur = cur.cause
            depth++
        }
        return RefreshErrorKind.PERSISTENT_FEED_ERROR
    }

    /** True when [throwable] is unambiguously a feed/server/policy error even if the device later went offline. */
    fun isExplicitFeedError(throwable: Throwable): Boolean {
        var sawSsl = false
        var cur: Throwable? = throwable
        var depth = 0
        while (cur != null && depth < 10) {
            if (isUnambiguouslyPersistentThrowable(cur)) return true
            if (cur is UnknownHostException ||
                cur is SocketTimeoutException ||
                cur is NoRouteToHostException ||
                cur is ConnectException ||
                cur is SocketException ||
                cur is InterruptedIOException ||
                cur is EOFException
            ) {
                return false
            }
            if (cur is SSLException) {
                if (hasTransientSocketMarker(cur.message.orEmpty().lowercase(Locale.ROOT))) return false
                sawSsl = true
            }
            val msg = cur.message
            if (!msg.isNullOrBlank() && isExplicitFeedMessage(msg.lowercase(Locale.ROOT))) return true
            cur = cur.cause
            depth++
        }
        return sawSsl
    }

    /** Classifies a stored or formatted error string (e.g. SQLite `feeds.last_error` or `FeedFetchState.lastFetchError`). */
    fun classify(message: String?): RefreshErrorKind {
        val raw = message?.trim().orEmpty()
        if (raw.isEmpty()) return RefreshErrorKind.PERSISTENT_FEED_ERROR
        val low = raw.lowercase(Locale.ROOT)

        // 1. Explicit feed/server errors always stay persistent (checked first so HTTP 504 Gateway Timeout
        // or an HTML body mentioning "timeout" never gets misclassified as transient).
        if (isExplicitFeedMessage(low)) {
            return RefreshErrorKind.PERSISTENT_FEED_ERROR
        }

        // 2. Transient connectivity / transport failures (including reset/EOF/timeout during TLS handshake).
        if (hasTransientConnectivityMarker(low)) {
            return RefreshErrorKind.TRANSIENT_CONNECTIVITY
        }

        // 3. Remaining TLS / SSL handshake errors without a transient socket marker are persistent cert/TLS errors.
        if ("sslhandshakeexception" in low || "sslexception" in low) {
            return RefreshErrorKind.PERSISTENT_FEED_ERROR
        }

        // 4. Unrecognized errors default to persistent so genuine problems stay visible.
        return RefreshErrorKind.PERSISTENT_FEED_ERROR
    }

    fun isTransientConnectivityError(throwable: Throwable): Boolean =
        classify(throwable) == RefreshErrorKind.TRANSIENT_CONNECTIVITY

    fun isTransientConnectivityError(message: String?): Boolean =
        !message.isNullOrBlank() && classify(message) == RefreshErrorKind.TRANSIENT_CONNECTIVITY

    private fun isUnambiguouslyPersistentThrowable(t: Throwable): Boolean {
        val name = t.javaClass.name
        if (t is SSLPeerUnverifiedException) return true
        if (name.contains("XmlPullParserException") ||
            name.contains("CertificateException") ||
            name.contains("CertPathValidatorException")
        ) {
            return true
        }
        if (t.message.orEmpty().contains("CLEARTEXT", ignoreCase = true)) return true
        return false
    }

    private fun isExplicitFeedMessage(low: String): Boolean {
        if (HTTP_STATUS_CODE.containsMatchIn(low)) return true
        if ("cleartext" in low || "insecure http://" in low) return true
        if (hasHtmlMarker(low) || hasXmlParserMarker(low)) return true
        if ("sslpeerunverifiedexception" in low ||
            "certpathvalidatorexception" in low ||
            "certificateexception" in low ||
            "trust anchor" in low ||
            "chain validation" in low ||
            "hostname" in low && "not verified" in low ||
            "secure connection to the server failed" in low
        ) {
            return true
        }
        if (low == "empty response" || "feed came back empty" in low || low == "show not found") return true
        return false
    }

    private fun hasHtmlMarker(low: String): Boolean =
        "<!doctype html" in low ||
            "<html" in low ||
            "<head" in low ||
            "<body" in low ||
            "<meta " in low ||
            "<script" in low ||
            "text/html" in low ||
            "crossorigin" in low ||
            "preconnect" in low ||
            "stylesheet" in low ||
            "attr.value missing" in low ||
            "not a podcast feed" in low

    private fun hasXmlParserMarker(low: String): Boolean =
        "xmlpullparser" in low ||
            "start_tag" in low ||
            "end_tag" in low ||
            "unexpected token" in low ||
            "unterminated entity" in low ||
            ("unterminated" in low && "xml" in low) ||
            ("expected:" in low && "position:" in low) ||
            "not well-formed" in low ||
            "content is not allowed in prolog" in low ||
            "has an error and can't be read" in low

    private fun hasTransientSocketMarker(low: String): Boolean =
        "connection abort" in low ||
            "connection reset" in low ||
            "timed out" in low ||
            "timeout" in low ||
            "broken pipe" in low ||
            "socket closed" in low ||
            "unexpected end of stream" in low ||
            "econnreset" in low ||
            "econnaborted" in low ||
            "enetunreach" in low ||
            "ehostunreach" in low ||
            "eof" in low && ("handshake" in low || "stream" in low || "ssl" in low)

    private fun hasTransientConnectivityMarker(low: String): Boolean =
        "unknownhostexception" in low ||
            "unable to resolve host" in low ||
            "no address associated with hostname" in low ||
            "network is unreachable" in low ||
            "network unreachable" in low ||
            "no route to host" in low ||
            "noroutetohostexception" in low ||
            "sockettimeoutexception" in low ||
            "connectexception" in low ||
            "failed to connect" in low ||
            "connection refused" in low ||
            "econnrefused" in low ||
            "socketexception" in low ||
            "interruptedioexception" in low ||
            "eofexception" in low ||
            "software caused connection abort" in low ||
            "device offline" in low ||
            "no internet" in low ||
            "check your connection" in low ||
            low == "network error" ||
            "no connection, or the server is unavailable" in low ||
            "the server took too long to respond" in low ||
            "the connection to the server failed" in low ||
            hasTransientSocketMarker(low)
}
