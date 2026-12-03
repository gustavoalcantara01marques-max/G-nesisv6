package com.prompt3d.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Compara o tokenizador em Kotlin com o original (Python) nos casos gerados pelo export_sdxs.py. */
class ClipTokenizerTest {
    @Test
    fun matchesReferenceTokenizer() {
        val dir = File("src/main/assets/sd")
        val tests = File(dir, "tokenizer_test.txt")
        assumeTrue("arquivos do tokenizador ausentes", tests.exists())
        val tok = ClipTokenizer(
            File(dir, "vocab.txt").readLines(Charsets.UTF_8),
            File(dir, "merges.txt").readLines(Charsets.UTF_8),
        )
        for (line in tests.readLines(Charsets.UTF_8)) {
            if (line.isBlank()) continue
            val tab = line.lastIndexOf('\t')
            val prompt = line.substring(0, tab)
            val expected = line.substring(tab + 1).split(",").map { it.toInt() }.toIntArray()
            assertArrayEquals("prompt: \"$prompt\"", expected, tok.encode(prompt))
        }
    }
}
