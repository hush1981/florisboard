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
 * see [PathAlignmentDecoder] and [GlideLanguageModel]. Not thread-safe.
 */
class PathAlignmentGlideTypingClassifier(context: Context) : GlideTypingClassifier {
    companion object {
        private const val INITIAL_POINT_CAPACITY = 256

        private fun languageModelAssetPath(language: String) = "ime/glide/$language.fglm"
    }

    private val appContext = context.applicationContext
    private val nlpManager by context.nlpManager()

    private var pointXs = FloatArray(INITIAL_POINT_CAPACITY)
    private var pointYs = FloatArray(INITIAL_POINT_CAPACITY)
    private var pointCount = 0

    private var layoutKeys: List<TextKey> = emptyList()
    private var layoutSubtype: Subtype? = null
    private var decoder: PathAlignmentDecoder? = null
    private var decoderGeometry: DecoderGeometry? = null
    private var languageModel: GlideLanguageModel? = null
    private var languageModelLanguage: String? = null

    /** The text before the cursor at the time of the gesture, null if it is not known. */
    var textBeforeCursor: String? = null

    override val ready: Boolean
        get() = decoder != null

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
        buildDecoder()
    }

    override fun setWordData(subtype: Subtype) {
        if (decoder == null && layoutSubtype == subtype) {
            buildDecoder()
        }
    }

    /**
     * Builds the decoder for the current layout, unless the keys are still where they were when the current
     * decoder was built. The same keys are passed in again whenever the keyboard is laid out, and they only have
     * their final position after the first layout pass.
     */
    private fun buildDecoder() {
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
            decoder = null
            return
        }
        val geometry = DecoderGeometry(subtype.primaryLocale.language, keyCentersByCharacter, keyWidth)
        if (decoder != null && geometry == decoderGeometry) {
            return
        }
        decoder = null
        val model = languageModelFor(subtype) ?: return
        decoder = PathAlignmentDecoder(keyCentersByCharacter, keyWidth, model)
        decoderGeometry = geometry
    }

    private data class DecoderGeometry(
        val language: String,
        val keyCentersByCharacter: Map<Char, PathAlignmentDecoder.KeyCenter>,
        val keyWidth: Float,
    )

    /**
     * Loads the language model of the subtype's language. Languages without a model file fall back to the plain
     * word list of the subtype, which may still be loading (null is returned then).
     */
    private fun languageModelFor(subtype: Subtype): GlideLanguageModel? {
        val language = subtype.primaryLocale.language
        languageModel?.let { cachedModel ->
            if (languageModelLanguage == language) {
                return cachedModel
            }
        }
        val loadedModel = runCatching {
            appContext.assets.open(languageModelAssetPath(language)).use { inputStream ->
                GlideLanguageModel.read(inputStream)
            }
        }.getOrNull() ?: run {
            val wordList = nlpManager.getListOfWords(subtype)
            if (wordList.isEmpty()) {
                return null
            }
            GlideLanguageModel.fromWordWeights(wordList) { word -> nlpManager.getFrequencyForWord(subtype, word) * 255.0 }
        }
        languageModel = loadedModel
        languageModelLanguage = language
        return loadedModel
    }

    override fun initGestureFromPointerData(pointerData: GlideTypingGesture.Detector.PointerData) {
        clear()
        for (position in pointerData.positions) {
            addGesturePoint(position)
        }
    }

    override fun getSuggestions(maxSuggestionCount: Int, gestureCompleted: Boolean): List<CharSequence> {
        val activeDecoder = decoder ?: return emptyList()
        val model = languageModel ?: return emptyList()
        val previousWordId = textBeforeCursor?.let { text -> model.contextWordIdFor(text) }
            ?: GlideLanguageModel.UNKNOWN_WORD_ID
        return activeDecoder.decode(pointXs, pointYs, pointCount, previousWordId, maxSuggestionCount)
            .map { candidate -> candidate.word }
    }

    override fun clear() {
        pointCount = 0
    }
}
