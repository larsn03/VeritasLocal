package com.veritas.localresearch.scraping

import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

class RobotsTxtChecker(baseClient: OkHttpClient? = null) {

    // Network-Interceptor sieht jeden Redirect-Hop (ein Application-Interceptor nur die erste Anfrage)
    private val client: OkHttpClient = (baseClient?.newBuilder() ?: OkHttpClient.Builder())
        .connectTimeout(2500, TimeUnit.MILLISECONDS)
        .readTimeout(2500, TimeUnit.MILLISECONDS)
        .dns(SsrfGuard.safeDns())
        .addInterceptor(SsrfGuard.safeRedirectInterceptor())
        .addNetworkInterceptor(SsrfGuard.safeRedirectInterceptor())
        .build()

    private data class Rule(val pattern: String, val allow: Boolean)
    private data class CachedRules(val rules: List<Rule>, val fetchedAtMs: Long)

    private val cache = ConcurrentHashMap<String, CachedRules>()

    suspend fun isAllowed(url: String): Boolean = withContext(Dispatchers.IO) {
        val parsedUri = runCatching { URI(url) }.getOrNull()
        val androidUri = runCatching { Uri.parse(url) }.getOrNull()

        val host = (parsedUri?.host ?: androidUri?.host)?.lowercase()
            ?.takeIf { it.isNotBlank() } ?: return@withContext false
        val scheme = (parsedUri?.scheme ?: androidUri?.scheme)?.lowercase()
            ?.takeIf { it == "http" || it == "https" } ?: return@withContext false
        if (SsrfGuard.isBlockedHostLiteral(host)) return@withContext false

        val port = parsedUri?.port?.takeIf { it > 0 } ?: androidUri?.port?.takeIf { it > 0 } ?: -1
        val portSuffix = if (port > 0 && !((scheme == "http" && port == 80) || (scheme == "https" && port == 443))) ":$port" else ""
        val originKey = "$scheme://$host$portSuffix"

        val rawPath = parsedUri?.rawPath?.takeIf { it.isNotBlank() }
            ?: androidUri?.encodedPath?.takeIf { it.isNotBlank() }
            ?: "/"
        val query = parsedUri?.rawQuery ?: androidUri?.encodedQuery
        val fullPath = if (query.isNullOrEmpty()) rawPath else "$rawPath?$query"

        val now = System.currentTimeMillis()
        val cached = cache[originKey]
        val rules = if (cached != null && now - cached.fetchedAtMs < CACHE_TTL_MS) {
            cached.rules
        } else {
            val fetched = fetchRules("$originKey/robots.txt")
            if (fetched != null) {
                cache[originKey] = CachedRules(fetched, now)
                fetched
            } else {
                // Transienten Netzwerk-/5xx-Fehler nicht dauerhaft cachen -> Standard: erlaubt
                emptyList()
            }
        }

        evaluateRules(fullPath, rules)
    }

    private suspend fun fetchRules(robotsUrl: String): List<Rule>? {
        return try {
            // Ungueltige Adresse (IllegalArgumentException) im try: zaehlt wie ein Netzwerkfehler
            val req = Request.Builder()
                .url(robotsUrl)
                .header("User-Agent", "VeritasLocalResearch/1.0")
                .build()
            val call = client.newCall(req)
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        val result = runCatching {
                            response.use { resp ->
                                // 5xx nicht als "alles erlaubt" cachen (RFC 9309)
                                if (resp.code >= 500) return@use null
                                if (!resp.isSuccessful) return@use emptyList()
                                val body = resp.body ?: return@use emptyList()
                                val src = body.source()
                                // RFC 9309: hoechstens 500 KiB lesen (Schutz vor Gzip-/OOM-DoS)
                                src.request(MAX_ROBOTS_BYTES)
                                val bytes = src.buffer.readByteArray(minOf(src.buffer.size, MAX_ROBOTS_BYTES))
                                parseRules(String(bytes, Charsets.UTF_8))
                            }
                        }.getOrNull()
                        if (cont.isActive) cont.resume(result)
                    }
                })
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun parseRules(content: String): List<Rule> {
        val wildcardRules = mutableListOf<Rule>()
        val specificRules = mutableListOf<Rule>()

        var inWildcardGroup = false
        var inSpecificGroup = false
        var hasSpecificGroup = false
        var seenRuleInGroup = false

        for (rawLine in content.lineSequence()) {
            val line = rawLine.substringBefore('#').trim()
            if (line.isEmpty()) continue
            val colonIdx = line.indexOf(':')
            if (colonIdx <= 0) continue

            val field = line.substring(0, colonIdx).trim().lowercase()
            val value = line.substring(colonIdx + 1).trim()

            when (field) {
                "user-agent" -> {
                    if (seenRuleInGroup) {
                        inWildcardGroup = false
                        inSpecificGroup = false
                        seenRuleInGroup = false
                    }
                    if (value == "*") {
                        inWildcardGroup = true
                    } else if (value.contains("veritas", ignoreCase = true)) {
                        inSpecificGroup = true
                        hasSpecificGroup = true
                    }
                }
                "disallow", "allow" -> {
                    seenRuleInGroup = true
                    if (value.isEmpty()) continue
                    val rule = Rule(pattern = value, allow = (field == "allow"))
                    if (inSpecificGroup) specificRules.add(rule)
                    if (inWildcardGroup) wildcardRules.add(rule)
                }
            }
        }
        // RFC 9309: Auch ein leeres "Disallow:" unter User-agent: Veritas* ueberschreibt User-agent: *
        return if (hasSpecificGroup) specificRules else wildcardRules
    }

    private fun evaluateRules(path: String, rules: List<Rule>): Boolean {
        if (rules.isEmpty()) return true
        var bestMatchLen = -1
        var bestAllow = true
        for (rule in rules) {
            if (matchesPattern(path, rule.pattern)) {
                val len = rule.pattern.length
                if (len > bestMatchLen || (len == bestMatchLen && rule.allow)) {
                    bestMatchLen = len
                    bestAllow = rule.allow
                }
            }
        }
        return bestAllow
    }

    private fun matchesPattern(path: String, pattern: String): Boolean {
        val endAnchor = pattern.endsWith("$")
        val core = if (endAnchor) pattern.dropLast(1) else pattern
        if ('*' !in core) {
            return if (endAnchor) path == core else path.startsWith(core)
        }
        val parts = core.split('*')
        var pos = 0
        for ((idx, part) in parts.withIndex()) {
            if (part.isEmpty()) continue
            if (idx == 0 && !core.startsWith('*')) {
                if (!path.startsWith(part)) return false
                pos = part.length
            } else {
                val found = path.indexOf(part, startIndex = pos)
                if (found < 0) return false
                pos = found + part.length
            }
        }
        return if (endAnchor) {
            val last = parts.lastOrNull().orEmpty()
            last.isEmpty() || path.endsWith(last)
        } else {
            true
        }
    }

    private companion object {
        const val CACHE_TTL_MS = 10 * 60 * 1000L
        const val MAX_ROBOTS_BYTES = 512L * 1024L
    }
}
