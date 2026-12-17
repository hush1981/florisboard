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

import android.content.Context
import dev.patrickgold.florisboard.ime.core.Subtype
import dev.patrickgold.florisboard.ime.text.keyboard.TextKey
import dev.patrickgold.florisboard.nlpManager

/**
 * Glide recognizer that aligns the gesture with the path of each word and takes the previous word into account,
 * see [PathAlignmentRecognizer], [PathAlignmentDecoder] and [GlideLanguageModel]. Not thread-safe.
 */
class PathAlignmentGlideTypingClassifier(context: Context) : GlideTypingClassifier {
    companion object {
        private const val INITIAL_POINT_CAPACITY = 256

        /** The language that can be recognized along with a main language. */
        private val SecondaryLanguageByLanguage = mapOf("de" to "en", "en" to "de")

        private fun languageModelAssetPath(language: String) = "ime/glide/$language.fglm"
    }

    private val appContext = context.applicationContext
    private val nlpManager by context.nlpManager()

    private var pointXs = FloatArray(INITIAL_POINT_CAPACITY)
    private var pointYs = FloatArray(INITIAL_POINT_CAPACITY)
    private var pointCount = 0

    private var layoutKeys: List<TextKey> = emptyList()
    private var layoutSubtype: Subtype? = null
    private var recognizer: PathAlignmentRecognizer? = null
    private var recognizerSetup: RecognizerSetup? = null
    private val languageModelsByLanguage = HashMap<String, GlideLanguageModel>()

    /** The text before the cursor at the time of the gesture, null if it is not known. */
    var textBeforeCursor: String? = null

    /** Whether words of the second language (see [SecondaryLanguageByLanguage]) are recognized as well. */
    var secondaryLanguageEnabled: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                buildRecognizer()
            }
        }

    override val ready: Boolean
        get() = recognizer != null

    override fun addGesturePoint(position: GlideTypingGesture.Detector.Position) {
        if (pointCount == pointXs.size) {
            pointXs = pointXs.copyOf(pointCount * 2)
            pointYs = pointYs.copyOf(pointCount * 2)
        }
        pointXs[pointCount] = position.x
        pointYs[pointCount] = position.y
        pointCount++
    }

    override fun setLayout(keyViews: List<TextKey>, subtype: Subtype) {
        layoutKeys = keyViews.toList()
        layoutSubtype = subtype
        buildRecognizer()
    }

    override fun setWordData(subtype: Subtype) {
        if (recognizer == null && layoutSubtype == subtype) {
            buildRecognizer()
        }
    }

    /**
     * Builds the recognizer for the current layout, unless the keys are still where they were when the current
     * recognizer was built. The same keys are passed in again whenever the keyboard is laid out, and they only
     * have their final position after the first layout pass.
     */
    private fun buildRecognizer() {
        val subtype = layoutSubtype ?: return
        val keyCentersByCharacter = LinkedHashMap<Char, PathAlignmentDecoder.KeyCenter>()
        val keyWidths = ArrayList<Float>()
        for (key in layoutKeys) {
            val keyCode = key.baseCode()
            if (keyCode <= 0 || keyCode > Char.MAX_VALUE.code || !Character.isLetter(keyCode)) {
                continue
            }
            val keyCenter = key.visibleBounds.center
            keyCentersByCharacter[keyCode.toChar()] = PathAlignmentDecoder.KeyCenter(keyCenter.x, keyCenter.y)
            keyWidths.add(key.visibleBounds.width)
        }
        keyWidths.sort()
        val keyWidth = keyWidths.getOrElse(keyWidths.size / 2) { 0f }
        if (keyCentersByCharacter.size < 2 || keyWidth <= 0f) {
            recognizer = null
            return
        }
        val language = subtype.primaryLocale.language
        val setup = RecognizerSetup(language, keyCentersByCharacter, keyWidth, secondaryLanguageEnabled)
        if (recognizer != null && setup == recognizerSetup) {
            return
        }
        recognizer = null
        val primaryModel = languageModelFor(language, subtype) ?: return
        val secondaryModel = SecondaryLanguageByLanguage[language]
            ?.takeIf { secondaryLanguageEnabled }
            ?.let { secondaryLanguage -> languageModelFor(secondaryLanguage, subtype = null) }
        recognizer = PathAlignmentRecognizer(
            primaryModel = primaryModel,
            primaryDecoder = PathAlignmentDecoder(keyCentersByCharacter, keyWidth, primaryModel),
            secondaryModel = secondaryModel,
            secondaryDecoder = secondaryModel?.let { model -> PathAlignmentDecoder(keyCentersByCharacter, keyWidth, model) },
        )
        recognizerSetup = setup
    }

    private data class RecognizerSetup(
        val language: String,
        val keyCentersByCharacter: Map<Char, PathAlignmentDecoder.KeyCenter>,
        val keyWidth: Float,
        val secondaryLanguageEnabled: Boolean,
    )

    /**
     * Loads the language model of a language. Languages without a model file fall back to the plain word list of
     * the [subtype] if one is given; that list may still be loading (null is returned then).
     */
    private fun languageModelFor(language: String, subtype: Subtype?): GlideLanguageModel? {
        languageModelsByLanguage[language]?.let { cachedModel -> return cachedModel }
        val loadedModel = runCatching {
            appContext.assets.open(languageModelAssetPath(language)).use { inputStream ->
                GlideLanguageModel.read(inputStream)
            }
        }.getOrNull() ?: run {
            if (subtype == null) {
                return null
            }
            val wordList = nlpManager.getListOfWords(subtype)
            if (wordList.isEmpty()) {
                return null
            }
            GlideLanguageModel.fromWordWeights(wordList) { word -> nlpManager.getFrequencyForWord(subtype, word) * 255.0 }
        }
        languageModelsByLanguage[language] = loadedModel
        return loadedModel
    }

    override fun initGestureFromPointerData(pointerData: GlideTypingGesture.Detector.PointerData) {
        clear()
        for (position in pointerData.positions) {
            addGesturePoint(position)
        }
    }

    override fun getSuggestions(maxSuggestionCount: Int, gestureCompleted: Boolean): List<CharSequence> {
        val activeRecognizer = recognizer ?: return emptyList()
        return activeRecognizer.decode(pointXs, pointYs, pointCount, textBeforeCursor, maxSuggestionCount)
            .map { candidate -> candidate.word }
    }

    override fun clear() {
        pointCount = 0
    }
}
