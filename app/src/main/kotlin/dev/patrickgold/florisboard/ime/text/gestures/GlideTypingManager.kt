/*
 * Copyright (C) 2025 The FlorisBoard Contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.patrickgold.florisboard.ime.text.gestures

import android.content.Context
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.editorInstance
import dev.patrickgold.florisboard.ime.core.Subtype
import dev.patrickgold.florisboard.ime.editor.InputAttributes
import dev.patrickgold.florisboard.ime.nlp.WordSuggestionCandidate
import dev.patrickgold.florisboard.ime.text.keyboard.TextKey
import dev.patrickgold.florisboard.keyboardManager
import dev.patrickgold.florisboard.nlpManager
import dev.patrickgold.florisboard.subtypeManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * Handles the [GlideTypingClassifier]. Basically responsible for linking [GlideTypingGesture.Detector]
 * with [GlideTypingClassifier].
 */
class GlideTypingManager(context: Context) : GlideTypingGesture.Listener {
    companion object {
        private const val MAX_SUGGESTION_COUNT = 8
        private const val SENTENCE_END_CHARACTERS = ".!?"
    }

    private val prefs by FlorisPreferenceStore
    private val keyboardManager by context.keyboardManager()
    private val nlpManager by context.nlpManager()
    private val subtypeManager by context.subtypeManager()
    private val editorInstance by context.editorInstance()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    /**
     * The classifier is not thread-safe and parts of its work are expensive (indexing the word list, classifying a
     * gesture). All access is therefore queued on a single background worker in the order the events came in, which
     * keeps the main thread free and the points of two gestures apart.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val classifierDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val shapeMatchingClassifier by lazy { StatisticalGlideTypingClassifier(context) }
    private val pathAlignmentClassifier by lazy { PathAlignmentGlideTypingClassifier(context) }

    // The following state is only touched on the classifier worker
    private var activeRecognizer: GlideRecognizer? = null
    private var layoutKeys: List<TextKey> = emptyList()
    private var layoutSubtype: Subtype? = null
    val glideRecorder = GlideRecorder(context)
    private val isPreviewPending = AtomicBoolean(false)
    private var lastTime = System.currentTimeMillis()

    private fun launchOnClassifier(action: suspend () -> Unit) {
        scope.launch(classifierDispatcher) { action() }
    }

    /**
     * The classifier of the recognizer chosen in the settings. A recognizer that was not in use before is created
     * and given the current layout first. Must run on the classifier worker.
     */
    private fun activeClassifier(): GlideTypingClassifier {
        val recognizer = prefs.glide.recognizer.get()
        val classifier = when (recognizer) {
            GlideRecognizer.SHAPE_MATCHING -> shapeMatchingClassifier
            GlideRecognizer.PATH_ALIGNMENT -> pathAlignmentClassifier.also { classifier ->
                classifier.secondaryLanguageEnabled = prefs.glide.secondaryLanguage.get()
            }
        }
        if (recognizer != activeRecognizer) {
            activeRecognizer = recognizer
            val subtype = layoutSubtype
            if (subtype != null && layoutKeys.isNotEmpty()) {
                classifier.setLayout(layoutKeys, subtype)
            }
        }
        return classifier
    }

    /**
     * The text before the cursor, from which the path alignment recognizer takes the previous word.
     */
    private fun textBeforeCursor(): String {
        return editorInstance.activeContent.textBeforeSelection
    }

    override fun onGlideComplete(data: GlideTypingGesture.Detector.PointerData) {
        val gestureToRecord = if (prefs.glide.recordGestures.get()) {
            RecordedGesture(data.positions.toList(), System.currentTimeMillis() - data.startTime)
        } else {
            null
        }
        val textBeforeCursor = textBeforeCursor()
        launchOnClassifier {
            pathAlignmentClassifierIfActive()?.textBeforeCursor = textBeforeCursor
            updateSuggestions(
                MAX_SUGGESTION_COUNT,
                commit = true,
                gestureToRecord = gestureToRecord,
                textBeforeCursor = textBeforeCursor,
            )
            activeClassifier().clear()
        }
    }

    override fun onGlideCancelled() {
        launchOnClassifier {
            activeClassifier().clear()
        }
    }

    private fun pathAlignmentClassifierIfActive(): PathAlignmentGlideTypingClassifier? {
        return activeClassifier() as? PathAlignmentGlideTypingClassifier
    }

    override fun onGlideAddPoint(point: GlideTypingGesture.Detector.Position) {
        val normalized = GlideTypingGesture.Detector.Position(point.x, point.y)
        launchOnClassifier {
            activeClassifier().addGesturePoint(normalized)
        }

        val time = System.currentTimeMillis()
        if (prefs.glide.showPreview.get() && time - lastTime > prefs.glide.previewRefreshDelay.get()) {
            lastTime = time
            // Skip this preview if the previous one has not been computed yet, else the worker would fall behind
            if (isPreviewPending.compareAndSet(false, true)) {
                val textBeforeCursor = textBeforeCursor()
                launchOnClassifier {
                    try {
                        pathAlignmentClassifierIfActive()?.textBeforeCursor = textBeforeCursor
                        updateSuggestions(1, commit = false)
                    } finally {
                        isPreviewPending.set(false)
                    }
                }
            }
        }
    }

    /**
     * Change the layout of the internal gesture classifier
     */
    fun setLayout(keys: List<TextKey>) {
        if (keys.isNotEmpty()) {
            val subtype = subtypeManager.activeSubtype
            val keysOfLayout = keys.toList()
            launchOnClassifier {
                layoutKeys = keysOfLayout
                layoutSubtype = subtype
                activeClassifier().setLayout(keysOfLayout, subtype)
                glideRecorder.setLayout(keysOfLayout, subtype)
            }
        }
    }

    /**
     * Called when the word of the last glide was removed again with the delete key.
     */
    fun onGlideWordDeleted() {
        if (prefs.glide.recordGestures.get()) {
            launchOnClassifier {
                glideRecorder.recordDeletionOfLastGlide()
            }
        }
    }

    private class RecordedGesture(
        val positions: List<GlideTypingGesture.Detector.Position>,
        val durationMillis: Long,
    )

    /**
     * Many German words exist both as a lowercase word and as a capitalised noun ("essen" / "Essen"), but a word list
     * can only guess which one was meant. The capitalised spelling is therefore offered as the first alternative.
     */
    private fun capitalizedAlternativeFor(committedWord: String): String? {
        val primaryLocale = subtypeManager.activeSubtype.primaryLocale
        if (primaryLocale.language != "de" || committedWord.isEmpty() || !committedWord[0].isLowerCase()) {
            return null
        }
        return committedWord.replaceFirstChar { firstChar -> firstChar.titlecase(primaryLocale.base) }
    }

    /**
     * A glided word is separated from the text before it by a space that is only inserted together with the
     * word. Right after the end of a sentence ("gut.") the editor therefore does not ask for a capital letter yet,
     * and auto-capitalization would not apply to the glided word. This does it for that case.
     */
    private fun capitalizedAfterSentenceEnd(word: String, textBeforeCursor: String?): String {
        if (textBeforeCursor == null || word.isEmpty() || !word[0].isLowerCase()) {
            return word
        }
        val lastCharacter = textBeforeCursor.lastOrNull() ?: return word
        val primaryLocale = subtypeManager.activeSubtype.primaryLocale
        val mayCapitalize = prefs.correction.autoCapitalization.get() &&
            primaryLocale.supportsCapitalization &&
            editorInstance.activeInfo.inputAttributes.capsMode != InputAttributes.CapsMode.NONE
        if (!mayCapitalize || lastCharacter !in SENTENCE_END_CHARACTERS) {
            return word
        }
        return word.replaceFirstChar { firstChar -> firstChar.titlecase(primaryLocale.base) }
    }

    /**
     * Asks gesture classifier for suggestions and then passes that on to the smartbar.
     * Also commits the most confident suggestion if [commit] is set. Must run on the classifier worker.
     * NB: only fetches [MAX_SUGGESTION_COUNT] suggestions.
     */
    private suspend fun updateSuggestions(
        maxSuggestionsToShow: Int,
        commit: Boolean,
        gestureToRecord: RecordedGesture? = null,
        textBeforeCursor: String? = null,
    ) {
        val classifier = activeClassifier()
        if (!classifier.ready) {
            // The word list may not have been loaded yet when the layout was set, so ask for it again.
            classifier.setWordData(subtypeManager.activeSubtype)
        }
        if (!classifier.ready) {
            return
        }

        val suggestions = classifier.getSuggestions(MAX_SUGGESTION_COUNT, true).map { suggestion -> suggestion.toString() }
        if (gestureToRecord != null) {
            glideRecorder.recordGlide(
                positions = gestureToRecord.positions,
                durationMillis = gestureToRecord.durationMillis,
                recognizer = activeRecognizer?.name.orEmpty(),
                committedWord = suggestions.firstOrNull().orEmpty(),
                candidates = suggestions,
            )
        }

        withContext(Dispatchers.Main) {
            val suggestionList = buildList {
                suggestions.subList(
                    1.coerceAtMost(min(commit.compareTo(false), suggestions.size)),
                    maxSuggestionsToShow.coerceAtMost(suggestions.size)
                ).map { keyboardManager.fixCase(it) }.forEach {
                    add(WordSuggestionCandidate(it, confidence = 1.0))
                }
            }

            nlpManager.suggestDirectly(suggestionList)
            if (commit && suggestions.isNotEmpty()) {
                val wordToCommit = capitalizedAfterSentenceEnd(suggestions.first(), textBeforeCursor)
                val committedWord = keyboardManager.fixCase(wordToCommit)
                nlpManager.setGlideAlternatives(
                    committedWord = committedWord,
                    alternatives = buildList {
                        capitalizedAlternativeFor(committedWord)?.let { capitalizedWord ->
                            add(WordSuggestionCandidate(capitalizedWord, confidence = 1.0))
                        }
                        addAll(suggestionList)
                    },
                )
                keyboardManager.commitGesture(wordToCommit)
            }
        }
    }
}
