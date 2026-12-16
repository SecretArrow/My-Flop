package com.flop.airdrop.network

import okhttp3.ConnectionPool
import okhttp3.Credentials
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * Proxy yang sudah dinormalisasi (spec 05 §1): skema http/https/socks4/socks4a/socks5/socks5h.
 * v1.10: [toString] DIREDAKSI — data class default toString membocorkan
 * username/password ke log/interpolasi string. Redaksi: scheme://host:port.
 */
data class ProxySpec(
    val raw: String,
    val scheme: String,
    val host: String,
    val port: Int,
    val username: String? = null,
    val password: String? = null,
) {
    /** Tidak pernah menyertakan kredensial — dipakai log & error message. */
    override fun toString(): String = "$scheme://$host:$port"
}

/**
 * Parsing & normalisasi baris proxy — port dari proxy_utils.js normalizeProxy
 * (spec 05, test vectors terverifikasi).
 */
object ProxyParser {

    private val EXPLICIT_SCHEME = Regex("^\\s*([a-zA-Z0-9]+)://")
    private val DEFAULT_PORTS = mapOf("http" to 80, "https" to 443, "socks" to 1080,
        "socks4" to 1080, "socks4a" to 1080, "socks5" to 1080, "socks5h" to 1080)
    /** Skema yang benar-benar bisa dipakai factory (socks bare tidak bisa connect). */
    private val SUPPORTED_SCHEMES = setOf("http", "https", "socks4", "socks4a", "socks5", "socks5h")

    /**
     * v1.13 (audit 05 P1-5): host ketat — hostname DNS (alnum/./_/-, <= 253)
     * ATAU literal IPv6 (hex+colon, dari bracket [::1]). Menolak karakter
     * asing (`@`, spasi, skema ganda hasil salah-parse) yang membuat koneksi
     * pergi ke server yang tidak diharapkan user. Nama pendek TANPA dot tetap
     * diterima (test vektor "http://a:1" dianggap valid — LAN hostname).
     */
    private val HOST_RE = Regex("^[A-Za-z0-9._-]{1,253}$|^[0-9a-fA-F:]{2,45}$")

    private fun isValidHost(host: String): Boolean =
        host.contains(':') || HOST_RE.matches(host)

    fun normalize(lineRaw: String): ProxySpec? {
        var line = lineRaw.trim().trim('"', '\'')
        if (line.isEmpty() || line.startsWith("#")) return null

        var scheme: String? = null
        val m = EXPLICIT_SCHEME.find(line)
        if (m != null) {
            scheme = m.groupValues[1].lowercase()
            if (scheme !in SUPPORTED_SCHEMES) return null
            line = line.substring(m.value.length)
        }

        // suffix tipe: host:port:SOCKS5
        val suffix = Regex(":(socks[45a-h]*)\\s*$", RegexOption.IGNORE_CASE).find(line)
        if (suffix != null) {
            val s = suffix.groupValues[1].lowercase()
            if (scheme == null) scheme = s
            line = line.substring(0, suffix.range.first)
        }

        var user: String? = null
        var pass: String? = null
        var hostPort = line

        val atIdx = line.lastIndexOf('@')
        if (atIdx >= 0) {
            // user:pass@host:port — userinfo di KIRI @ terakhir, host:port di
            // kanan. "http://host@evil.com:1080" diparse host=evil.com user=host
            // (userinfo eksplisit, bukan host ambigu) — password mengandung ':'
            // tetap utuh karena split hanya pada ':' PERTAMA di userinfo.
            val userinfo = line.substring(0, atIdx)
            hostPort = line.substring(atIdx + 1)
            val c = userinfo.indexOf(':')
            user = if (c >= 0) userinfo.substring(0, c) else userinfo
            pass = if (c >= 0) userinfo.substring(c + 1) else null
        } else {
            // Format 4-kolom host:port:user:pass — password boleh mengandung
            // ':' (v1.13, audit 05 P1-5): "1.2.3.4:1080:u:p:q" → pass="p:q".
            // Syarat: kolom-0 harus tampak seperti host (ada '.' / hex-colon)
            // supaya baris 5-kolom tanpa host valid tidak salah jadi proxy.
            val parts = line.split(':')
            if (parts.size >= 4 && (parts[0].contains('.') || parts[0].contains(':'))) {
                hostPort = "${parts[0]}:${parts[1]}"
                user = parts[2]
                pass = parts.subList(3, parts.size).joinToString(":")
            }
        }

        // Bracket IPv6: [::1]:1080 — lastColon tetap benar (port setelah ']' ),
        // tapi bracket dibuang dari host supaya validasi & koneksi konsisten.
        val lastColon = hostPort.lastIndexOf(':')
        if (lastColon < 0) return null
        val host = hostPort.substring(0, lastColon).removePrefix("[").removeSuffix("]")
        val portStr = hostPort.substring(lastColon + 1)
        val port = portStr.toIntOrNull() ?: return null
        if (host.isBlank() || !isValidHost(host)) return null

        val finalScheme = scheme ?: "http"
        val finalPort = port.takeIf { portStr.isNotEmpty() } ?: (DEFAULT_PORTS[finalScheme] ?: 80)
        return ProxySpec(lineRaw.trim(), finalScheme, host, finalPort, user, pass)
    }

    fun parseFile(lines: List<String>): List<ProxySpec> =
        lines.mapNotNull { normalize(it) }.filter { it.host.isNotBlank() }

    /** Variasi http:// untuk proxy yang ditulis https:// tapi sebenarnya polos. */
    fun httpVariant(p: ProxySpec): ProxySpec? =
        if (p.scheme == "https")
            p.copy(scheme = "http", raw = p.raw.replaceFirst("https://", "http://", ignoreCase = true))
        else null
}

/**
 * Socket SOCKS dengan handshake manual byte-level (socks4/4a/5/5h, spec 05 §1).
 * Dipakai lewat SocksSocketFactory: OkHttp meminta koneksi -> factory membuka
 * socket ke proxy, handshake, lalu socket tunnel dipakai OkHttp untuk TLS/HTTP.
 */
open class SocksSocket(private val spec: ProxySpec) : Socket() {

    @Throws(IOException::class)
    fun connectProxy(targetHost: String, targetPort: Int, timeoutMs: Int) {
        connect(InetSocketAddress(spec.host, spec.port), timeoutMs)
        try {
            tcpNoDelay = true
            when {
                spec.scheme == "socks5" || spec.scheme == "socks5h" ->
                    handshake5(targetHost, targetPort, resolveRemote = spec.scheme == "socks5h")
                spec.scheme == "socks4" || spec.scheme == "socks4a" ->
                    handshake4(targetHost, targetPort, resolveRemote = spec.scheme == "socks4a")
                else -> throw IllegalArgumentException("bukan socks: ${spec.scheme}")
            }
        } catch (e: Exception) {
            try { close() } catch (_: Exception) {}
            throw e
        }
    }

    private fun handshake5(host: String, port: Int, resolveRemote: Boolean) {
        val out = getOutputStream()
        val inp = getInputStream()
        val user = spec.username
        out.write(if (user != null) byteArrayOf(5, 2, 0, 2) else byteArrayOf(5, 1, 0))
        out.flush()
        val ver = inp.read(); val method = inp.read()
        if (ver != 5) throw IOException("SOCKS5: versi salah $ver")
        if (method == 2) {
            val u = (user ?: "").toByteArray(Charsets.UTF_8)
            val pw = (spec.password ?: "").toByteArray(Charsets.UTF_8)
            val auth = ByteArray(3 + u.size + pw.size)
            auth[0] = 1
            auth[1] = u.size.toByte()
            System.arraycopy(u, 0, auth, 2, u.size)
            auth[2 + u.size] = pw.size.toByte()
            System.arraycopy(pw, 0, auth, 3 + u.size, pw.size)
            out.write(auth)
            out.flush()
            val v = inp.read(); val st = inp.read()
            if (v != 1 || st != 0) throw IOException("SOCKS5: auth gagal")
        } else if (method != 0) throw IOException("SOCKS5: method tak didukung $method")

        val hostBytes = host.toByteArray(Charsets.UTF_8)
        val req = if (resolveRemote) {
            ByteArray(7 + hostBytes.size).also {
                it[0] = 5; it[1] = 1; it[2] = 0; it[3] = 3; it[4] = hostBytes.size.toByte()
                System.arraycopy(hostBytes, 0, it, 5, hostBytes.size)
                it[5 + hostBytes.size] = (port ushr 8).toByte()
                it[6 + hostBytes.size] = (port and 0xFF).toByte()
            }
        } else {
            val addr = InetAddress.getByName(host).address
            ByteArray(10).also {
                it[0] = 5; it[1] = 1; it[2] = 0; it[3] = 1
                System.arraycopy(addr, 0, it, 4, 4)
                it[8] = (port ushr 8).toByte()
                it[9] = (port and 0xFF).toByte()
            }
        }
        out.write(req)
        out.flush()
        val rver = inp.read(); val rep = inp.read()
        if (rver != 5 || rep != 0) throw IOException("SOCKS5: connect gagal rep=$rep")
        inp.read() // RSV
        val atyp = inp.read()
        val skip = when (atyp) { 1 -> 4; 3 -> inp.read() + 2; 4 -> 16; else -> 2 }
        readFully(inp, skip)
    }

    private fun handshake4(host: String, port: Int, resolveRemote: Boolean) {
        val out = getOutputStream()
        val inp = getInputStream()
        val user = (spec.username ?: "").toByteArray(Charsets.UTF_8)
        val req: ByteArray
        if (resolveRemote) {
            val hostBytes = host.toByteArray(Charsets.UTF_8)
            req = ByteArray(8 + user.size + 1 + hostBytes.size + 1).also {
                it[0] = 4; it[1] = 1
                it[2] = (port ushr 8).toByte(); it[3] = (port and 0xFF).toByte()
                it[4] = 0; it[5] = 0; it[6] = 0; it[7] = 1
                System.arraycopy(user, 0, it, 8, user.size)
                var o = 8 + user.size
                it[o] = 0
                System.arraycopy(hostBytes, 0, it, o + 1, hostBytes.size)
                it[o + 1 + hostBytes.size] = 0
            }
        } else {
            val addr = InetAddress.getByName(host).address
            req = ByteArray(8 + user.size + 1).also {
                it[0] = 4; it[1] = 1
                it[2] = (port ushr 8).toByte(); it[3] = (port and 0xFF).toByte()
                System.arraycopy(addr, 0, it, 4, 4)
                System.arraycopy(user, 0, it, 8, user.size)
                it[8 + user.size] = 0
            }
        }
        out.write(req)
        out.flush()
        val v = inp.read(); val cd = inp.read()
        if (v != 0 || cd != 90) throw IOException("SOCKS4: connect gagal cd=$cd")
        readFully(inp, 6)
    }

    private fun readFully(inp: java.io.InputStream, n: Int) {
        var read = 0
        val buf = ByteArray(n.coerceAtLeast(1))
        while (read < n) {
            val r = inp.read(buf, 0, n - read)
            if (r < 0) throw IOException("SOCKS: EOF")
            read += r
        }
    }
}

/**
 * SocketFactory SOCKS: createSocket() tanpa argumen mengembalikan TunnelSocket
 * yang mengintercept connect(endpoint) untuk melakukan handshake ke target.
 */
class SocksSocketFactory(private val spec: ProxySpec) : SocketFactory() {

    private class TunnelSocket(private val spec: ProxySpec) : SocksSocket(spec) {
        override fun connect(endpoint: java.net.SocketAddress?, timeout: Int) {
            val addr = endpoint as? InetSocketAddress
                ?: throw IOException("SOCKS: target tidak dikenal")
            val host = addr.hostName ?: addr.address?.hostAddress
                ?: throw IOException("SOCKS: host kosong")
            connectProxy(host, addr.port, timeout)
        }
    }

    override fun createSocket(): Socket = TunnelSocket(spec)

    override fun createSocket(host: String, port: Int): Socket =
        TunnelSocket(spec).also { it.connectProxy(host, port, 15_000) }

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        createSocket(host, port)

    override fun createSocket(host: InetAddress, port: Int): Socket =
        createSocket(host.hostAddress, port)

    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket =
        createSocket(host.hostAddress, port)
}

/**
 * Factory OkHttpClient per-proxy. HTTP proxy via java.net.Proxy + proxyAuthenticator;
 * SOCKS via SocksSocketFactory (handshake manual, remote DNS untuk 5h/4a).
 */
object HttpClientFactory {

    fun build(spec: ProxySpec?, connectTimeoutSec: Long, callTimeoutSec: Long): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(connectTimeoutSec, TimeUnit.SECONDS)
            .callTimeout(callTimeoutSec, TimeUnit.SECONDS)
            .readTimeout(callTimeoutSec, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
            .retryOnConnectionFailure(true)

        if (spec == null) return builder.build()

        return when {
            spec.scheme == "http" || spec.scheme == "https" -> {
                builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(spec.host, spec.port)))
                if (spec.username != null) {
                    val cred = Credentials.basic(spec.username, spec.password ?: "")
                    builder.proxyAuthenticator { _: okhttp3.Route?, response: Response ->
                        // v1.17.1 (uji runtime 2026-12-16): bila request yang DITOLAK sudah
                        // membawa cred ini (407 ulang setelah retry berkredensial), berarti
                        // kredensial salah → null = menyerah. Tanpa ini okhttp mengulang
                        // kredensial sama 21x ("Too many follow-up requests: 21") —
                        // menghantam gateway 21 kali per request bila user/pass salah.
                        if (response.request.header("Proxy-Authorization") == cred) null
                        else response.request.newBuilder()
                            .header("Proxy-Authorization", cred)
                            .build()
                    }
                }
                builder.build()
            }
            spec.scheme.startsWith("socks") -> {
                builder.socketFactory(SocksSocketFactory(spec))
                builder.build()
            }
            else -> builder.build()
        }
    }
}
