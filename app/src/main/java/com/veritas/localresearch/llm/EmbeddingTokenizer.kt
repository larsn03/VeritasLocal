package com.veritas.localresearch.llm

data class TokenizedInput(
    val inputIds: LongArray,
    val attentionMask: LongArray,
    val tokenTypeIds: LongArray
)

interface EmbeddingTokenizer {
    /** Padding-Token-ID des jeweiligen Modells (0L fuer BERT/MiniLM, 1L fuer XLM-R/E5). */
    val padId: Long get() = 0L
    fun tokenize(text: String, maxLength: Int = 256): TokenizedInput
}
