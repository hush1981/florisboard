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

/**
 * Recognizes glides in a main language and, optionally, in a second language at the same time.
 *
 * Words of the second language take part with a handicap on their score, so that the main language wins whenever
 * both fit about equally well; many short words of two languages share their path on the keyboard. The handicap is
 * mostly lifted after a word that clearly belongs to the second language, as such words rarely come alone.
 *
 * This class has no Android dependencies and is not thread-safe.
 */
class PathAlignmentRecognizer(
    private val primaryModel: GlideLanguageModel,
    private val primaryDecoder: PathAlignmentDecoder,
    private val secondaryModel: GlideLanguageModel? = null,
    private val secondaryDecoder: PathAlignmentDecoder? = null,
    private val secondaryLanguageHandicap: Float = DEFAULT_SECONDARY_LANGUAGE_HANDICAP,
    private val handicapAfterSecondaryWord: Float = DEFAULT_HANDICAP_AFTER_SECONDARY_WORD,
) {
    companion object {
        /** In nats, i.e. a word of the second language has to be about e^4 = 55 times more plausible. */
        const val DEFAULT_SECONDARY_LANGUAGE_HANDICAP = 4.0f
        const val DEFAULT_HANDICAP_AFTER_SECONDARY_WORD = 0.5f

        /** How much more probable a word has to be in the second language to count as a word of it, in nats. */
        private const val SECONDARY_WORD_MARGIN = 3.0f
        private const val UNKNOWN_WORD_LOG_PROBABILITY = -25f
    }

    val hasSecondaryLanguage: Boolean
        get() = secondaryModel != null && secondaryDecoder != null

    /**
     * Decodes the gesture given by its first [pointCount] points in pixels.
     *
     * @param textBeforeCursor The text the previous word is taken from, null if it is not known.
     * @return The best [maxCandidateCount] words, best first.
     */
    fun decode(
        pointXs: FloatArray,
        pointYs: FloatArray,
        pointCount: Int,
        textBeforeCursor: String?,
        maxCandidateCount: Int,
    ): List<PathAlignmentDecoder.Candidate> {
        val primaryContextId = textBeforeCursor?.let { text -> primaryModel.contextWordIdFor(text) }
            ?: GlideLanguageModel.UNKNOWN_WORD_ID
        val primaryCandidates = primaryDecoder.decode(pointXs, pointYs, pointCount, primaryContextId, maxCandidateCount)
        if (secondaryModel == null || secondaryDecoder == null) {
            return primaryCandidates
        }

        val secondaryContextId = textBeforeCursor?.let { text -> secondaryModel.contextWordIdFor(text) }
            ?: GlideLanguageModel.UNKNOWN_WORD_ID
        val handicap = if (isWordOfSecondaryLanguage(primaryContextId, secondaryContextId)) {
            handicapAfterSecondaryWord
        } else {
            secondaryLanguageHandicap
        }
        val scoresByWord = LinkedHashMap<String, Float>()
        for (candidate in primaryCandidates) {
            scoresByWord[candidate.word] = candidate.score
        }
        for (candidate in secondaryDecoder.decode(pointXs, pointYs, pointCount, secondaryContextId, maxCandidateCount)) {
            val handicappedScore = candidate.score - handicap
            val existingScore = scoresByWord[candidate.word]
            if (existingScore == null || handicappedScore > existingScore) {
                scoresByWord[candidate.word] = handicappedScore
            }
        }
        return scoresByWord.entries
            .sortedByDescending { (_, score) -> score }
            .take(maxCandidateCount)
            .map { (word, score) -> PathAlignmentDecoder.Candidate(word, score) }
    }

    /**
     * Whether the previous word is far more common in the second language than in the main language.
     */
    private fun isWordOfSecondaryLanguage(primaryContextId: Int, secondaryContextId: Int): Boolean {
        val model = secondaryModel ?: return false
        if (secondaryContextId <= GlideLanguageModel.SENTENCE_START_ID) {
            return false
        }
        val primaryLogProbability = if (primaryContextId > GlideLanguageModel.SENTENCE_START_ID) {
            primaryModel.unigramLogProbability(primaryContextId)
        } else {
            UNKNOWN_WORD_LOG_PROBABILITY
        }
        return model.unigramLogProbability(secondaryContextId) - primaryLogProbability > SECONDARY_WORD_MARGIN
    }
}
