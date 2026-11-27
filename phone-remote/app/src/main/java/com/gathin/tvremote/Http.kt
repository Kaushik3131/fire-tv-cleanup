package com.gathin.tvremote

import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** One HTTP answer. [code] is 0 when nothing answered (refused, timed out, unreachable). */
class Reply(val code: Int, val body: ByteArray = ByteArray(0), val error: IOException? = null) {
    val ok get() = code in 200..299
    val answered get() = code > 0
    val text get() = String(body, Charsets.UTF_8)
}

/**
 * Small blocking HTTP client on HttpURLConnection; call from Dispatchers.IO.
 *
 * The Fire TV's remote service uses a self-signed certificate ("Amazon Lab 126 / Turnstile Server") issued to a
 * hostname while we connect by IP, so normal checks always fail. Instead of trusting anything (as Firehose does),
 * the certificate's public key is remembered when the TV is first paired and must match from then on.
 */
object Http {

    /** SHA-256 of the TV certificate's public key, hex; null while pairing (anything is accepted and recorded). */
    @Volatile var pinnedKey: String? = null
    /** The key seen on the last HTTPS connection, to store after a successful pairing. */
    @Volatile var lastSeenKey: String? = null

    private val trust = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String?) {
            val key = keyHash(chain.first())
            lastSeenKey = key
            val pin = pinnedKey
            if (pin != null && pin != key) throw java.security.cert.CertificateException("TV certificate changed")
        }
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private val tvSsl: SSLContext by lazy {
        SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trust), null) }
    }

    fun keyHash(cert: X509Certificate): String =
        MessageDigest.getInstance("SHA-256").digest(cert.publicKey.encoded).joinToString("") { "%02x".format(it) }

    /**
     * [tv] = true for the Fire TV's own HTTPS service (pinned certificate, host name not checked).
     * Timeouts are short on purpose: a TV that doesn't answer quickly is asleep or away.
     */
    fun request(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        connectMs: Int = 2500,
        readMs: Int = 3000,
        tv: Boolean = false,
    ): Reply {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            if (tv && conn is HttpsURLConnection) {
                // The same factory and verifier objects every time, so the connection pool reuses the open
                // connection: over Tailscale on mobile data a fresh TLS connection costs ~4 round trips (~1 s),
                // a reused one just the request (~250 ms).
                conn.sslSocketFactory = tvSocketFactory
                conn.hostnameVerifier = anyHost
            }
            conn.requestMethod = method
            conn.instanceFollowRedirects = false
            conn.connectTimeout = connectMs
            conn.readTimeout = readMs
            conn.useCaches = false
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (body != null) {
                conn.doOutput = true
                val bytes = body.toByteArray(Charsets.UTF_8)
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
            } else if (method == "POST") {
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(0)
                conn.outputStream.close()
            }
            val code = conn.responseCode
            val stream = if (code >= 400) conn.errorStream else conn.inputStream
            val data = stream?.use { s -> s.readBytes().let { if (it.size > 1_000_000) it.copyOf(1_000_000) else it } }
            // Body read to the end and closed, without disconnect(): the socket goes back to the pool.
            Reply(code, data ?: ByteArray(0))
        } catch (e: SSLException) {
            conn?.disconnect()
            Reply(0, error = e)
        } catch (e: IOException) {
            conn?.disconnect()           // a broken connection must not be reused
            Reply(0, error = e)
        }
    }

    private val tvSocketFactory by lazy { tvSsl.socketFactory }
    private val anyHost = javax.net.ssl.HostnameVerifier { _, _ -> true }
}
