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

import java.text.Normalizer
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Decodes a glide gesture into words by aligning the gesture with the path through the keys of each candidate
 * word and weighing the fit with a [GlideLanguageModel].
 *
 * The alignment is elastic in both directions: every point of the gesture is matched to a segment of the word's
 * path, and every key of the word to a point of the gesture, each in order. That makes the fit independent of the
 * speed of the finger and tolerant to cut corners, unlike a comparison of points sampled at equal distances. The
 * fit is expressed as a log likelihood, to which the log probability of the word given the previous word is added.
 *
 * This class has no Android dependencies and is not thread-safe.
 *
 * @param keyCentersByCharacter The centre of the key of each lowercase letter on the layout, in pixels.
 * @param keyWidth The width of a letter key in pixels. All distances are measured in key widths.
 */
class PathAlignmentDecoder(
    keyCentersByCharacter: Map<Char, KeyCenter>,
    keyWidth: Float,
    private val languageModel: GlideLanguageModel,
    private val parameters: Parameters = Parameters(),
) {
    data class KeyCenter(val x: Float, val y: Float)

    data class Candidate(val word: String, val score: Float)

    /**
     * @property keyDeviation The standard deviation of the finger around an intended key, in key widths.
     * @property middleKeyWeight How strictly the keys between the first and the last one have to be hit.
     * @property pathDeviationWeight How strictly the gesture has to stay on the path of the word.
     * @property languageModelWeight The weight of the word probability against the fit of the gesture.
     * @property endpointSearchRadius How far the first and last key of a word may be from the ends of the gesture.
     * @property endpointWeight How strictly the first and the last key have to be hit.
     * @property lastKeyWeight How strictly the last key has to be hit, relative to the first one. Recorded glides
     *  show that the finger starts on the first key quite exactly, but is lifted less carefully.
     * @property longGestureWeight The penalty for a gesture that is longer than the path of the word.
     * @property shortGestureWeight The penalty for a gesture that is much shorter than the path of the word.
     * @property cutCornerShare The share of the path of a word a gesture may be shorter by, due to cut corners.
     * @property maxOvershoot How far the finger may travel on after the last key of a word, in key widths.
     * @property overshootWeight The penalty for travelling on after the last key.
     */
    data class Parameters(
        val keyDeviation: Float = 0.32f,
        val middleKeyWeight: Float = 0.7f,
        val pathDeviationWeight: Float = 1.5f,
        val languageModelWeight: Float = 1.0f,
        val endpointSearchRadius: Float = 1.6f,
        val endpointWeight: Float = 1.0f,
        val lastKeyWeight: Float = 1.0f,
        val longGestureWeight: Float = 1.5f,
        val shortGestureWeight: Float = 0.5f,
        val cutCornerShare: Float = 0.15f,
        val maxOvershoot: Float = 1.5f,
        val overshootWeight: Float = 0.5f,
    )

    companion object {
        private const val MAX_KEYS_PER_WORD = 48
        private const val SAMPLE_SPACING = 0.2f
        private const val MIN_SAMPLE_COUNT = 8
        private const val MAX_SAMPLE_COUNT = 72
        private const val MIN_GESTURE_LENGTH = 0.3f
        private const val LENGTH_TOLERANCE = 0.3f
        private const val CHARACTER_WITHOUT_KEY = -1
        private const val CHARACTER_TO_SKIP = -2
    }

    private val keyCount = keyCentersByCharacter.size
    private val keyIndicesByCharacter = HashMap<Char, Int>()
    private val keyXs = FloatArray(keyCount)
    private val keyYs = FloatArray(keyCount)

    /** A shape is the sequence of keys a word passes; words sharing a shape (e.g. "essen" / "Essen") share its fit. */
    private val shapeKeyOffsets: IntArray
    private val shapeKeyIndices: ByteArray
    private val shapePathLengths: FloatArray
    private val shapeWordOffsets: IntArray
    private val shapeWordIds: IntArray
    private val bucketShapeOffsets: IntArray
    private val bucketShapeIds: IntArray

    private val sampleXs = FloatArray(MAX_SAMPLE_COUNT)
    private val sampleYs = FloatArray(MAX_SAMPLE_COUNT)
    private val segmentCosts = FloatArray(MAX_KEYS_PER_WORD)
    private val keyCosts = FloatArray(MAX_SAMPLE_COUNT)
    private val lastKeyCosts = FloatArray(keyCount)
    private val lastKeySampleIndices = IntArray(keyCount)

    val shapeCount: Int
        get() = shapePathLengths.size

    init {
        require(keyCount in 1..Byte.MAX_VALUE) { "Unsupported number of keys" }
        keyCentersByCharacter.entries.forEachIndexed { keyIndex, (character, keyCenter) ->
            keyIndicesByCharacter[character] = keyIndex
            keyXs[keyIndex] = keyCenter.x / keyWidth
            keyYs[keyIndex] = keyCenter.y / keyWidth
        }

        val shapeIdsBySequence = HashMap<String, Int>()
        val shapeSequences = ArrayList<String>()
        val shapeIdsByWordId = IntArray(languageModel.wordCount) { -1 }
        val sequenceBuilder = StringBuilder()
        for (wordId in 1 until languageModel.wordCount) {
            if (!buildKeySequence(languageModel.wordOf(wordId), sequenceBuilder)) {
                continue
            }
            val sequence = sequenceBuilder.toString()
            shapeIdsByWordId[wordId] = shapeIdsBySequence.getOrPut(sequence) {
                shapeSequences.add(sequence)
                shapeSequences.size - 1
            }
        }

        val totalShapeCount = shapeSequences.size
        shapeKeyOffsets = IntArray(totalShapeCount + 1)
        for (shapeId in 0 until totalShapeCount) {
            shapeKeyOffsets[shapeId + 1] = shapeKeyOffsets[shapeId] + shapeSequences[shapeId].length
        }
        shapeKeyIndices = ByteArray(shapeKeyOffsets[totalShapeCount])
        shapePathLengths = FloatArray(totalShapeCount)
        val bucketSizes = IntArray(keyCount * keyCount + 1)
        for (shapeId in 0 until totalShapeCount) {
            val sequence = shapeSequences[shapeId]
            var pathLength = 0f
            for (position in sequence.indices) {
                val keyIndex = sequence[position].code
                shapeKeyIndices[shapeKeyOffsets[shapeId] + position] = keyIndex.toByte()
                if (position > 0) {
                    val previousKeyIndex = sequence[position - 1].code
                    pathLength += distance(keyXs[previousKeyIndex], keyYs[previousKeyIndex], keyXs[keyIndex], keyYs[keyIndex])
                }
            }
            shapePathLengths[shapeId] = pathLength
            bucketSizes[bucketOf(sequence.first().code, sequence.last().code) + 1]++
        }

        bucketShapeOffsets = IntArray(keyCount * keyCount + 1)
        for (bucket in 0 until keyCount * keyCount) {
            bucketShapeOffsets[bucket + 1] = bucketShapeOffsets[bucket] + bucketSizes[bucket + 1]
        }
        bucketShapeIds = IntArray(totalShapeCount)
        val bucketFillPositions = bucketShapeOffsets.copyOf()
        for (shapeId in 0 until totalShapeCount) {
            val sequence = shapeSequences[shapeId]
            bucketShapeIds[bucketFillPositions[bucketOf(sequence.first().code, sequence.last().code)]++] = shapeId
        }

        shapeWordOffsets = IntArray(totalShapeCount + 1)
        for (wordId in shapeIdsByWordId.indices) {
            if (shapeIdsByWordId[wordId] >= 0) {
                shapeWordOffsets[shapeIdsByWordId[wordId] + 1]++
            }
        }
        for (shapeId in 0 until totalShapeCount) {
            shapeWordOffsets[shapeId + 1] += shapeWordOffsets[shapeId]
        }
        shapeWordIds = IntArray(shapeWordOffsets[totalShapeCount])
        val wordFillPositions = shapeWordOffsets.copyOf()
        for (wordId in shapeIdsByWordId.indices) {
            if (shapeIdsByWordId[wordId] >= 0) {
                shapeWordIds[wordFillPositions[shapeIdsByWordId[wordId]]++] = wordId
            }
        }
    }

    private fun bucketOf(firstKeyIndex: Int, lastKeyIndex: Int): Int = firstKeyIndex * keyCount + lastKeyIndex

    /**
     * Finds the key a [character] of a word is typed with: its own key, else the "s" key for a sharp s, else the
     * key of its base letter (e.g. "e" for "é"). Characters that are no letters (apostrophes) are left out.
     */
    private fun keyIndexFor(character: Char): Int {
        val lowercaseCharacter = character.lowercaseChar()
        keyIndicesByCharacter[lowercaseCharacter]?.let { keyIndex -> return keyIndex }
        if (!lowercaseCharacter.isLetter()) {
            return CHARACTER_TO_SKIP
        }
        if (lowercaseCharacter == 'ß') {
            return keyIndicesByCharacter['s'] ?: CHARACTER_WITHOUT_KEY
        }
        val baseCharacter = Normalizer.normalize(lowercaseCharacter.toString(), Normalizer.Form.NFD)[0]
        return keyIndicesByCharacter[baseCharacter] ?: CHARACTER_WITHOUT_KEY
    }

    /**
     * Writes the keys the [word] passes into [sequenceBuilder], one char per key index and without repeating a key
     * for double letters.
     *
     * @return False if the word cannot be glided on this layout.
     */
    private fun buildKeySequence(word: String, sequenceBuilder: StringBuilder): Boolean {
        sequenceBuilder.setLength(0)
        var previousKeyIndex = -1
        for (character in word) {
            val keyIndex = keyIndexFor(character)
            if (keyIndex == CHARACTER_TO_SKIP) {
                continue
            }
            if (keyIndex == CHARACTER_WITHOUT_KEY) {
                return false
            }
            if (keyIndex != previousKeyIndex) {
                sequenceBuilder.append(keyIndex.toChar())
                previousKeyIndex = keyIndex
            }
        }
        return sequenceBuilder.length in 2..MAX_KEYS_PER_WORD
    }

    /**
     * Decodes the gesture given by its first [pointCount] points in pixels.
     *
     * @param previousWordId The id of the word before the cursor in the [languageModel], see
     *  [GlideLanguageModel.contextWordIdFor].
     * @return The best [maxCandidateCount] words, best first.
     */
    fun decode(
        pointXs: FloatArray,
        pointYs: FloatArray,
        pointCount: Int,
        previousWordId: Int,
        maxCandidateCount: Int,
    ): List<Candidate> {
        val sampleCount = resample(pointXs, pointYs, pointCount)
        if (sampleCount == 0 || maxCandidateCount <= 0) {
            return emptyList()
        }
        val firstX = sampleXs[0]
        val firstY = sampleYs[0]
        findWordEnds(sampleCount)
        val scoreScale = 1f / (2f * parameters.keyDeviation * parameters.keyDeviation)
        val searchRadiusSquared = parameters.endpointSearchRadius * parameters.endpointSearchRadius

        val bestWordIds = IntArray(maxCandidateCount)
        val bestScores = FloatArray(maxCandidateCount)
        var bestCount = 0

        for (firstKeyIndex in 0 until keyCount) {
            val firstKeyCost = squaredDistance(keyXs[firstKeyIndex], keyYs[firstKeyIndex], firstX, firstY)
            if (firstKeyCost > searchRadiusSquared) {
                continue
            }
            for (lastKeyIndex in 0 until keyCount) {
                val lastKeyCost = lastKeyCosts[lastKeyIndex]
                if (lastKeyCost > searchRadiusSquared) {
                    continue
                }
                // Only the gesture up to the point where the last key is reached belongs to the word
                val wordSampleCount = lastKeySampleIndices[lastKeyIndex] + 1
                val gestureLength = (wordSampleCount - 1) * sampleSpacing
                val minPathLength = 0.5f * gestureLength - 1.0f
                val maxPathLength = 1.7f * gestureLength + 2.0f
                val endpointCost = (firstKeyCost + parameters.lastKeyWeight * lastKeyCost) * parameters.endpointWeight
                val bucket = bucketOf(firstKeyIndex, lastKeyIndex)
                for (bucketPosition in bucketShapeOffsets[bucket] until bucketShapeOffsets[bucket + 1]) {
                    val shapeId = bucketShapeIds[bucketPosition]
                    val pathLength = shapePathLengths[shapeId]
                    if (pathLength < minPathLength || pathLength > maxPathLength) {
                        continue
                    }
                    // A finger that goes back and forth leaves a longer gesture than the path of a shorter word,
                    // even if it never leaves that path. Cut corners make a gesture a bit shorter than the path.
                    val excessLength = gestureLength - pathLength - LENGTH_TOLERANCE
                    val missingLength = pathLength * (1f - parameters.cutCornerShare) - gestureLength - LENGTH_TOLERANCE
                    var baseCost = endpointCost
                    if (excessLength > 0f) {
                        baseCost += parameters.longGestureWeight * excessLength * excessLength
                    }
                    if (missingLength > 0f) {
                        baseCost += parameters.shortGestureWeight * missingLength * missingLength
                    }
                    val isFull = bestCount == maxCandidateCount
                    // The fit of the ends and the length is an upper bound of the score, as the remaining terms
                    // and the word probability only lower it
                    if (isFull && -baseCost * scoreScale <= bestScores[bestCount - 1]) {
                        continue
                    }
                    val geometryScore = -alignmentCost(shapeId, wordSampleCount, baseCost) * scoreScale
                    if (isFull && geometryScore <= bestScores[bestCount - 1]) {
                        continue
                    }
                    for (wordPosition in shapeWordOffsets[shapeId] until shapeWordOffsets[shapeId + 1]) {
                        val wordId = shapeWordIds[wordPosition]
                        val score = geometryScore +
                            parameters.languageModelWeight * languageModel.logProbability(wordId, previousWordId)
                        if (bestCount < maxCandidateCount || score > bestScores[bestCount - 1]) {
                            var insertPosition = min(bestCount, maxCandidateCount - 1)
                            while (insertPosition > 0 && bestScores[insertPosition - 1] < score) {
                                bestScores[insertPosition] = bestScores[insertPosition - 1]
                                bestWordIds[insertPosition] = bestWordIds[insertPosition - 1]
                                insertPosition--
                            }
                            bestScores[insertPosition] = score
                            bestWordIds[insertPosition] = wordId
                            if (bestCount < maxCandidateCount) {
                                bestCount++
                            }
                        }
                    }
                }
            }
        }

        return List(bestCount) { rank -> Candidate(languageModel.wordOf(bestWordIds[rank]), bestScores[rank]) }
    }

    private var sampleSpacing = SAMPLE_SPACING

    /**
     * A fast finger often travels on after the last letter of a word before it is lifted. For every key this
     * finds the sample near the end of the gesture at which a word ending with that key is finished, weighing the
     * distance to the key against the length of the gesture that is left over.
     */
    private fun findWordEnds(sampleCount: Int) {
        val lastSampleIndex = sampleCount - 1
        val firstEndIndex = (lastSampleIndex - ceil(parameters.maxOvershoot / sampleSpacing).toInt()).coerceAtLeast(1)
        for (keyIndex in 0 until keyCount) {
            var bestCost = Float.MAX_VALUE
            var bestSampleIndex = lastSampleIndex
            for (sampleIndex in lastSampleIndex downTo firstEndIndex) {
                val overshoot = (lastSampleIndex - sampleIndex) * sampleSpacing
                val cost = squaredDistance(keyXs[keyIndex], keyYs[keyIndex], sampleXs[sampleIndex], sampleYs[sampleIndex]) +
                    parameters.overshootWeight * overshoot * overshoot
                if (cost < bestCost) {
                    bestCost = cost
                    bestSampleIndex = sampleIndex
                }
            }
            lastKeyCosts[keyIndex] = bestCost
            lastKeySampleIndices[keyIndex] = bestSampleIndex
        }
    }

    /**
     * Resamples the gesture to points at equal distances along its path, in key widths.
     *
     * @return The number of samples, or 0 if the gesture is too short.
     */
    private fun resample(pointXs: FloatArray, pointYs: FloatArray, pointCount: Int): Int {
        if (pointCount < 2) {
            return 0
        }
        val scale = 1f / keyWidthInPixels
        var totalLength = 0f
        for (pointIndex in 1 until pointCount) {
            totalLength += distance(pointXs[pointIndex - 1], pointYs[pointIndex - 1], pointXs[pointIndex], pointYs[pointIndex])
        }
        totalLength *= scale
        if (totalLength < MIN_GESTURE_LENGTH) {
            return 0
        }
        val sampleCount = (ceil(totalLength / SAMPLE_SPACING).toInt() + 1).coerceIn(MIN_SAMPLE_COUNT, MAX_SAMPLE_COUNT)
        sampleSpacing = totalLength / (sampleCount - 1)

        var sampleIndex = 0
        var walkedLength = 0f
        for (pointIndex in 1 until pointCount) {
            val startX = pointXs[pointIndex - 1] * scale
            val startY = pointYs[pointIndex - 1] * scale
            val endX = pointXs[pointIndex] * scale
            val endY = pointYs[pointIndex] * scale
            val pieceLength = distance(startX, startY, endX, endY)
            if (pieceLength <= 0f) {
                continue
            }
            while (sampleIndex < sampleCount - 1 && sampleIndex * sampleSpacing <= walkedLength + pieceLength) {
                val fraction = ((sampleIndex * sampleSpacing - walkedLength) / pieceLength).coerceIn(0f, 1f)
                sampleXs[sampleIndex] = startX + (endX - startX) * fraction
                sampleYs[sampleIndex] = startY + (endY - startY) * fraction
                sampleIndex++
            }
            walkedLength += pieceLength
        }
        // Rounding may leave the last samples unset, they all belong to the end of the gesture
        while (sampleIndex < sampleCount) {
            sampleXs[sampleIndex] = pointXs[pointCount - 1] * scale
            sampleYs[sampleIndex] = pointYs[pointCount - 1] * scale
            sampleIndex++
        }
        return sampleCount
    }

    private val keyWidthInPixels = keyWidth

    /**
     * The misfit between the resampled gesture and a shape, as a sum of squared distances in key widths.
     */
    private fun alignmentCost(shapeId: Int, sampleCount: Int, baseCost: Float): Float {
        val keyOffset = shapeKeyOffsets[shapeId]
        val shapeKeyCount = shapeKeyOffsets[shapeId + 1] - keyOffset
        val segmentCount = shapeKeyCount - 1

        // Every sample of the gesture is matched to a segment of the path, in order
        for (segmentIndex in 1 until segmentCount) {
            segmentCosts[segmentIndex] = Float.MAX_VALUE
        }
        segmentCosts[0] = 0f
        for (sampleIndex in 0 until sampleCount) {
            val sampleX = sampleXs[sampleIndex]
            val sampleY = sampleYs[sampleIndex]
            for (segmentIndex in segmentCount - 1 downTo 0) {
                var previousCost = segmentCosts[segmentIndex]
                if (segmentIndex > 0 && segmentCosts[segmentIndex - 1] < previousCost) {
                    previousCost = segmentCosts[segmentIndex - 1]
                }
                if (previousCost == Float.MAX_VALUE) {
                    continue
                }
                val startKeyIndex = shapeKeyIndices[keyOffset + segmentIndex].toInt()
                val endKeyIndex = shapeKeyIndices[keyOffset + segmentIndex + 1].toInt()
                segmentCosts[segmentIndex] = previousCost + squaredDistanceToSegment(
                    sampleX, sampleY,
                    keyXs[startKeyIndex], keyYs[startKeyIndex], keyXs[endKeyIndex], keyYs[endKeyIndex],
                )
            }
        }
        val pathDeviationCost = segmentCosts[segmentCount - 1] * sampleSpacing

        // Every key between the first and the last one is matched to a sample of the gesture, in order
        var middleKeyCost = 0f
        if (shapeKeyCount > 2) {
            for (sampleIndex in 0 until sampleCount) {
                keyCosts[sampleIndex] = 0f
            }
            for (keyPosition in 1 until shapeKeyCount - 1) {
                val keyIndex = shapeKeyIndices[keyOffset + keyPosition].toInt()
                val keyX = keyXs[keyIndex]
                val keyY = keyYs[keyIndex]
                var bestPreviousCost = Float.MAX_VALUE
                for (sampleIndex in 0 until sampleCount) {
                    if (keyCosts[sampleIndex] < bestPreviousCost) {
                        bestPreviousCost = keyCosts[sampleIndex]
                    }
                    keyCosts[sampleIndex] = bestPreviousCost +
                        squaredDistance(keyX, keyY, sampleXs[sampleIndex], sampleYs[sampleIndex])
                }
            }
            middleKeyCost = Float.MAX_VALUE
            for (sampleIndex in 0 until sampleCount) {
                if (keyCosts[sampleIndex] < middleKeyCost) {
                    middleKeyCost = keyCosts[sampleIndex]
                }
            }
        }

        return baseCost + parameters.middleKeyWeight * middleKeyCost +
            parameters.pathDeviationWeight * pathDeviationCost
    }

    private fun distance(startX: Float, startY: Float, endX: Float, endY: Float): Float {
        return sqrt(squaredDistance(startX, startY, endX, endY))
    }

    private fun squaredDistance(startX: Float, startY: Float, endX: Float, endY: Float): Float {
        val deltaX = endX - startX
        val deltaY = endY - startY
        return deltaX * deltaX + deltaY * deltaY
    }

    private fun squaredDistanceToSegment(
        pointX: Float, pointY: Float,
        startX: Float, startY: Float, endX: Float, endY: Float,
    ): Float {
        val segmentX = endX - startX
        val segmentY = endY - startY
        val segmentLengthSquared = segmentX * segmentX + segmentY * segmentY
        val fraction = if (segmentLengthSquared <= 0f) {
            0f
        } else {
            (((pointX - startX) * segmentX + (pointY - startY) * segmentY) / segmentLengthSquared).coerceIn(0f, 1f)
        }
        return squaredDistance(pointX, pointY, startX + segmentX * fraction, startY + segmentY * fraction)
    }
}
