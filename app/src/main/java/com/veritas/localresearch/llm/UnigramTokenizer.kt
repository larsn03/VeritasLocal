package com.veritas.localresearch.llm

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.Normalizer

/**
 * SentencePiece-Unigram-Tokenizer fuer XLM-RoBERTa-Modelle (multilingual-e5, paraphrase-multilingual),
 * gelesen aus der tokenizer.json von Hugging Face. Bildet den Ablauf der Rust-Bibliothek `tokenizers` nach:
 * Normalisierung (NFKC, mehrfache Leerzeichen), Metaspace mit Praefix, Viterbi ueber die Stueck-Wahrscheinlichkeiten,
 * zusammengefasste Unbekannt-Stuecke, dann <s> ... </s>.
 *
 * Beim ersten Laden entsteht neben der JSON-Datei ein kompakter Binaer-Cache, damit spaetere Starts schnell sind.
 */
class UnigramTokenizer(tokenizerJson: File) : EmbeddingTokenizer {

    private class TrieNode {
        var tokenId: Int = -1
        var children: HashMap<Int, TrieNode>? = null
    }

    private val root = TrieNode()
    private val scores: FloatArray
    private val unkId: Int
    private val bosId: Int
    private val eosId: Int
    override val padId: Long
    private val unkScore: Float
    private val maxPieceLen: Int

    init {
        val cache = File(tokenizerJson.parentFile, tokenizerJson.name + ".bin")
        val srcSize = tokenizerJson.length()
        // Cache gilt nur, wenn Zeitstempel UND Dateigroesse der JSON-Datei zum Kopf des Caches passen
        val (pieces, rawScores) = (if (cache.exists() && cache.lastModified() >= tokenizerJson.lastModified()) {
            runCatching { readCache(cache, srcSize) }.getOrNull()
        } else null) ?: run {
            val parsed = parseVocab(tokenizerJson.readText(Charsets.UTF_8))
            runCatching { writeCache(cache, parsed.first, parsed.second, srcSize) }
            parsed
        }
        val sc = sanitizeScores(rawScores)
        val specialIds = HashMap<String, Int>(8)
        var maxLen = 1
        for (i in pieces.indices) {
            val p = pieces[i]
            if (p in SPECIAL_TOKENS) {
                specialIds.putIfAbsent(p, i)
                // Spezial-Steuertokens (<s>, </s>, <pad>, <unk>, <mask>) duerfen NICHT per Viterbi
                // aus beliebigem Eingabetext gematcht werden (sonst Token-Injection).
                continue
            }
            if (p.isEmpty()) continue
            val cps = p.codePointCount(0, p.length)
            if (cps > MAX_PIECE_LIMIT) continue
            if (cps > maxLen) maxLen = cps
            var node = root
            var idx = 0
            while (idx < p.length) {
                val cp = p.codePointAt(idx)
                idx += Character.charCount(cp)
                val ch = node.children ?: HashMap<Int, TrieNode>(4).also { node.children = it }
                node = ch.getOrPut(cp) { TrieNode() }
            }
            // Erstes Vorkommen gewinnt, wie in der Rust-Bibliothek
            if (node.tokenId < 0) node.tokenId = i
        }
        scores = sc
        maxPieceLen = maxLen.coerceAtMost(MAX_PIECE_LIMIT)
        unkId = specialIds["<unk>"] ?: 3
        bosId = specialIds["<s>"] ?: 0
        eosId = specialIds["</s>"] ?: 2
        padId = (specialIds["<pad>"] ?: 1).toLong()
        var minScore = Float.MAX_VALUE
        for (s in sc) if (s < minScore) minScore = s
        unkScore = (if (minScore == Float.MAX_VALUE) -10f else minScore) - UNK_PENALTY
    }

    override fun tokenize(text: String, maxLength: Int): TokenizedInput {
        if (maxLength <= 0) {
            return TokenizedInput(LongArray(0), LongArray(0), LongArray(0))
        }
        if (maxLength == 1) {
            return TokenizedInput(longArrayOf(bosId.toLong()), longArrayOf(1L), longArrayOf(0L))
        }
        val ids = encode(text)
        val body = ids.take((maxLength - 2).coerceAtLeast(0))
        val all = LongArray(body.size + 2)
        all[0] = bosId.toLong()
        for (i in body.indices) all[i + 1] = body[i].toLong()
        all[all.size - 1] = eosId.toLong()
        return TokenizedInput(
            inputIds = all,
            attentionMask = LongArray(all.size) { 1L },
            tokenTypeIds = LongArray(all.size)
        )
    }

    /** Token-IDs ohne <s> und </s>. */
    fun encode(text: String): List<Int> {
        val cleaned = text.replace(CONTROL_CHARS, "").replace(SPACE_LIKE, " ")
        val normalized = Normalizer.normalize(cleaned, Normalizer.Form.NFKC)
            .replace(MULTI_SPACE, " ")
        if (normalized.isEmpty()) return emptyList()
        val replaced = normalized.replace(" ", META)
        val withPrefix = if (replaced.startsWith(META)) replaced else META + replaced
        val out = ArrayList<Int>(withPrefix.length / 3 + 4)
        var start = 0
        for (i in 1..withPrefix.length) {
            if (i == withPrefix.length || withPrefix[i] == META.first()) {
                if (i > start) viterbi(withPrefix.substring(start, i), out)
                start = i
            }
        }
        return out
    }

    private fun viterbi(word: String, out: MutableList<Int>) {
        val cps = word.codePoints().toArray()
        val n = cps.size
        if (n == 0) return
        val bestScore = FloatArray(n + 1) { Float.NEGATIVE_INFINITY }
        val bestStart = IntArray(n + 1) { -1 }
        val bestId = IntArray(n + 1) { -1 }
        bestScore[0] = 0f
        for (s in 0 until n) {
            if (bestScore[s] == Float.NEGATIVE_INFINITY) continue
            var hasSingle = false
            val maxEnd = minOf(n, s + maxPieceLen)
            var node: TrieNode? = root
            for (e in s + 1..maxEnd) {
                node = node?.children?.get(cps[e - 1]) ?: break
                val id = node.tokenId
                if (id < 0) continue
                if (e == s + 1) hasSingle = true
                val cand = bestScore[s] + scores[id]
                if (cand > bestScore[e]) {
                    bestScore[e] = cand
                    bestStart[e] = s
                    bestId[e] = id
                }
            }
            if (!hasSingle) {
                val cand = bestScore[s] + unkScore
                if (cand > bestScore[s + 1]) {
                    bestScore[s + 1] = cand
                    bestStart[s + 1] = s
                    bestId[s + 1] = unkId
                }
            }
        }
        val rev = ArrayList<Int>()
        var pos = n
        while (pos > 0) {
            val id = bestId[pos]
            if (!(id == unkId && rev.isNotEmpty() && rev.last() == unkId)) rev.add(id)
            pos = bestStart[pos]
        }
        for (i in rev.indices.reversed()) out.add(rev[i])
    }

    private companion object {
        const val META = "▁"
        const val UNK_PENALTY = 10f
        const val MAX_PIECE_LIMIT = 64
        const val MAX_VOCAB_SIZE = 2_000_000
        const val CACHE_MAGIC = 0x554E4732 // "UNG2" (mit Groesse der Quelldatei im Kopf)
        val SPECIAL_TOKENS = setOf("<s>", "</s>", "<pad>", "<unk>", "<mask>")
        val MULTI_SPACE = Regex(" {2,}")
        val CONTROL_CHARS = Regex("[\u0000-\u0008\u000B\u000E-\u001F\u007F]")
        val SPACE_LIKE = Regex("[\t\n\r\u000C\u00A0\u1680\u2000-\u200F\u2028\u2029\u202F\u205F\u3000\uFEFF\uFFFD]")

        /** Liest model.vocab ([["stueck", score], ...]) ohne die ganze JSON-Datei als Baum zu laden. */
        fun parseVocab(json: String): Pair<Array<String>, FloatArray> {
            val len = json.length
            val modelIdx = json.indexOf("\"model\"")
            require(modelIdx >= 0) { "tokenizer.json ohne model" }
            val vocabKey = json.indexOf("\"vocab\"", modelIdx)
            require(vocabKey >= 0) { "tokenizer.json ohne vocab" }
            val openArr = json.indexOf('[', vocabKey)
            require(openArr >= 0) { "tokenizer.json ohne vocab-Array" }
            var i = openArr + 1
            val pieces = ArrayList<String>(260_000)
            val sc = ArrayList<Float>(260_000)
            val sb = StringBuilder()
            while (i < len) {
                while (i < len && (json[i].isWhitespace() || json[i] == ',')) i++
                if (i >= len || json[i] == ']') break
                require(json[i] == '[') { "Unerwartetes Zeichen in vocab" }
                i++
                while (i < len && json[i].isWhitespace()) i++
                require(i < len && json[i] == '"') { "Erwartetes '\"' in vocab" }
                i++
                sb.setLength(0)
                while (i < len && json[i] != '"') {
                    val c = json[i]
                    if (c == '\\') {
                        i++
                        require(i < len) { "Abgebrochene Escape-Sequenz" }
                        when (val esc = json[i]) {
                            'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r')
                            'b' -> sb.append('\b'); 'f' -> sb.append('\u000C')
                            'u' -> {
                                require(i + 4 < len) { "Abgebrochene Unicode-Escape-Sequenz" }
                                sb.append(json.substring(i + 1, i + 5).toInt(16).toChar())
                                i += 4
                            }
                            else -> sb.append(esc)
                        }
                    } else {
                        sb.append(c)
                    }
                    i++
                }
                require(i < len && json[i] == '"') { "Unabgeschlossener String in vocab" }
                i++
                pieces.add(sb.toString())
                while (i < len && (json[i].isWhitespace() || json[i] == ',')) i++
                val numStart = i
                while (i < len && json[i] != ']' && !json[i].isWhitespace()) i++
                require(numStart < i) { "Fehlender Score in vocab" }
                sc.add(json.substring(numStart, i).toFloat())
                while (i < len && json[i] != ']') i++
                require(i < len && json[i] == ']') { "Unabgeschlossener Eintrag in vocab" }
                i++
            }
            return pieces.toTypedArray() to sc.toFloatArray()
        }

        /** NaN und unendliche Scores wuerden Stuecke (und damit Praefixe) im Viterbi verschlucken: durch den kleinsten endlichen Wert ersetzen. */
        fun sanitizeScores(sc: FloatArray): FloatArray {
            var minFinite = Float.MAX_VALUE
            var bad = false
            for (s in sc) {
                if (s.isNaN() || s.isInfinite()) bad = true else if (s < minFinite) minFinite = s
            }
            if (!bad) return sc
            val fill = (if (minFinite == Float.MAX_VALUE) -10f else minFinite) - UNK_PENALTY
            return FloatArray(sc.size) { i -> if (sc[i].isNaN() || sc[i].isInfinite()) fill else sc[i] }
        }

        fun writeCache(file: File, pieces: Array<String>, sc: FloatArray, srcSize: Long) {
            val tmp = File(file.parentFile, file.name + ".tmp")
            DataOutputStream(BufferedOutputStream(tmp.outputStream(), 1 shl 16)).use { out ->
                out.writeInt(CACHE_MAGIC)
                out.writeLong(srcSize)
                out.writeInt(pieces.size)
                for (i in pieces.indices) {
                    out.writeUTF(pieces[i])
                    out.writeFloat(sc[i])
                }
            }
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Exception) {
                tmp.delete()
            }
        }

        fun readCache(file: File, srcSize: Long): Pair<Array<String>, FloatArray> =
            DataInputStream(BufferedInputStream(file.inputStream(), 1 shl 16)).use { inp ->
                require(inp.readInt() == CACHE_MAGIC)
                require(inp.readLong() == srcSize) { "Cache passt nicht zur Dateigroesse" }
                val n = inp.readInt()
                require(n in 1..MAX_VOCAB_SIZE) { "Ungueltige Cache-Groesse: $n" }
                val pieces = Array(n) { "" }
                val sc = FloatArray(n)
                for (i in 0 until n) {
                    pieces[i] = inp.readUTF()
                    sc[i] = inp.readFloat()
                }
                pieces to sc
            }
    }
}
