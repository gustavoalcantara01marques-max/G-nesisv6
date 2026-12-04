package com.prompt3d.app

import java.util.Locale
import java.util.regex.Pattern

/**
 * Tokenizador BPE do CLIP (o mesmo do Stable Diffusion 1.x), em Kotlin puro.
 * vocab: um token por linha, na ordem dos ids. merges: um par por linha, por prioridade.
 */
class ClipTokenizer(vocabLines: List<String>, mergeLines: List<String>) {
    private val encoder = HashMap<String, Int>(vocabLines.size * 2)
    private val ranks = HashMap<String, Int>(mergeLines.size * 2)
    private val cache = HashMap<String, List<String>>()
    private val byteEncoder = bytesToUnicode()

    val bos: Int
    val eos: Int
    val maxLength = 77

    init {
        vocabLines.forEachIndexed { i, t -> if (t.isNotEmpty()) encoder[t] = i }
        mergeLines.forEachIndexed { i, m -> if (m.isNotBlank()) ranks[m] = i }
        bos = encoder.getValue("<|startoftext|>")
        eos = encoder.getValue("<|endoftext|>")
    }

    fun encode(text: String): IntArray {
        val nfc = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFC)
        val clean = nfc.trim().split(WHITESPACE).filter { it.isNotEmpty() }
            .joinToString(" ").lowercase(Locale.ROOT)
        val ids = ArrayList<Int>()
        val m = PATTERN.matcher(clean)
        while (m.find()) {
            val piece = m.group()
            val mapped = StringBuilder()
            for (b in piece.toByteArray(Charsets.UTF_8)) mapped.append(byteEncoder[b.toInt() and 0xFF])
            for (t in bpe(mapped.toString())) ids.add(encoder[t] ?: eos)
        }
        val out = IntArray(maxLength) { eos } // pad = <|endoftext|>
        out[0] = bos
        val n = minOf(ids.size, maxLength - 2)
        for (i in 0 until n) out[1 + i] = ids[i]
        out[1 + n] = eos
        return out
    }

    private fun bpe(token: String): List<String> {
        cache[token]?.let { return it }
        var word: MutableList<String> = token.map { it.toString() }.toMutableList()
        word[word.size - 1] = word.last() + "</w>"
        while (word.size > 1) {
            var bestRank = Int.MAX_VALUE
            var bestI = -1
            for (i in 0 until word.size - 1) {
                val r = ranks[word[i] + " " + word[i + 1]] ?: continue
                if (r < bestRank) { bestRank = r; bestI = i }
            }
            if (bestI < 0) break
            val first = word[bestI]
            val second = word[bestI + 1]
            val merged = ArrayList<String>(word.size)
            var i = 0
            while (i < word.size) {
                if (i < word.size - 1 && word[i] == first && word[i + 1] == second) {
                    merged.add(first + second)
                    i += 2
                } else {
                    merged.add(word[i])
                    i += 1
                }
            }
            word = merged
        }
        cache[token] = word
        return word
    }

    companion object {
        private val WHITESPACE = Regex("\\s+")
        private val PATTERN: Pattern = Pattern.compile(
            "<\\|startoftext\\|>|<\\|endoftext\\|>|'s|'t|'re|'ve|'m|'ll|'d|[\\p{L}]+|[\\p{N}]|[^\\s\\p{L}\\p{N}]+",
            Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE,
        )

        /** Mapeamento byte -> caractere imprimivel do GPT-2/CLIP. */
        private fun bytesToUnicode(): Array<String> {
            val bs = ArrayList<Int>()
            bs.addAll('!'.code..'~'.code)
            bs.addAll('¡'.code..'¬'.code)
            bs.addAll('®'.code..'ÿ'.code)
            val cs = ArrayList(bs)
            var n = 0
            for (b in 0 until 256) {
                if (b !in bs) {
                    bs.add(b)
                    cs.add(256 + n)
                    n++
                }
            }
            val out = Array(256) { "" }
            for (i in bs.indices) out[bs[i]] = String(Character.toChars(cs[i]))
            return out
        }
    }
}
