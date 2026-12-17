/*
 * Copyright (C) 2026 The FlorisBoard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.patrickgold.florisboard.ime.text.gestures

import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.InputStream
import kotlin.math.exp
import kotlin.math.ln

/**
 * Word probabilities for the path alignment glide recognizer: how likely is a word on its own (unigram) and how
 * likely is it after a given previous word (bigram, backing off to the unigram).
 *
 * Models with bigrams are built offline by `utils/glide_wordlist/build_glide_language_model.py`. All log
 * probabilities are stored as hundredths of a nat in 16 bit, which is plenty for ranking words.
 *
 * File format (big-endian): "FGLM", version (int), word count (int), bigram count (int); per word its UTF-8 length
 * (unsigned short), the UTF-8 bytes, the unigram log probability and the backoff log weight (short each); word
 * count + 1 offsets (int) into the bigram table; per bigram the id of the following word (int) and its discounted
 * log probability (short). Word id 0 is the start of a sentence.
 */
class GlideLanguageModel private constructor(
    private val words: Array<String>,
    private val unigramLogProbabilities: ShortArray,
    private val backoffLogWeights: ShortArray,
    private val bigramStartOffsets: IntArray,
    private val bigramFollowerIds: IntArray,
    private val bigramLogProbabilities: ShortArray,
) {
    companion object {
        const val SENTENCE_START_ID = 0
        const val UNKNOWN_WORD_ID = -1
        private const val FILE_MAGIC = 0x46474C4D // "FGLM"
        private const val FILE_VERSION = 1
        private const val CENTINATS_PER_NAT = 100f
        private const val MIN_LOG_PROBABILITY_CENTINATS = -32000

        /** Each step of a word list weight (0..255) is treated as this many nats. */
        private const val NATS_PER_WEIGHT_STEP = 0.07

        fun read(inputStream: InputStream): GlideLanguageModel {
            DataInputStream(BufferedInputStream(inputStream, 1 shl 16)).use { dataInput ->
                require(dataInput.readInt() == FILE_MAGIC) { "Not a glide language model" }
                require(dataInput.readInt() == FILE_VERSION) { "Unsupported glide language model version" }
                val wordCount = dataInput.readInt()
                val bigramCount = dataInput.readInt()
                val unigramLogProbabilities = ShortArray(wordCount)
                val backoffLogWeights = ShortArray(wordCount)
                val words = Array(wordCount) { wordId ->
                    val encodedWord = ByteArray(dataInput.readUnsignedShort())
                    dataInput.readFully(encodedWord)
                    unigramLogProbabilities[wordId] = dataInput.readShort()
                    backoffLogWeights[wordId] = dataInput.readShort()
                    String(encodedWord, Charsets.UTF_8)
                }
                val bigramStartOffsets = IntArray(wordCount + 1) { dataInput.readInt() }
                val bigramFollowerIds = IntArray(bigramCount)
                val bigramLogProbabilities = ShortArray(bigramCount)
                for (bigramIndex in 0 until bigramCount) {
                    bigramFollowerIds[bigramIndex] = dataInput.readInt()
                    bigramLogProbabilities[bigramIndex] = dataInput.readShort()
                }
                return GlideLanguageModel(
                    words, unigramLogProbabilities, backoffLogWeights,
                    bigramStartOffsets, bigramFollowerIds, bigramLogProbabilities,
                )
            }
        }

        /**
         * Builds a model without word pairs from a plain word list, for languages that have no model file.
         *
         * @param weightOf The weight of a word on the scale of the word lists (0..255, logarithmic).
         */
        fun fromWordWeights(wordList: List<String>, weightOf: (String) -> Double): GlideLanguageModel {
            val words = Array(wordList.size + 1) { wordId -> if (wordId == 0) "<s>" else wordList[wordId - 1] }
            val unnormalizedLogProbabilities = DoubleArray(words.size) { wordId ->
                if (wordId == 0) Double.NEGATIVE_INFINITY else (weightOf(words[wordId]) - 255.0) * NATS_PER_WEIGHT_STEP
            }
            val logOfTotal = ln(unnormalizedLogProbabilities.sumOf { logProbability -> exp(logProbability) })
            val unigramLogProbabilities = ShortArray(words.size) { wordId ->
                ((unnormalizedLogProbabilities[wordId] - logOfTotal) * CENTINATS_PER_NAT)
                    .coerceIn(MIN_LOG_PROBABILITY_CENTINATS.toDouble(), 0.0).toInt().toShort()
            }
            return GlideLanguageModel(
                words, unigramLogProbabilities, ShortArray(words.size),
                IntArray(words.size + 1), IntArray(0), ShortArray(0),
            )
        }
    }

    private val wordIdsByWord: HashMap<String, Int> = HashMap<String, Int>(words.size * 2).also { idsByWord ->
        for (wordId in words.indices) {
            idsByWord[words[wordId]] = wordId
        }
    }

    val wordCount: Int
        get() = words.size

    val hasBigrams: Boolean
        get() = bigramFollowerIds.isNotEmpty()

    fun wordOf(wordId: Int): String = words[wordId]

    fun idOf(word: String): Int = wordIdsByWord[word] ?: UNKNOWN_WORD_ID

    fun unigramLogProbability(wordId: Int): Float {
        return unigramLogProbabilities[wordId] / CENTINATS_PER_NAT
    }

    /**
     * The log probability of the word [wordId] following [previousWordId]. Falls back to the unigram probability
     * if the previous word is unknown.
     */
    fun logProbability(wordId: Int, previousWordId: Int): Float {
        val unigramLogProbability = unigramLogProbability(wordId)
        if (previousWordId < 0 || previousWordId >= words.size || !hasBigrams) {
            return unigramLogProbability
        }
        val backedOffProbability = exp(backoffLogWeights[previousWordId] / CENTINATS_PER_NAT + unigramLogProbability)
        var lowIndex = bigramStartOffsets[previousWordId]
        var highIndex = bigramStartOffsets[previousWordId + 1] - 1
        while (lowIndex <= highIndex) {
            val middleIndex = (lowIndex + highIndex) ushr 1
            val followerId = bigramFollowerIds[middleIndex]
            when {
                followerId < wordId -> lowIndex = middleIndex + 1
                followerId > wordId -> highIndex = middleIndex - 1
                else -> {
                    val bigramProbability = exp(bigramLogProbabilities[middleIndex] / CENTINATS_PER_NAT)
                    return ln(bigramProbability + backedOffProbability)
                }
            }
        }
        return ln(backedOffProbability)
    }

    /**
     * Finds the word the next word has to be predicted from, given the [textBeforeCursor].
     *
     * @return The id of the last word, [SENTENCE_START_ID] at the start of a sentence or [UNKNOWN_WORD_ID] if the
     *  text gives no usable context (e.g. it ends with a number or an unknown word).
     */
    fun contextWordIdFor(textBeforeCursor: String): Int {
        var endIndex = textBeforeCursor.length
        while (endIndex > 0 && (textBeforeCursor[endIndex - 1].isWhitespace() || textBeforeCursor[endIndex - 1] in TRANSPARENT_CHARACTERS)) {
            endIndex--
        }
        if (endIndex == 0) {
            return SENTENCE_START_ID
        }
        val lastCharacter = textBeforeCursor[endIndex - 1]
        if (lastCharacter in SENTENCE_END_CHARACTERS) {
            return SENTENCE_START_ID
        }
        if (!lastCharacter.isLetter()) {
            return UNKNOWN_WORD_ID
        }
        var startIndex = endIndex
        while (startIndex > 0 && (textBeforeCursor[startIndex - 1].isLetter() || textBeforeCursor[startIndex - 1] in APOSTROPHE_CHARACTERS)) {
            startIndex--
        }
        val lastWord = textBeforeCursor.substring(startIndex, endIndex).replace('\u2019', '\'')
        val lowercasedWordId = idOf(lastWord.replaceFirstChar { firstCharacter -> firstCharacter.lowercaseChar() })
        // A word that starts a sentence is capitalised whatever its own spelling is, so prefer the lowercase one
        val startsSentence = contextWordIdFor(textBeforeCursor.substring(0, startIndex)) == SENTENCE_START_ID
        if (startsSentence && lowercasedWordId != UNKNOWN_WORD_ID) {
            return lowercasedWordId
        }
        val exactWordId = idOf(lastWord)
        if (exactWordId != UNKNOWN_WORD_ID) {
            return exactWordId
        }
        // The word may have been typed in the wrong case
        if (lowercasedWordId != UNKNOWN_WORD_ID) {
            return lowercasedWordId
        }
        return idOf(lastWord.replaceFirstChar { firstCharacter -> firstCharacter.uppercaseChar() })
    }
}

private const val TRANSPARENT_CHARACTERS = ",;:\"\u201C\u201D\u201E()"
private const val SENTENCE_END_CHARACTERS = ".!?\u2026"
private const val APOSTROPHE_CHARACTERS = "'\u2019"
