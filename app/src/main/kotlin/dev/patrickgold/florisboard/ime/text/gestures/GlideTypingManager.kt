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
    }

    private val prefs by FlorisPreferenceStore
    private val keyboardManager by context.keyboardManager()
    private val nlpManager by context.nlpManager()
    private val subtypeManager by context.subtypeManager()

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    /**
     * The classifier is not thread-safe and parts of its work are expensive (indexing the word list, classifying a
     * gesture). All access is therefore queued on a single background worker in the order the events came in, which
     * keeps the main thread free and the points of two gestures apart.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val classifierDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val glideTypingClassifier = StatisticalGlideTypingClassifier(context)
    val glideRecorder = GlideRecorder(context)
    private val isPreviewPending = AtomicBoolean(false)
    private var lastTime = System.currentTimeMillis()

    private fun launchOnClassifier(action: suspend () -> Unit) {
        scope.launch(classifierDispatcher) { action() }
    }

    override fun onGlideComplete(data: GlideTypingGesture.Detector.PointerData) {
        val gestureToRecord = if (prefs.glide.recordGestures.get()) {
            RecordedGesture(data.positions.toList(), System.currentTimeMillis() - data.startTime)
        } else {
            null
        }
        launchOnClassifier {
            updateSuggestions(MAX_SUGGESTION_COUNT, commit = true, gestureToRecord = gestureToRecord)
            glideTypingClassifier.clear()
        }
    }

    override fun onGlideCancelled() {
        launchOnClassifier {
            glideTypingClassifier.clear()
        }
    }

    override fun onGlideAddPoint(point: GlideTypingGesture.Detector.Position) {
        val normalized = GlideTypingGesture.Detector.Position(point.x, point.y)
        launchOnClassifier {
            glideTypingClassifier.addGesturePoint(normalized)
        }

        val time = System.currentTimeMillis()
        if (prefs.glide.showPreview.get() && time - lastTime > prefs.glide.previewRefreshDelay.get()) {
            lastTime = time
            // Skip this preview if the previous one has not been computed yet, else the worker would fall behind
            if (isPreviewPending.compareAndSet(false, true)) {
                launchOnClassifier {
                    try {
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
            launchOnClassifier {
                glideTypingClassifier.setLayout(keys, subtype)
                glideRecorder.setLayout(keys, subtype)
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
     * Asks gesture classifier for suggestions and then passes that on to the smartbar.
     * Also commits the most confident suggestion if [commit] is set. Must run on the classifier worker.
     * NB: only fetches [MAX_SUGGESTION_COUNT] suggestions.
     */
    private suspend fun updateSuggestions(
        maxSuggestionsToShow: Int,
        commit: Boolean,
        gestureToRecord: RecordedGesture? = null,
    ) {
        if (!glideTypingClassifier.ready) {
            // The word list may not have been loaded yet when the layout was set, so ask for it again.
            glideTypingClassifier.setWordData(subtypeManager.activeSubtype)
        }
        if (!glideTypingClassifier.ready) {
            return
        }

        val suggestions = glideTypingClassifier.getSuggestions(MAX_SUGGESTION_COUNT, true)
        if (gestureToRecord != null) {
            glideRecorder.recordGlide(
                positions = gestureToRecord.positions,
                durationMillis = gestureToRecord.durationMillis,
                recognizer = "shape-matching",
                committedWord = suggestions.firstOrNull()?.toString().orEmpty(),
                candidates = suggestions.map { suggestion -> suggestion.toString() },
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
                val committedWord = keyboardManager.fixCase(suggestions.first())
                nlpManager.setGlideAlternatives(
                    committedWord = committedWord,
                    alternatives = buildList {
                        capitalizedAlternativeFor(committedWord)?.let { capitalizedWord ->
                            add(WordSuggestionCandidate(capitalizedWord, confidence = 1.0))
                        }
                        addAll(suggestionList)
                    },
                )
                keyboardManager.commitGesture(suggestions.first())
            }
        }
    }
}
