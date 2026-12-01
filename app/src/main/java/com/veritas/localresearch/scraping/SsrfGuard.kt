package com.veritas.localresearch.scraping

import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.URI

/**
 * SSRF-Schutz fuer Web-Scraping & robots.txt: blockiert Loopback, RFC1918-LAN, Link-Local,
 * Multicast und CGNAT bei jeder DNS-Aufloesung und jedem Redirect-Hop.
 * Ein explizit vom Nutzer konfigurierter lokaler SearXNG-Server kann freigeschaltet werden: als Herkunft
 * ("http://127.0.0.1:8888", Schema, Host und Port muessen passen) oder, nur fuer [isAllowedPublicUrl], als blosser Host.
 */
object SsrfGuard {

    fun isPublicAddress(addr: InetAddress): Boolean {
        if (addr.isAnyLocalAddress || addr.isLoopbackAddress || addr.isLinkLocalAddress ||
            addr.isSiteLocalAddress || addr.isMulticastAddress) {
            return false
        }
        val b = addr.address
        return when (b.size) {
            4 -> isPublicIpv4(b, 0)
            16 -> isPublicIpv6(b)
            else -> false
        }
    }

    /** IPv4 ab [o] in [b]: auch fuer in IPv6 eingebettete Adressen (NAT64, 6to4), daher alle privaten Bereiche selbst. */
    private fun isPublicIpv4(b: ByteArray, o: Int): Boolean {
        val b0 = b[o].toInt() and 0xFF
        val b1 = b[o + 1].toInt() and 0xFF
        val b2 = b[o + 2].toInt() and 0xFF
        if (b0 == 0 || b0 == 10 || b0 == 127) return false
        if (b0 == 100 && b1 in 64..127) return false // CGNAT
        if (b0 == 169 && b1 == 254) return false
        if (b0 == 172 && b1 in 16..31) return false
        if (b0 == 192 && b1 == 168) return false
        if (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2)) return false // IETF-Protokolle, Dokumentation
        if (b0 == 198 && (b1 == 18 || b1 == 19)) return false // Benchmark
        if (b0 == 198 && b1 == 51 && b2 == 100) return false // Dokumentation
        if (b0 == 203 && b1 == 0 && b2 == 113) return false // Dokumentation
        if (b0 >= 224) return false // Multicast, reserviert, Broadcast
        return true
    }

    /**
     * Nur Global Unicast (2000::/3). Ausnahme NAT64 (64:ff9b::/96): DNS64 liefert solche Adressen fuer jede reine
     * IPv4-Seite, daher zaehlt die eingebettete IPv4. Gesperrt: Teredo und IETF-Bereich (2001::/23), Dokumentation
     * (2001:db8::/32, 3fff::/20), 6to4 (2002::/16) nur mit oeffentlicher eingebetteter IPv4. Damit fallen auch
     * ::/96 (IPv4-kompatibel), ::ffff:0:0:0/96, 100::/64, fc00::/7, fe80::/10, ff00::/8 und 64:ff9b:1::/48 weg.
     */
    private fun isPublicIpv6(b: ByteArray): Boolean {
        fun word(i: Int) = ((b[2 * i].toInt() and 0xFF) shl 8) or (b[2 * i + 1].toInt() and 0xFF)
        val w0 = word(0)
        val w1 = word(1)
        if (w0 == 0x0064 && w1 == 0xFF9B) {
            return (2..5).all { word(it) == 0 } && isPublicIpv4(b, 12)
        }
        if ((w0 and 0xE000) != 0x2000) return false
        if (w0 == 0x2001 && (w1 < 0x0200 || w1 == 0x0DB8)) return false
        if (w0 == 0x2002) return isPublicIpv4(b, 2)
        if (w0 == 0x3FFF && (w1 and 0xF000) == 0) return false
        return true
    }

    /** Host ohne Klammern, abschliessenden Punkt ("localhost.") und Leerraum, klein geschrieben. */
    fun normalizeHost(host: String): String = host.trim().lowercase().trim('[', ']').trimEnd('.')

    fun isBlockedHostLiteral(host: String): Boolean {
        val h = normalizeHost(host)
        if (h.isEmpty() || h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".internal")) {
            return true
        }
        // IPv6-Literal direkt pruefen ohne DNS
        if (':' in h) {
            val addr = runCatching { InetAddress.getByName(h) }.getOrNull() ?: return true
            return !isPublicAddress(addr)
        }
        // Endet der Name auf eine Zahl, ist es ein IPv4-Versuch: nur "a.b.c.d" dezimal ohne fuehrende Nullen gilt,
        // Formen wie 0x7f000001, 2130706433 oder 0177.0.0.1 lesen Browser und Resolver unterschiedlich
        val labels = h.split('.')
        if (NUMERIC_LABEL.matches(labels.last())) {
            if (labels.size != 4 || labels.any { !CANONICAL_OCTET.matches(it) || it.toInt() > 255 }) return true
            return !isPublicIpv4(ByteArray(4) { labels[it].toInt().toByte() }, 0)
        }
        return false
    }

    /** Herkunft "schema://host:port" (Port immer ausgeschrieben) einer Adresse, oder null. */
    fun originOf(url: String): String? {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return null
        val host = uri.host?.let(::normalizeHost)?.takeIf { it.isNotBlank() } ?: return null
        val port = uri.port.takeIf { it > 0 } ?: if (scheme == "https") 443 else 80
        return "$scheme://$host:$port"
    }

    private fun originOf(url: HttpUrl): String = "${url.scheme}://${normalizeHost(url.host)}:${url.port}"

    /** Host der freigeschalteten Herkunft oder des freigeschalteten Hosts. */
    private fun exemptHost(exempt: String): String =
        if ("://" in exempt) exempt.substringAfter("://").substringBeforeLast(':').let(::normalizeHost) else normalizeHost(exempt)

    fun isAllowedPublicUrl(url: String, allowedHost: () -> String? = { null }): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host?.let(::normalizeHost)?.takeIf { it.isNotBlank() } ?: return false
        val exempt = allowedHost()?.trim()?.takeIf { it.isNotBlank() }
        if (exempt != null) {
            val match = if ("://" in exempt) originOf(url) == exempt.lowercase() else host == normalizeHost(exempt)
            if (match) return true
        }
        return !isBlockedHostLiteral(host)
    }

    /**
     * Wie [isAllowedPublicUrl], loest aber zusaetzlich den Namen auf: jede Adresse muss oeffentlich sein. Fuer Wege
     * ohne [safeDns] (die WebView), damit ein Name wie "router.example" mit privater IP nicht ins Heimnetz fuehrt.
     * Blockiert (DNS-Abfrage), also nie im UI-Thread aufrufen.
     */
    fun resolvesToPublic(url: String): Boolean {
        if (!isAllowedPublicUrl(url)) return false
        val host = runCatching { URI(url).host?.trim('[', ']') }.getOrNull()?.takeIf { it.isNotBlank() } ?: return false
        val addrs = runCatching { InetAddress.getAllByName(host).toList() }.getOrNull() ?: return false
        return addrs.isNotEmpty() && addrs.all(::isPublicAddress)
    }

    /**
     * OkHttp-DNS, das nur oeffentliche IPs zulaesst (ausser fuer den Host einer explizit erlaubten Herkunft wie
     * lokales SearXNG; den Port prueft [safeRedirectInterceptor]). IP-Literale fragt OkHttp hier gar nicht an.
     */
    fun safeDns(allowedOrigin: () -> String? = { null }): Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val exempt = allowedOrigin()?.takeIf { it.isNotBlank() }?.let(::exemptHost)
            val addrs = Dns.SYSTEM.lookup(hostname)
            if (exempt != null && normalizeHost(hostname) == exempt) return addrs
            val pub = addrs.filter(::isPublicAddress)
            if (pub.isEmpty()) throw IOException("Blocked non-public address for host: $hostname")
            return pub
        }
    }

    /**
     * Als Network-Interceptor (addNetworkInterceptor) registrieren: nur dann sieht er jeden Redirect-Hop. Prueft
     * Schema (http/https), Host-Literal und die tatsaechlich verbundene IP (bei direkter Verbindung ohne Proxy).
     * [allowedOrigin]: einzige freigeschaltete Herkunft "schema://host:port"; anderer Port oder anderes Schema
     * desselben Hosts bleibt gesperrt.
     */
    fun safeRedirectInterceptor(allowedOrigin: () -> String? = { null }): Interceptor = Interceptor { chain ->
        val req = chain.request()
        val url = req.url
        if (url.scheme != "http" && url.scheme != "https") {
            throw IOException("Blocked unsupported scheme: ${url.scheme}")
        }
        val exempt = allowedOrigin()?.lowercase()?.takeIf { "://" in it }
        if (exempt == null || originOf(url) != exempt) {
            if (isBlockedHostLiteral(url.host)) {
                throw IOException("Blocked private host: ${url.host}")
            }
            val route = chain.connection()?.route()
            if (route != null && route.proxy.type() == Proxy.Type.DIRECT) {
                val addr = route.socketAddress.address
                if (addr != null && !isPublicAddress(addr)) {
                    throw IOException("Blocked non-public address for host: ${url.host}")
                }
            }
        }
        val resp: Response = chain.proceed(req)
        resp
    }

    private val NUMERIC_LABEL = Regex("^(?:0x[0-9a-f]*|[0-9]+)$")
    private val CANONICAL_OCTET = Regex("^(?:0|[1-9][0-9]{0,2})$")
}
