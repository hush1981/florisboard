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

import java.io.File
import java.util.Random
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Checks the path alignment recognizer with simulated glides over sentences the language model was not built
 * from. The simulated finger aims at each key with some scatter and cuts the corners between the keys.
 *
 * Set the environment variable GLIDE_EVAL_REPORT to a file path to get a report with different settings.
 */
class PathAlignmentDecoderTest {
    private val keyWidth = 87f
    private val germanKeyCenters = buildKeyCenters(
        listOf(
            KeyRow("qwertzuiopü", firstCenterX = 54f, keyDistance = 97.2f, centerY = 110f),
            KeyRow("asdfghjklöä", firstCenterX = 54f, keyDistance = 97.2f, centerY = 183f),
            KeyRow("yxcvbnmß", firstCenterX = 204f, keyDistance = 96f, centerY = 257f),
        )
    )
    private val englishKeyCenters = buildKeyCenters(
        listOf(
            KeyRow("qwertyuiop", firstCenterX = 54f, keyDistance = 108f, centerY = 110f),
            KeyRow("asdfghjkl", firstCenterX = 108f, keyDistance = 108f, centerY = 183f),
            KeyRow("zxcvbnm", firstCenterX = 216f, keyDistance = 108f, centerY = 257f),
        )
    )

    private fun loadModel(language: String): GlideLanguageModel {
        return File("src/main/assets/ime/glide/$language.fglm").inputStream().use { inputStream ->
            GlideLanguageModel.read(inputStream)
        }
    }

    private fun loadSentences(language: String): List<String> {
        return File("src/test/resources/glide/held_out_$language.txt").readLines().filter { line -> line.isNotBlank() }
    }

    @Test
    fun `context of the text before the cursor`() {
        val model = loadModel("de")
        assertEquals(GlideLanguageModel.SENTENCE_START_ID, model.contextWordIdFor(""))
        assertEquals(GlideLanguageModel.SENTENCE_START_ID, model.contextWordIdFor("Das war gut. "))
        assertEquals(model.idOf("nach"), model.contextWordIdFor("Ich gehe nach "))
        assertEquals(model.idOf("Haus"), model.contextWordIdFor("Das Haus, "))
        // A word that is only capitalised because it starts the text is looked up in lowercase
        assertEquals(model.idOf("gestern"), model.contextWordIdFor("Gestern"))
        assertEquals(GlideLanguageModel.UNKNOWN_WORD_ID, model.contextWordIdFor("Um 12 "))
    }

    @Test
    fun `German glides with scatter and cut corners are recognized`() {
        val result = evaluate(loadModel("de"), germanKeyCenters, keyWidth, loadSentences("de"), SwipeStyle.NORMAL)
        assertTrue(result.accuracy > 0.90, "accuracy ${result.accuracy}")
    }

    @Test
    fun `English glides with scatter and cut corners are recognized`() {
        val result = evaluate(loadModel("en"), englishKeyCenters, keyWidth, loadSentences("en"), SwipeStyle.NORMAL)
        assertTrue(result.accuracy > 0.90, "accuracy ${result.accuracy}")
    }

    private fun bilingualRecognizer(
        primaryLanguage: String,
        secondaryLanguage: String,
        keyCenters: Map<Char, PathAlignmentDecoder.KeyCenter>,
        handicap: Float = PathAlignmentRecognizer.DEFAULT_SECONDARY_LANGUAGE_HANDICAP,
    ): PathAlignmentRecognizer {
        val primaryModel = loadModel(primaryLanguage)
        val secondaryModel = loadModel(secondaryLanguage)
        return PathAlignmentRecognizer(
            primaryModel, PathAlignmentDecoder(keyCenters, keyWidth, primaryModel),
            secondaryModel, PathAlignmentDecoder(keyCenters, keyWidth, secondaryModel),
            secondaryLanguageHandicap = handicap,
        )
    }

    @Test
    fun `German stays accurate with English as second language`() {
        val result = evaluate(
            loadModel("de"), germanKeyCenters, keyWidth, loadSentences("de"), SwipeStyle.NORMAL,
            recognizer = bilingualRecognizer("de", "en", germanKeyCenters),
        )
        assertTrue(result.accuracy > 0.90, "accuracy ${result.accuracy}")
    }

    @Test
    fun `English sentences are recognized as second language on a German keyboard`() {
        val result = evaluate(
            loadModel("en"), germanKeyCenters, keyWidth, loadSentences("en"), SwipeStyle.NORMAL,
            recognizer = bilingualRecognizer("de", "en", germanKeyCenters),
        )
        assertTrue(result.accuracy > 0.70, "accuracy ${result.accuracy}")
    }

    @Test
    fun `report for the second language`() {
        val reportPath = System.getenv("GLIDE_BILINGUAL_REPORT") ?: return
        val report = StringBuilder()
        for (handicap in listOf(2.0f, 3.0f, 4.0f, 5.0f, 6.0f)) {
            val german = evaluate(
                loadModel("de"), germanKeyCenters, keyWidth, loadSentences("de"), SwipeStyle.NORMAL,
                recognizer = bilingualRecognizer("de", "en", germanKeyCenters, handicap),
            )
            val english = evaluate(
                loadModel("en"), germanKeyCenters, keyWidth, loadSentences("en"), SwipeStyle.NORMAL,
                recognizer = bilingualRecognizer("de", "en", germanKeyCenters, handicap),
            )
            report.appendLine("handicap=%.1f german top1=%.3f top3=%.3f | english top1=%.3f top3=%.3f".format(
                handicap, german.accuracy, german.topThreeAccuracy, english.accuracy, english.topThreeAccuracy,
            ))
            if (handicap == 4.0f) {
                report.appendLine("   german errors: " + german.errors.take(50).joinToString(" "))
                report.appendLine("   english errors: " + english.errors.take(50).joinToString(" "))
            }
        }
        val germanOnly = evaluate(loadModel("de"), germanKeyCenters, keyWidth, loadSentences("de"), SwipeStyle.NORMAL)
        val englishOnGermanKeys = evaluate(loadModel("en"), germanKeyCenters, keyWidth, loadSentences("en"), SwipeStyle.NORMAL)
        report.appendLine("german only: top1=%.3f | english only on German keys: top1=%.3f".format(
            germanOnly.accuracy, englishOnGermanKeys.accuracy,
        ))
        File(reportPath).writeText(report.toString())
    }

    /**
     * Replays a glide recording exported from the app (environment variable GLIDE_REPLAY_FILE) and writes what
     * the path alignment recognizer makes of each gesture next to what was committed at the time.
     */
    @Test
    fun `replay of a glide recording`() {
        val recordingPath = System.getenv("GLIDE_REPLAY_FILE") ?: return
        val report = StringBuilder()
        val intendedWords = System.getenv("GLIDE_REPLAY_LABELS")?.let { labelsPath -> File(labelsPath).readLines() }
        for ((parameterName, parameters) in replayParameterSets) {
            var glideIndex = 0
            var labelledCount = 0
            var correctCount = 0
            var topThreeCount = 0
            var replayDecoder: PathAlignmentDecoder? = null
            var secondaryDecoderForLayoutRecord: Pair<PathAlignmentDecoder, GlideLanguageModel>? = null
            var replayModel: GlideLanguageModel? = null
            var contextWord = ""
            val wrongWords = ArrayList<String>()
            for (line in File(recordingPath).readLines()) {
                if (line.contains("\"type\":\"layout\"")) {
                    val (layoutDecoder, layoutModel) = decoderForLayoutRecord(line, parameters)
                    secondaryDecoderForLayoutRecord = decoderForLayoutRecord(line, parameters, languageOverride = "en")
                    replayDecoder = layoutDecoder
                    replayModel = layoutModel
                    contextWord = ""
                } else if (line.contains("\"type\":\"glide\"")) {
                    val intendedWord = intendedWords?.getOrNull(glideIndex++) ?: "?"
                    val (pointXs, pointYs) = pointsOfGlideRecord(line)
                    val candidates = if (parameterName == "bilingual") {
                        PathAlignmentRecognizer(
                            replayModel!!, replayDecoder!!,
                            secondaryDecoderForLayoutRecord!!.second, secondaryDecoderForLayoutRecord!!.first,
                        ).decode(pointXs, pointYs, pointXs.size, contextWord, 5)
                    } else {
                        replayDecoder!!.decode(
                            pointXs, pointYs, pointXs.size, replayModel!!.contextWordIdFor(contextWord), 5,
                        )
                    }
                    contextWord = if (intendedWord != "?") intendedWord else candidates.firstOrNull()?.word.orEmpty()
                    if (intendedWord != "?") {
                        labelledCount++
                        if (candidates.firstOrNull()?.word.equals(intendedWord, ignoreCase = true)) {
                            correctCount++
                        } else {
                            wrongWords.add(intendedWord + "->" + candidates.firstOrNull()?.word)
                        }
                        if (candidates.take(3).any { candidate -> candidate.word.equals(intendedWord, ignoreCase = true) }) {
                            topThreeCount++
                        }
                    }
                }
            }
            report.appendLine("%-12s top1=%d/%d top3=%d/%d wrong: %s".format(
                parameterName, correctCount, labelledCount, topThreeCount, labelledCount, wrongWords.joinToString(" "),
            ))
        }
        val modelsByLanguage = HashMap<String, GlideLanguageModel>()
        var decoder: PathAlignmentDecoder? = null
        var model: GlideLanguageModel? = null
        var previousWord = ""
        val numberPattern = Regex("-?\\d+")
        for (line in File(recordingPath).readLines()) {
            if (line.contains("\"type\":\"layout\"")) {
                val language = Regex("\"locale\":\"([a-z]+)").find(line)!!.groupValues[1]
                val keyCenters = LinkedHashMap<Char, PathAlignmentDecoder.KeyCenter>()
                val keyWidths = ArrayList<Float>()
                for (keyMatch in Regex("\\{\"char\":\"(.)\",\"x\":(\\d+),\"y\":(\\d+),\"width\":(\\d+)").findAll(line)) {
                    keyCenters[keyMatch.groupValues[1][0]] = PathAlignmentDecoder.KeyCenter(
                        keyMatch.groupValues[2].toFloat(), keyMatch.groupValues[3].toFloat(),
                    )
                    keyWidths.add(keyMatch.groupValues[4].toFloat())
                }
                model = modelsByLanguage.getOrPut(language) { loadModel(language) }
                decoder = PathAlignmentDecoder(keyCenters, keyWidths.sorted()[keyWidths.size / 2], model)
                previousWord = ""
                report.appendLine("-- layout $language, ${keyCenters.size} keys")
            } else if (line.contains("\"type\":\"glide\"")) {
                val committedWord = Regex("\"committed\":\"([^\"]*)\"").find(line)!!.groupValues[1]
                val pointsText = line.substringAfter("\"points\":[").substringBefore("]")
                val coordinates = numberPattern.findAll(pointsText).map { match -> match.value.toFloat() }.toList()
                val pointXs = FloatArray(coordinates.size / 2) { pointIndex -> coordinates[pointIndex * 2] }
                val pointYs = FloatArray(coordinates.size / 2) { pointIndex -> coordinates[pointIndex * 2 + 1] }
                val candidates = decoder!!.decode(pointXs, pointYs, pointXs.size, model!!.contextWordIdFor(previousWord), 5)
                report.appendLine(
                    "%-12s -> %s".format(committedWord, candidates.joinToString(" ") { candidate ->
                        "%s(%.1f)".format(candidate.word, candidate.score)
                    })
                )
                previousWord = candidates.firstOrNull()?.word ?: ""
            } else if (line.contains("\"type\":\"deleted\"")) {
                report.appendLine("   ^ deleted")
            }
        }
        File(System.getenv("GLIDE_REPLAY_REPORT") ?: "$recordingPath.replay.txt").writeText(report.toString())
    }

    @Test
    fun `report for different settings`() {
        val reportPath = System.getenv("GLIDE_EVAL_REPORT") ?: return
        val report = StringBuilder()
        val selectedNames = System.getenv("GLIDE_EVAL_PARAMETERS")?.split(",")
        val parameterSets = listOf(
            "default" to PathAlignmentDecoder.Parameters(),
            "no-lm" to PathAlignmentDecoder.Parameters(languageModelWeight = 0.0001f),
            "sigma0.35" to PathAlignmentDecoder.Parameters(keyDeviation = 0.35f),
            "sigma0.50" to PathAlignmentDecoder.Parameters(keyDeviation = 0.50f),
            "sigma0.60" to PathAlignmentDecoder.Parameters(keyDeviation = 0.60f),
            "mid1.0" to PathAlignmentDecoder.Parameters(middleKeyWeight = 1.0f),
            "mid0.4" to PathAlignmentDecoder.Parameters(middleKeyWeight = 0.4f),
            "path2.0" to PathAlignmentDecoder.Parameters(pathDeviationWeight = 2.0f),
            "path0.5" to PathAlignmentDecoder.Parameters(pathDeviationWeight = 0.5f),
            "lm0.7" to PathAlignmentDecoder.Parameters(languageModelWeight = 0.7f),
            "lm1.4" to PathAlignmentDecoder.Parameters(languageModelWeight = 1.4f),
            "nolength" to PathAlignmentDecoder.Parameters(longGestureWeight = 0f, shortGestureWeight = 0f),
            "noshoot" to PathAlignmentDecoder.Parameters(maxOvershoot = 0f),
            "shoot0.25" to PathAlignmentDecoder.Parameters(overshootWeight = 0.25f),
            "shoot1.0" to PathAlignmentDecoder.Parameters(overshootWeight = 1.0f),
            "sigma0.40" to PathAlignmentDecoder.Parameters(keyDeviation = 0.40f),
            "lm1.3" to PathAlignmentDecoder.Parameters(languageModelWeight = 1.3f),
            "last0.7" to PathAlignmentDecoder.Parameters(lastKeyWeight = 0.7f),
            "last0.5" to PathAlignmentDecoder.Parameters(lastKeyWeight = 0.5f),
            "last0.5-long0.5" to PathAlignmentDecoder.Parameters(lastKeyWeight = 0.5f, longGestureWeight = 0.5f),
            "long2.0" to PathAlignmentDecoder.Parameters(longGestureWeight = 2.0f),
            "end2.0" to PathAlignmentDecoder.Parameters(endpointWeight = 2.0f),
            "sigma0.30" to PathAlignmentDecoder.Parameters(keyDeviation = 0.30f),
            "sigma0.25" to PathAlignmentDecoder.Parameters(keyDeviation = 0.25f),
            "s0.30-long2" to PathAlignmentDecoder.Parameters(keyDeviation = 0.30f, longGestureWeight = 2.0f),
            "s0.30-mid1" to PathAlignmentDecoder.Parameters(keyDeviation = 0.30f, middleKeyWeight = 1.0f),
            "s0.35-end1.5" to PathAlignmentDecoder.Parameters(keyDeviation = 0.35f, endpointWeight = 1.5f),
        ).filter { (parameterName, _) -> selectedNames == null || parameterName in selectedNames }
        for ((language, keyCenters) in listOf("de" to germanKeyCenters, "en" to englishKeyCenters)) {
            val model = loadModel(language)
            val sentences = loadSentences(language)
            for (style in SwipeStyle.entries) {
                if (System.getenv("GLIDE_EVAL_STYLES")?.split(",")?.contains(style.name) == false) continue
                for ((parameterName, parameters) in parameterSets) {
                    for (useContext in listOf(true, false)) {
                        if (!useContext && parameterName != "default") continue
                        val result = evaluate(model, keyCenters, keyWidth, sentences, style, parameters, useContext)
                        report.appendLine(
                            "%s %-7s %-10s context=%-5s top1=%.3f top1-anycase=%.3f top3=%.3f words=%d skipped=%d ms/word=%.2f".format(
                                language, style, parameterName, useContext, result.accuracy,
                                result.caseInsensitiveAccuracy, result.topThreeAccuracy, result.wordCount,
                                result.skippedWordCount, result.millisPerWord,
                            )
                        )
                        if (parameterName == "default" && useContext && style == SwipeStyle.NORMAL) {
                            report.appendLine("   errors: " + result.errors.take(60).joinToString(" "))
                        }
                    }
                }
            }
        }
        File(reportPath).writeText(report.toString())
    }
}

private val replayParameterSets = listOf(
    "default" to PathAlignmentDecoder.Parameters(),
    "bilingual" to PathAlignmentDecoder.Parameters(),
    "noshoot" to PathAlignmentDecoder.Parameters(maxOvershoot = 0f),
    "shoot0.25" to PathAlignmentDecoder.Parameters(overshootWeight = 0.25f),
    "shoot1.0" to PathAlignmentDecoder.Parameters(overshootWeight = 1.0f),
    "shoot2.0max" to PathAlignmentDecoder.Parameters(maxOvershoot = 2.0f),
    "sigma0.40" to PathAlignmentDecoder.Parameters(keyDeviation = 0.40f),
    "sigma0.50" to PathAlignmentDecoder.Parameters(keyDeviation = 0.50f),
    "sigma0.25" to PathAlignmentDecoder.Parameters(keyDeviation = 0.25f),
    "lm1.3" to PathAlignmentDecoder.Parameters(languageModelWeight = 1.3f),
    "lm0.7" to PathAlignmentDecoder.Parameters(languageModelWeight = 0.7f),
    "mid0.4" to PathAlignmentDecoder.Parameters(middleKeyWeight = 0.4f),
    "mid1.0" to PathAlignmentDecoder.Parameters(middleKeyWeight = 1.0f),
    "path0.75" to PathAlignmentDecoder.Parameters(pathDeviationWeight = 0.75f),
    "path3.0" to PathAlignmentDecoder.Parameters(pathDeviationWeight = 3.0f),
    "end0.5" to PathAlignmentDecoder.Parameters(endpointWeight = 0.5f),
    "long0.5" to PathAlignmentDecoder.Parameters(longGestureWeight = 0.5f),
    "last0.7" to PathAlignmentDecoder.Parameters(lastKeyWeight = 0.7f),
    "last0.5" to PathAlignmentDecoder.Parameters(lastKeyWeight = 0.5f),
    "last0.3" to PathAlignmentDecoder.Parameters(lastKeyWeight = 0.3f),
    "last0.5-long0.5" to PathAlignmentDecoder.Parameters(lastKeyWeight = 0.5f, longGestureWeight = 0.5f),
    "last0.5-shoot1" to PathAlignmentDecoder.Parameters(lastKeyWeight = 0.5f, overshootWeight = 1.0f),
    "last0.5-s0.4" to PathAlignmentDecoder.Parameters(lastKeyWeight = 0.5f, keyDeviation = 0.4f),
    "last0.5-lm0.7" to PathAlignmentDecoder.Parameters(lastKeyWeight = 0.5f, languageModelWeight = 0.7f),
)

private val numberPattern = Regex("-?\\d+")
private val keyRecordPattern = Regex("\\{\"char\":\"(.)\",\"x\":(\\d+),\"y\":(\\d+),\"width\":(\\d+)")
private val modelsByLanguage = HashMap<String, GlideLanguageModel>()

private fun decoderForLayoutRecord(
    line: String,
    parameters: PathAlignmentDecoder.Parameters,
    languageOverride: String? = null,
): Pair<PathAlignmentDecoder, GlideLanguageModel> {
    val language = languageOverride ?: Regex("\"locale\":\"([a-z]+)").find(line)!!.groupValues[1]
    val keyCenters = LinkedHashMap<Char, PathAlignmentDecoder.KeyCenter>()
    val keyWidths = ArrayList<Float>()
    for (keyMatch in keyRecordPattern.findAll(line)) {
        keyCenters[keyMatch.groupValues[1][0]] = PathAlignmentDecoder.KeyCenter(
            keyMatch.groupValues[2].toFloat(), keyMatch.groupValues[3].toFloat(),
        )
        keyWidths.add(keyMatch.groupValues[4].toFloat())
    }
    val model = modelsByLanguage.getOrPut(language) {
        File("src/main/assets/ime/glide/$language.fglm").inputStream().use { inputStream ->
            GlideLanguageModel.read(inputStream)
        }
    }
    return PathAlignmentDecoder(keyCenters, keyWidths.sorted()[keyWidths.size / 2], model, parameters) to model
}

private fun pointsOfGlideRecord(line: String): Pair<FloatArray, FloatArray> {
    val pointsText = line.substringAfter("\"points\":[").substringBefore("]")
    val coordinates = numberPattern.findAll(pointsText).map { match -> match.value.toFloat() }.toList()
    return FloatArray(coordinates.size / 2) { pointIndex -> coordinates[pointIndex * 2] } to
        FloatArray(coordinates.size / 2) { pointIndex -> coordinates[pointIndex * 2 + 1] }
}

private class KeyRow(val characters: String, val firstCenterX: Float, val keyDistance: Float, val centerY: Float)

private fun buildKeyCenters(rows: List<KeyRow>): Map<Char, PathAlignmentDecoder.KeyCenter> {
    val keyCenters = LinkedHashMap<Char, PathAlignmentDecoder.KeyCenter>()
    for (row in rows) {
        row.characters.forEachIndexed { column, character ->
            keyCenters[character] = PathAlignmentDecoder.KeyCenter(row.firstCenterX + column * row.keyDistance, row.centerY)
        }
    }
    return keyCenters
}

/**
 * @property targetScatter The standard deviation of the point the finger aims at around the key centre.
 * @property cornerWindow The length of path the finger movement is smoothed over, which cuts the corners.
 */
private enum class SwipeStyle(val targetScatter: Float, val cornerWindow: Float) {
    PRECISE(targetScatter = 0.10f, cornerWindow = 0.4f),
    NORMAL(targetScatter = 0.22f, cornerWindow = 0.9f),
    SLOPPY(targetScatter = 0.32f, cornerWindow = 1.4f),
}

private class EvaluationResult(
    val wordCount: Int,
    val skippedWordCount: Int,
    val accuracy: Double,
    val caseInsensitiveAccuracy: Double,
    val topThreeAccuracy: Double,
    val millisPerWord: Double,
    val errors: List<String>,
)

private val wordPattern = Regex("[\\p{L}]+(?:['\u2019][\\p{L}]+)*|[.!?]+|\\d+")

private fun evaluate(
    model: GlideLanguageModel,
    keyCenters: Map<Char, PathAlignmentDecoder.KeyCenter>,
    keyWidth: Float,
    sentences: List<String>,
    style: SwipeStyle,
    parameters: PathAlignmentDecoder.Parameters = PathAlignmentDecoder.Parameters(),
    useContext: Boolean = true,
    recognizer: PathAlignmentRecognizer? = null,
): EvaluationResult {
    val decoder = PathAlignmentDecoder(keyCenters, keyWidth, model, parameters)
    val random = Random(42)
    var wordCount = 0
    var skippedWordCount = 0
    var correctCount = 0
    var caseInsensitiveCorrectCount = 0
    var topThreeCount = 0
    var decodeNanos = 0L
    val errors = ArrayList<String>()
    for (sentence in sentences) {
        for (match in wordPattern.findAll(sentence)) {
            val word = match.value.replace('\u2019', '\'')
            if (!word[0].isLetter()) {
                continue
            }
            val wordKeyCenters = keyCentersOf(word, keyCenters)
            if (wordKeyCenters == null || wordKeyCenters.size < 2 || model.idOf(word) == GlideLanguageModel.UNKNOWN_WORD_ID &&
                model.idOf(word.replaceFirstChar { firstCharacter -> firstCharacter.lowercaseChar() }) == GlideLanguageModel.UNKNOWN_WORD_ID
            ) {
                skippedWordCount++
                continue
            }
            val textBefore = sentence.substring(0, match.range.first)
            val previousWordId = if (useContext) model.contextWordIdFor(textBefore) else GlideLanguageModel.UNKNOWN_WORD_ID
            val isSentenceStart = model.contextWordIdFor(textBefore) == GlideLanguageModel.SENTENCE_START_ID
            val (pointXs, pointYs) = simulateSwipe(wordKeyCenters, keyWidth, style, random)
            val startNanos = System.nanoTime()
            val candidates = recognizer?.decode(pointXs, pointYs, pointXs.size, textBefore, 8)
                ?: decoder.decode(pointXs, pointYs, pointXs.size, previousWordId, 8)
            decodeNanos += System.nanoTime() - startNanos
            wordCount++
            // The keyboard capitalises the first word of a sentence by itself
            fun matches(candidateWord: String): Boolean {
                return candidateWord == word || isSentenceStart && candidateWord.equals(word, ignoreCase = true)
            }
            val topWord = candidates.firstOrNull()?.word.orEmpty()
            if (matches(topWord)) {
                correctCount++
            } else {
                errors.add("$word->$topWord")
            }
            if (topWord.equals(word, ignoreCase = true)) {
                caseInsensitiveCorrectCount++
            }
            if (candidates.take(3).any { candidate -> matches(candidate.word) }) {
                topThreeCount++
            }
        }
    }
    return EvaluationResult(
        wordCount = wordCount,
        skippedWordCount = skippedWordCount,
        accuracy = correctCount.toDouble() / max(1, wordCount),
        caseInsensitiveAccuracy = caseInsensitiveCorrectCount.toDouble() / max(1, wordCount),
        topThreeAccuracy = topThreeCount.toDouble() / max(1, wordCount),
        millisPerWord = decodeNanos / 1e6 / max(1, wordCount),
        errors = errors,
    )
}

private fun keyCentersOf(
    word: String,
    keyCenters: Map<Char, PathAlignmentDecoder.KeyCenter>,
): List<PathAlignmentDecoder.KeyCenter>? {
    val wordKeyCenters = ArrayList<PathAlignmentDecoder.KeyCenter>()
    for (character in word) {
        if (!character.isLetter()) {
            continue
        }
        val keyCenter = keyCenters[character.lowercaseChar()] ?: return null
        if (wordKeyCenters.lastOrNull() != keyCenter) {
            wordKeyCenters.add(keyCenter)
        }
    }
    return wordKeyCenters
}

private fun simulateSwipe(
    wordKeyCenters: List<PathAlignmentDecoder.KeyCenter>,
    keyWidth: Float,
    style: SwipeStyle,
    random: Random,
): Pair<FloatArray, FloatArray> {
    val stepLength = 0.05f * keyWidth
    val targetXs = FloatArray(wordKeyCenters.size) { keyPosition ->
        wordKeyCenters[keyPosition].x + random.nextGaussian().toFloat() * style.targetScatter * keyWidth
    }
    val targetYs = FloatArray(wordKeyCenters.size) { keyPosition ->
        wordKeyCenters[keyPosition].y + random.nextGaussian().toFloat() * style.targetScatter * keyWidth
    }
    val denseXs = ArrayList<Float>()
    val denseYs = ArrayList<Float>()
    denseXs.add(targetXs[0])
    denseYs.add(targetYs[0])
    for (keyPosition in 1 until targetXs.size) {
        val deltaX = targetXs[keyPosition] - targetXs[keyPosition - 1]
        val deltaY = targetYs[keyPosition] - targetYs[keyPosition - 1]
        val stepCount = max(1, (sqrt(deltaX * deltaX + deltaY * deltaY) / stepLength).toInt())
        for (step in 1..stepCount) {
            denseXs.add(targetXs[keyPosition - 1] + deltaX * step / stepCount)
            denseYs.add(targetYs[keyPosition - 1] + deltaY * step / stepCount)
        }
    }
    val halfWindow = (style.cornerWindow / 0.05f / 2f).toInt()
    val pointXs = ArrayList<Float>()
    val pointYs = ArrayList<Float>()
    for (denseIndex in denseXs.indices step 3) {
        var sumX = 0f
        var sumY = 0f
        for (offset in -halfWindow..halfWindow) {
            val clampedIndex = min(denseXs.size - 1, max(0, denseIndex + offset))
            sumX += denseXs[clampedIndex]
            sumY += denseYs[clampedIndex]
        }
        pointXs.add(sumX / (2 * halfWindow + 1))
        pointYs.add(sumY / (2 * halfWindow + 1))
    }
    pointXs.add(denseXs.last())
    pointYs.add(denseYs.last())
    return pointXs.toFloatArray() to pointYs.toFloatArray()
}
