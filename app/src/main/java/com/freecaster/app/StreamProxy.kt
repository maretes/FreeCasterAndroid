package com.freecaster.app

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import org.w3c.dom.Element

/**
 * Small HTTP server on the phone. The Chromecast downloads the video through it,
 * and the phone adds the headers the site needs (Referer, Cookie, User-Agent).
 *
 * Works for any format: addresses keep the site's path (/x/<id>/https/host/path), so relative
 * references in any manifest resolve back into the proxy. Text manifests are recognised by their
 * content, not the URL: HLS and DASH are rewritten precisely, any other text (Smooth Streaming,
 * HDS, JSON playlists…) gets its absolute links wrapped.
 */
object StreamProxy {
    private var server: Server? = null
    /** What a proxied address needs: the site's headers and a Content-Type for generic answers. */
    private data class Target(val headers: Map<String, String>, val mime: String?)
    private val targets = ConcurrentHashMap<String, Target>()
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
    private val uriAttr = Regex("URI=\"([^\"]+)\"")
    private val contentRange = Regex("bytes (\\d+)-(\\d+)/")
    private const val MAX_RESUMES = 6
    /** Bytes looked at to tell a text manifest from video data. */
    private const val SNIFF = 1024L
    /** Larger answers are never treated as manifests. */
    private const val MAX_MANIFEST = 8_000_000L
    private val absoluteLink = Regex("https?:(?://|\\\\/\\\\/)[^\\s\"'<>]+")
    private val namespaceBefore = Regex("(xmlns(:[\\w.-]+)?|schemaLocation)\\s*=\\s*[\"']\\s*$")

    /** DLNA flags: byte seeking (Range) supported, streaming transfer. Samsung TVs require them. */
    const val DLNA_FEATURES = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
    @Volatile private var tunneled: Pair<Int, OkHttpClient>? = null

    /** Always direct, bypassing the tunnel (used for app updates from GitHub). */
    val direct: OkHttpClient get() = http

    /** While the SSH tunnel is on, everything goes through it only (kill switch). */
    fun client(): OkHttpClient {
        val port = SshTunnel.socksPort ?: return http
        tunneled?.let { (p, c) -> if (p == port) return c }
        val c = http.newBuilder()
            .proxy(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port)))
            .build()
        tunneled = port to c
        return c
    }

    @Synchronized
    fun ensureStarted(): Int {
        server?.let { if (it.isAlive) return it.listeningPort }
        val s = Server()
        s.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
        server = s
        return s.listeningPort
    }

    @Synchronized
    fun stop() {
        server?.stop()
        server = null
    }

    /**
     * Returns an address like http://192.168.x.x:port/x/<id>/https/site/path for the Chromecast,
     * a DLNA TV or another player. [mime] replaces a missing or generic Content-Type from the site
     * (TVs reject octet-stream).
     */
    fun proxify(phoneIp: String, target: String, headers: Map<String, String>, mime: String? = null): String {
        val port = ensureStarted()
        val t = Target(headers, mime)
        val id = Integer.toHexString(t.hashCode())
        targets[id] = t
        val origin = "http://$phoneIp:$port"
        val url = target.toHttpUrlOrNull() ?: return origin + localPath(target, id)
        return pathUrl(origin, url, id)
    }

    private fun localPath(target: String, id: String) =
        "/p?h=$id&u=" + URLEncoder.encode(target, "UTF-8")

    /**
     * Path-style address /x/<id>/<scheme>/<host>/<path>: a relative reference inside any manifest
     * (including DASH $Number$ templates the player fills in) resolves back into the proxy.
     */
    private fun pathUrl(origin: String, target: HttpUrl, id: String): String {
        val host = if (target.host.contains(':')) "[${target.host}]" else target.host
        val auth = if (target.port == HttpUrl.defaultPort(target.scheme)) host else "$host:${target.port}"
        // The server decodes the path ('+' would turn into a space), so a literal '+' stays escaped
        return "$origin/x/$id/${target.scheme}/$auth${target.encodedPath.replace("+", "%2B")}" +
            (target.encodedQuery?.let { "?$it" } ?: "")
    }

    /** Attributes of a DASH manifest that hold segment or remote-element addresses. */
    private val mpdUrlAttrs = setOf("media", "initialization", "index", "sourceURL", "href")
    private val mpdUrlElements = setOf("Location", "PatchLocation")

    /**
     * Points every address in a DASH manifest at the proxy: BaseURL elements become absolute proxy
     * addresses (the MPD gets one if it has none) and absolute segment templates are wrapped too.
     * Relative templates then resolve against a proxied BaseURL. Null if it isn't a parseable MPD.
     */
    private fun rewriteMpd(xml: ByteArray, manifest: HttpUrl, origin: String, id: String): ByteArray? {
        val doc = runCatching {
            val f = DocumentBuilderFactory.newInstance()
            f.isNamespaceAware = true
            runCatching { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            f.newDocumentBuilder().parse(ByteArrayInputStream(xml))
        }.getOrNull() ?: return null
        val root = doc.documentElement ?: return null
        if ((root.localName ?: root.nodeName) != "MPD") return null

        fun name(e: Element) = e.localName ?: e.nodeName.substringAfter(':')
        fun childElements(e: Element) =
            (0 until e.childNodes.length).mapNotNull { e.childNodes.item(it) as? Element }
        fun isAbsolute(ref: String) = ref.startsWith("/") || ref.startsWith("http://", true) || ref.startsWith("https://", true)

        fun walk(el: Element, inherited: HttpUrl) {
            val children = childElements(el)
            // The first BaseURL is the one players use for everything below this element
            var base: HttpUrl? = null
            for (c in children) {
                val n = name(c)
                if (n == "BaseURL" || n in mpdUrlElements) {
                    val abs = inherited.resolve(c.textContent.trim()) ?: continue
                    if (n == "BaseURL" && base == null) base = abs
                    c.textContent = pathUrl(origin, abs, id)
                }
            }
            val here = base ?: inherited
            val attrs = el.attributes
            for (i in 0 until attrs.length) {
                val a = attrs.item(i)
                val an = a.localName ?: a.nodeName.substringAfter(':')
                if (an in mpdUrlAttrs && isAbsolute(a.nodeValue.trim())) {
                    here.resolve(a.nodeValue.trim())?.let { a.nodeValue = pathUrl(origin, it, id) }
                }
            }
            for (c in children) if (name(c) != "BaseURL" && name(c) !in mpdUrlElements) walk(c, here)
        }
        walk(root, manifest)

        if (childElements(root).none { name(it) == "BaseURL" }) {
            val tag = root.prefix?.let { "$it:BaseURL" } ?: "BaseURL"
            val b = doc.createElementNS(root.namespaceURI, tag)
            b.textContent = pathUrl(origin, manifest, id)
            root.insertBefore(b, root.firstChild)
        }
        return runCatching {
            val out = ByteArrayOutputStream()
            TransformerFactory.newInstance().newTransformer().transform(DOMSource(doc), StreamResult(out))
            out.toByteArray()
        }.getOrNull()
    }

    /**
     * Any other text manifest: wrap every absolute link (also JSON-escaped https:\/\/…).
     * Relative ones already resolve into the proxy thanks to the path-style address.
     */
    private fun rewriteLinks(text: String, origin: String, id: String): String =
        absoluteLink.replace(text) { m ->
            val before = text.substring(maxOf(0, m.range.first - 60), m.range.first)
            if (namespaceBefore.containsMatchIn(before)) return@replace m.value
            val escaped = m.value.contains("\\/")
            // Trailing punctuation of a sentence or a JSON/XML structure is not part of the link
            val link = m.value.replace("\\/", "/").trimEnd(',', ';', ')', ']', '}', '.')
            val tail = m.value.replace("\\/", "/").removePrefix(link)
            val url = link.toHttpUrlOrNull() ?: return@replace m.value
            val out = pathUrl(origin, url, id) + tail
            if (escaped) out.replace("/", "\\/") else out
        }

    private fun rewritePlaylist(text: String, base: HttpUrl, origin: String, id: String): String {
        fun wrap(ref: String): String =
            base.resolve(ref.trim())?.let { pathUrl(origin, it, id) } ?: ref
        return text.lineSequence().joinToString("\n") { line ->
            val t = line.trim()
            when {
                t.isEmpty() -> line
                t.startsWith("#") -> uriAttr.replace(line) { m -> "URI=\"" + wrap(m.groupValues[1]) + "\"" }
                else -> wrap(t)
            }
        }
    }

    fun request(target: String, headers: Map<String, String>, range: String?): Request {
        val req = Request.Builder().url(target)
        headers.forEach { (k, v) -> req.header(k, v) }
        range?.let { req.header("Range", it) }
        return req.build()
    }

    /** Serves bytes [pos]..[end]; on a read error reopens the stream from [pos]. */
    private class ResumingStream(
        private var cur: InputStream?,
        private var pos: Long,
        private val end: Long,
        private val reopen: (Long) -> InputStream,
    ) : InputStream() {
        private var failures = 0

        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) < 0) -1 else b[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos > end) return -1
            while (true) {
                try {
                    val s = cur ?: reopen(pos).also { cur = it }
                    val n = s.read(b, off, minOf(len.toLong(), end - pos + 1).toInt())
                    if (n < 0) throw IOException("premature end of stream")
                    pos += n
                    failures = 0
                    return n
                } catch (e: IOException) {
                    if (++failures > MAX_RESUMES) throw e
                    cur?.let { runCatching { it.close() } }
                    cur = null
                    try {
                        Thread.sleep(1_000L * failures)
                    } catch (ie: InterruptedException) {
                        throw e
                    }
                }
            }
        }

        override fun close() {
            cur?.let { runCatching { it.close() } }
            cur = null
        }
    }

    private enum class Manifest { HLS, DASH, TEXT }

    /** Tells a manifest from video data by its first bytes; null for binary data (video, segments). */
    private fun manifestKind(head: String, type: String): Manifest? {
        val t = head.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (t.startsWith("#EXTM3U")) return Manifest.HLS
        if (t.contains("<MPD")) return Manifest.DASH
        if (head.any { it == '\u0000' || it == '\uFFFD' }) return null
        val textType = type.startsWith("text/") || type.contains("xml", true) || type.contains("json", true) ||
            type.contains("mpegurl", true) || type.contains("f4m", true)
        val looksText = t.startsWith("<") || t.startsWith("{") || t.startsWith("[") || t.startsWith("#")
        return if (textType || looksText) Manifest.TEXT else null
    }

    private class Status(private val code: Int, private val text: String) : Response.IStatus {
        override fun getDescription() = "$code $text"
        override fun getRequestStatus() = code
    }

    private class Server : NanoHTTPD(null, 0) {
        override fun serve(session: IHTTPSession): Response {
            if (session.method == Method.OPTIONS) return cors(text(200, ""))
            val target: String
            val id: String
            var forcedMime: String? = null
            if (session.uri.startsWith("/x/")) {
                // /x/<id>/<scheme>/<host>/<path>?<query>: the site's own path, so relative links keep working
                val parts = session.uri.removePrefix("/x/").split("/", limit = 4)
                if (parts.size < 3) return cors(text(404, "bad path"))
                val query = session.queryParameterString?.takeIf { it.isNotEmpty() }?.let { "?$it" } ?: ""
                // The path arrives decoded: put back the escapes a URL can't do without
                val path = parts.getOrElse(3) { "" }.replace("%", "%25").replace(" ", "%20")
                target = "${parts[1]}://${parts[2]}/$path$query"
                id = parts[0]
            } else {
                target = session.parameters["u"]?.firstOrNull() ?: return cors(text(404, "no url"))
                id = session.parameters["h"]?.firstOrNull() ?: ""
                forcedMime = session.parameters["m"]?.firstOrNull()
            }
            val t = targets[id]
            val headers = t?.headers ?: emptyMap()
            if (forcedMime == null) forcedMime = t?.mime

            val resp = try {
                client().newCall(request(target, headers, session.headers["range"])).execute()
            } catch (e: Exception) {
                CrashLog.error("PROXY", target, e)
                return cors(text(502, "upstream error: ${e.message}"))
            }
            if (!resp.isSuccessful) CrashLog.error("PROXY", "HTTP ${resp.code} · $target")
            val body = resp.body ?: return cors(text(502, "empty body"))
            val type = resp.header("Content-Type") ?: ""
            val status = Status(resp.code, resp.message.ifEmpty { "OK" })

            val len = body.contentLength()
            val origin = session.headers["host"]?.let { "http://$it" }
            val media = (type.startsWith("video/") || type.startsWith("audio/") || type.startsWith("image/")) &&
                !type.contains("mpegurl", true)
            // A whole (not ranged) answer that may be a manifest: look at its first bytes
            if (resp.code == 200 && session.method != Method.HEAD && origin != null && !media && len <= MAX_MANIFEST) {
                val head = try {
                    val src = body.source()
                    src.request(SNIFF)
                    src.buffer.snapshot(minOf(src.buffer.size, SNIFF).toInt()).utf8()
                } catch (e: IOException) {
                    resp.close()
                    return cors(text(502, "upstream error: ${e.message}"))
                }
                val manifest = manifestKind(head, type)
                if (manifest != null) {
                    val bytes = try {
                        body.bytes()
                    } catch (e: IOException) {
                        resp.close()
                        return cors(text(502, "upstream error: ${e.message}"))
                    }
                    val url = resp.request.url
                    val txt = String(bytes, Charsets.UTF_8)
                    val (out, outType) = when (manifest) {
                        Manifest.HLS -> rewritePlaylist(txt, url, origin, id).toByteArray() to "application/vnd.apple.mpegurl"
                        Manifest.DASH -> (rewriteMpd(bytes, url, origin, id)
                            ?: rewriteLinks(txt, origin, id).toByteArray()) to "application/dash+xml"
                        Manifest.TEXT -> rewriteLinks(txt, origin, id).toByteArray() to
                            type.ifEmpty { forcedMime ?: "text/plain" }
                    }
                    return cors(newFixedLengthResponse(status, outType, ByteArrayInputStream(out), out.size.toLong()))
                }
            }

            val generic = type.isEmpty() || type.startsWith("application/octet-stream") || type.startsWith("binary/")
            val mime = if (generic) forcedMime ?: type.ifEmpty { "video/mp4" } else type
            // TVs often ask with HEAD first: answer with the headers only
            if (session.method == Method.HEAD) {
                resp.close()
                val r = newFixedLengthResponse(status, mime, ByteArrayInputStream(ByteArray(0)), len.coerceAtLeast(0))
                listOf("Content-Range", "Accept-Ranges").forEach { h -> resp.header(h)?.let { r.addHeader(h, it) } }
                return cors(r)
            }
            val stream = resumable(resp, body.byteStream(), len, target, headers)
            val r = if (len >= 0) newFixedLengthResponse(status, mime, stream, len)
            else newChunkedResponse(status, mime, stream)
            listOf("Content-Range", "Accept-Ranges").forEach { h -> resp.header(h)?.let { r.addHeader(h, it) } }
            return cors(r)
        }

        /**
         * If the connection to the site drops mid-video (Wi-Fi, SSH tunnel reconnect),
         * resume from the same byte via Range. The Chromecast doesn't notice.
         */
        private fun resumable(
            resp: okhttp3.Response, first: InputStream, len: Long,
            target: String, headers: Map<String, String>,
        ): InputStream {
            if (len <= 0) return first
            val start = if (resp.code == 206) {
                val m = contentRange.find(resp.header("Content-Range") ?: "") ?: return first
                m.groupValues[1].toLong()
            } else if (resp.code == 200) 0L else return first
            val end = start + len - 1
            return ResumingStream(first, start, end) { from ->
                val r = client().newCall(request(target, headers, "bytes=$from-$end")).execute()
                val ok = r.code == 206 &&
                    contentRange.find(r.header("Content-Range") ?: "")?.groupValues?.get(1)?.toLong() == from
                if (!ok) {
                    r.close()
                    throw IOException("server does not resume (${r.code})")
                }
                r.body!!.byteStream()
            }
        }

        private fun text(code: Int, msg: String): Response {
            val b = msg.toByteArray()
            return newFixedLengthResponse(Status(code, "Status"), NanoHTTPD.MIME_PLAINTEXT, ByteArrayInputStream(b), b.size.toLong())
        }

        private fun cors(r: Response): Response {
            r.addHeader("Access-Control-Allow-Origin", "*")
            r.addHeader("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
            r.addHeader("Access-Control-Allow-Headers", "*")
            r.addHeader("Access-Control-Expose-Headers", "Content-Length, Content-Range, Accept-Ranges")
            r.addHeader("contentFeatures.dlna.org", DLNA_FEATURES)
            r.addHeader("transferMode.dlna.org", "Streaming")
            return r
        }
    }
}
