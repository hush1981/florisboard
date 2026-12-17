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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import kotlin.math.roundToInt

/**
 * Writes glide gestures and what was recognized for them into a file in the private storage of the app, so that
 * wrongly recognized words can be analysed. Recording is opt-in, the file never leaves the device unless the user
 * exports it.
 *
 * The file holds one JSON object per line: "layout" records with the position of each letter key, "glide" records
 * with the points of a gesture, the committed word and the other candidates, and "deleted" records when the word
 * of the last glide was removed again with the delete key.
 */
class GlideRecorder(context: Context) {
    companion object {
        private const val RECORDING_FILE_NAME = "glide-recording.jsonl"
        private const val MAX_RECORDING_SIZE_BYTES = 8L * 1024 * 1024
    }

    private val recordingFile = File(context.filesDir, RECORDING_FILE_NAME)
    private var pendingLayoutRecord: String? = null
    private var hasGlideSinceLastDeletion = false

    val recordingSizeBytes: Long
        get() = if (recordingFile.exists()) recordingFile.length() else 0L

    /** Remembers the layout; it is written together with the next glide so that unused layouts leave no trace. */
    @Synchronized
    fun setLayout(keys: List<TextKey>, subtype: Subtype) {
        val keyRecords = JSONArray()
        for (key in keys) {
            val keyCode = key.baseCode()
            if (keyCode <= 0 || !Character.isLetter(keyCode)) {
                continue
            }
            keyRecords.put(
                JSONObject()
                    .put("char", String(Character.toChars(keyCode)))
                    .put("x", key.visibleBounds.center.x.roundToInt())
                    .put("y", key.visibleBounds.center.y.roundToInt())
                    .put("width", key.visibleBounds.width.roundToInt())
                    .put("height", key.visibleBounds.height.roundToInt())
            )
        }
        pendingLayoutRecord = JSONObject()
            .put("type", "layout")
            .put("locale", subtype.primaryLocale.languageTag())
            .put("keys", keyRecords)
            .toString()
    }

    @Synchronized
    fun recordGlide(
        positions: List<GlideTypingGesture.Detector.Position>,
        durationMillis: Long,
        recognizer: String,
        committedWord: String,
        candidates: List<String>,
    ) {
        if (recordingSizeBytes > MAX_RECORDING_SIZE_BYTES) {
            return
        }
        val pointRecords = JSONArray()
        for (position in positions) {
            pointRecords.put(position.x.roundToInt()).put(position.y.roundToInt())
        }
        val glideRecord = JSONObject()
            .put("type", "glide")
            .put("time", System.currentTimeMillis())
            .put("duration_ms", durationMillis)
            .put("recognizer", recognizer)
            .put("committed", committedWord)
            .put("candidates", JSONArray(candidates))
            .put("points", pointRecords)
            .toString()
        val layoutRecord = pendingLayoutRecord
        pendingLayoutRecord = null
        appendLines(listOfNotNull(layoutRecord, glideRecord))
        hasGlideSinceLastDeletion = true
    }

    /** Notes that the word of the last recorded glide was deleted again, which usually means it was wrong. */
    @Synchronized
    fun recordDeletionOfLastGlide() {
        if (!hasGlideSinceLastDeletion) {
            return
        }
        hasGlideSinceLastDeletion = false
        appendLines(listOf(JSONObject().put("type", "deleted").put("time", System.currentTimeMillis()).toString()))
    }

    private fun appendLines(lines: List<String>) {
        runCatching {
            recordingFile.appendText(lines.joinToString(separator = "") { line -> line + "\n" })
        }
    }

    @Synchronized
    fun exportTo(outputStream: OutputStream) {
        if (recordingFile.exists()) {
            recordingFile.inputStream().use { inputStream -> inputStream.copyTo(outputStream) }
        }
    }

    @Synchronized
    fun clear() {
        recordingFile.delete()
        hasGlideSinceLastDeletion = false
    }
}
