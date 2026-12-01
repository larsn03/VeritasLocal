package com.veritas.localresearch.scraping

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** SSRF-Schutz: nur IP-Literale und Rechenregeln (ohne DNS), Redirect-Pruefung mit Servern auf 127.0.0.1. */
class SsrfGuardTest {

    private fun ip(literal: String) = InetAddress.getByName(literal)

    @Test
    fun ipv6TransitionRangesUseEmbeddedIpv4() {
        // NAT64: eingebettete IPv4 entscheidet (DNS64 liefert solche Adressen fuer jede reine IPv4-Seite)
        assertTrue(SsrfGuard.isPublicAddress(ip("64:ff9b::5db8:d822"))) // 93.184.216.34
        assertFalse(SsrfGuard.isPublicAddress(ip("64:ff9b::7f00:1"))) // 127.0.0.1
        assertFalse(SsrfGuard.isPublicAddress(ip("64:ff9b::c0a8:101"))) // 192.168.1.1
        assertFalse(SsrfGuard.isPublicAddress(ip("64:ff9b:1::7f00:1")))
        // 6to4
        assertTrue(SsrfGuard.isPublicAddress(ip("2002:5db8:d822::1")))
        assertFalse(SsrfGuard.isPublicAddress(ip("2002:7f00:1::1")))
        assertFalse(SsrfGuard.isPublicAddress(ip("2002:a00:1::1")))
        // IPv4-kompatibel, IPv4-uebersetzt, Teredo, Discard, Dokumentation
        assertFalse(SsrfGuard.isPublicAddress(ip("::127.0.0.1")))
        assertFalse(SsrfGuard.isPublicAddress(ip("::ffff:0:7f00:1")))
        assertFalse(SsrfGuard.isPublicAddress(ip("::ffff:127.0.0.1")))
        assertFalse(SsrfGuard.isPublicAddress(ip("2001:0:4136:e378:8000:63bf:3fff:fdd2")))
        assertFalse(SsrfGuard.isPublicAddress(ip("100::1")))
        assertFalse(SsrfGuard.isPublicAddress(ip("2001:db8::1")))
        assertFalse(SsrfGuard.isPublicAddress(ip("3fff::1")))
        assertFalse(SsrfGuard.isPublicAddress(ip("fd00::1")))
        assertFalse(SsrfGuard.isPublicAddress(ip("fe80::1")))
        // Gewoehnliches Global Unicast bleibt erlaubt
        assertTrue(SsrfGuard.isPublicAddress(ip("2606:4700:4700::1111")))
        assertTrue(SsrfGuard.isPublicAddress(ip("2a00:1450:4001:80b::200e")))
    }

    @Test
    fun ipv4ReservedRanges() {
        for (a in listOf("192.0.0.8", "192.0.2.1", "198.51.100.7", "203.0.113.9", "240.0.0.1", "255.255.255.255", "172.31.0.1")) {
            assertFalse(a, SsrfGuard.isPublicAddress(ip(a)))
        }
        assertTrue(SsrfGuard.isPublicAddress(ip("93.184.216.34")))
        assertTrue(SsrfGuard.isPublicAddress(ip("172.32.0.1")))
    }

    @Test
    fun trailingDotAndNumericHostForms() {
        for (h in listOf("localhost.", "foo.local.", "metadata.google.internal.", "127.0.0.1.", "[::1]",
            "0x7f000001", "0x7f.0.0.1", "2130706433", "0177.0.0.1", "127.1", "127.0.0.01", "1.2.3.256", "example.0x1")) {
            assertTrue(h, SsrfGuard.isBlockedHostLiteral(h))
        }
        for (h in listOf("example.org", "example.org.", "93.184.216.34", "1.1.1.1", "0.example.com", "123abc.de")) {
            assertFalse(h, SsrfGuard.isBlockedHostLiteral(h))
        }
        assertFalse(SsrfGuard.isAllowedPublicUrl("http://0x7f000001:11434/api/tags"))
        assertFalse(SsrfGuard.isAllowedPublicUrl("http://localhost.:8080/"))
        assertFalse(SsrfGuard.isAllowedPublicUrl("http://[64:ff9b::7f00:1]/"))
    }

    @Test
    fun originExemptionMatchesSchemeHostAndPort() {
        assertEquals("http://127.0.0.1:8888", SsrfGuard.originOf("http://127.0.0.1:8888/search?q=x"))
        assertEquals("https://searx.example:443", SsrfGuard.originOf(" https://Searx.Example./ "))
        assertEquals("http://::1:8888", SsrfGuard.originOf("http://[::1]:8888"))
        assertNull(SsrfGuard.originOf("file:///etc/passwd"))
        assertNull(SsrfGuard.originOf(""))
        val origin = { "http://127.0.0.1:8888" }
        assertTrue(SsrfGuard.isAllowedPublicUrl("http://127.0.0.1:8888/search", origin))
        assertFalse(SsrfGuard.isAllowedPublicUrl("http://127.0.0.1:11434/api/tags", origin))
        assertFalse(SsrfGuard.isAllowedPublicUrl("https://127.0.0.1:8888/search", origin))
    }

    /** Minimaler HTTP-Server auf 127.0.0.1, der jede Anfrage mit [response] beantwortet. */
    private fun server(response: (Int) -> String): ServerSocket {
        val socket = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val c = runCatching { socket.accept() }.getOrNull() ?: break
                runCatching {
                    c.use {
                        val reader = it.getInputStream().bufferedReader()
                        while (reader.readLine()?.isNotEmpty() == true) { /* Kopfzeilen ueberlesen */ }
                        it.getOutputStream().write(response(socket.localPort).toByteArray())
                        it.getOutputStream().flush()
                    }
                }
            }
        }
        return socket
    }

    private fun guardedClient(origin: String?): OkHttpClient {
        val guard = SsrfGuard.safeRedirectInterceptor { origin }
        return OkHttpClient.Builder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(2, TimeUnit.SECONDS)
            .dns(SsrfGuard.safeDns { origin })
            .addInterceptor(guard)
            .addNetworkInterceptor(guard)
            .build()
    }

    @Test
    fun redirectFromExemptSearxngToOtherLocalPortIsBlocked() {
        val target = server { "HTTP/1.1 200 OK\r\nContent-Length: 6\r\nConnection: close\r\n\r\nsecret" }
        val searx = server { "HTTP/1.1 302 Found\r\nLocation: http://127.0.0.1:${target.localPort}/\r\nContent-Length: 0\r\nConnection: close\r\n\r\n" }
        try {
            val origin = "http://127.0.0.1:${searx.localPort}"
            val call = guardedClient(origin).newCall(Request.Builder().url("$origin/search?q=x").build())
            try {
                call.execute().use { fail("Redirect ins Heimnetz durchgelassen: ${it.code}") }
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("Blocked"))
            }
        } finally {
            target.close(); searx.close()
        }
    }

    @Test
    fun exemptSearxngItselfAnswersButOthersDoNot() {
        val searx = server { "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}" }
        try {
            val origin = "http://127.0.0.1:${searx.localPort}"
            guardedClient(origin).newCall(Request.Builder().url("$origin/search?q=x&format=json").build()).execute().use {
                assertEquals(200, it.code)
                assertEquals("{}", it.body?.string())
            }
            // Ohne Ausnahme (Client fuer fremde Seiten) bleibt derselbe Server gesperrt
            try {
                guardedClient(null).newCall(Request.Builder().url("$origin/search").build()).execute().use {
                    fail("Lokaler Server ohne Ausnahme erreichbar: ${it.code}")
                }
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("Blocked"))
            }
        } finally {
            searx.close()
        }
    }
}
