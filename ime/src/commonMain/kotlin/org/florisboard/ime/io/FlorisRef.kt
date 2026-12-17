/*
 * Copyright (C) 2021-2026 The FlorisBoard Contributors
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

package org.florisboard.ime.io

import dev.patrickgold.jetpref.datastore.model.PreferenceSerializer
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import okio.Path
import okio.Path.Companion.toPath
import org.k3lp.lib.meta.source.SourceFileRef

/**
 * A universal resource reference, capable to point to destinations within
 * FlorisBoard's APK assets, cache and internal storage, and external resources
 * provided to FlorisBoard via content URIs.
 *
 * [io.ktor.http.Url] is used as the underlying implementation for storing the
 * reference and also handles parsing of raw string Urls.
 *
 * The reference is immutable. If a change is required, consider constructing
 * a new reference with the provided builder methods.
 */
@Serializable(with = FlorisRef.Serializer::class)
@JvmInline
value class FlorisRef private constructor(private val url: Url) : SourceFileRef {
    companion object {
        internal val PROTOCOL_FLIO = URLProtocol.createOrDefault("flio")
        internal val PROTOCOL_FLEX = URLProtocol.createOrDefault("flex")

        internal const val FS_ASSETS = "assets"

        internal const val FS_CACHE = "cache"

        internal const val FS_DATA = "data"

        private val OKIO_ROOT_PATH = "/".toPath()

        private fun from(protocol: URLProtocol, host: String, path: String): FlorisRef {
            val urlBuilder = URLBuilder(
                protocol = protocol,
                host = host,
                pathSegments = path.toPath(normalize = true).segments,
            )
            return FlorisRef(urlBuilder.build())
        }

        private fun flio(fsId: String, path: String): FlorisRef = from(PROTOCOL_FLIO, fsId, path)

        /**
         * Constructs a new [FlorisRef] pointing to a resource within the
         * FlorisBoard APK assets.
         *
         * @param path The relative path from the APK assets root the resource
         *  is located.
         *
         * @return The newly constructed reference.
         */
        fun flioAssets(path: String): FlorisRef = flio(FS_ASSETS, path)

        /**
         * Constructs a new [FlorisRef] pointing to a resource within the
         * cache storage of FlorisBoard.
         *
         * @param path The relative path from the cache root directory.
         *
         * @return The newly constructed reference.
         */
        fun flioCache(path: String): FlorisRef = flio(FS_CACHE, path)

        /**
         * Constructs a new [FlorisRef] pointing to a resource within the persistent
         * app data storage of FlorisBoard.
         *
         * @param path The relative path from the internal storage root directory.
         *
         * @return The newly constructed reference.
         */
        fun flioData(path: String): FlorisRef = flio(FS_DATA, path)

        fun flex(extId: String, path: String): FlorisRef = from(PROTOCOL_FLEX, extId, path)

        /**
         * Constructs a new reference from given [str], this can point to any
         * destination, regardless of within FlorisBoard or not.
         *
         * @param str An RFC 2396-compliant, encoded URI string.
         *
         * @return The newly constructed reference.
         */
        fun from(str: String): FlorisRef = FlorisRef(Url(str))
    }

    /**
     * True if the scheme and authority indicates a reference to a FlorisBoard APK asset
     * resource, false otherwise.
     */
    val isFlioAssets: Boolean
        get() = url.protocol == PROTOCOL_FLIO && url.host == FS_ASSETS

    /**
     * True if the scheme indicates a reference to a FlorisBoard cache
     * resource, false otherwise.
     */
    val isFlioCache: Boolean
        get() = url.protocol == PROTOCOL_FLIO && url.host == FS_CACHE

    /**
     * True if the scheme indicates a reference to a FlorisBoard internal
     * storage resource, false otherwise.
     */
    val isFlioData: Boolean
        get() = url.protocol == PROTOCOL_FLIO && url.host == FS_DATA

    /**
     * Returns the scheme of this URI, or an empty string if no scheme is
     * specified.
     */
    val protocolName: String
        get() = url.protocol.name

    /**
     * Returns the authority of this URI, or an empty string if no authority
     * is specified.
     */
    val host: String
        get() = url.host

    val okioAbsPath: Path
        get() = url.encodedPath.toPath(normalize = true)

    /**
     * Returns the relative path of this URI, without a leading forward slash.
     * Works only for assets, cache or internal references.
     */
    val okioRelPath: Path
        get() = okioAbsPath.relativeTo(OKIO_ROOT_PATH)

    /**
     * Returns the name segment of the relative path, that is the last segment in
     * relative path separated by a slash. Returns the full relative path if no
     * slashes are present.
     */
    val okioPathName: String
        get() = okioAbsPath.name

    val parentRef: FlorisRef?
        get() {
            val parent = okioAbsPath.parent ?: return null
            return URLBuilder(url).run {
                pathSegments = parent.segments
                FlorisRef(build())
            }
        }

    /**
     * Returns a new reference appending given [relPathStr] to this ref.
     *
     * @param relPathStr The relative path to append.
     *
     * @return The newly constructed reference.
     */
    fun subRef(relPathStr: String): FlorisRef {
        val relPath = relPathStr.toPath(normalize = true)
        require(relPath.isRelative)
        val newAbsPath = (okioAbsPath / relPath).normalized()
        return URLBuilder(url).run {
            pathSegments = newAbsPath.segments
            FlorisRef(build())
        }
    }

    fun relativeTo(other: FlorisRef): String {
        require(isFlioAssets && other.isFlioAssets || isFlioCache && other.isFlioCache || isFlioData && other.isFlioData) {
            "relativeTo behavior is only defined for assets/cache/internal refs"
        }
        val relPath = okioAbsPath.relativeTo(other.okioAbsPath)
        return relPath.toString()
    }

    /**
     * Returns the encoded string representation of this URI.
     */
    override fun toString(): String {
        return url.toString()
    }

    object Serializer : PreferenceSerializer<FlorisRef>, KSerializer<FlorisRef> {
        override val descriptor = PrimitiveSerialDescriptor("FlorisRef", PrimitiveKind.STRING)

        override fun serialize(value: FlorisRef): String {
            return value.toString()
        }

        override fun serialize(encoder: Encoder, value: FlorisRef) {
            encoder.encodeString(value.toString())
        }

        override fun deserialize(value: String): FlorisRef {
            return from(value)
        }

        override fun deserialize(decoder: Decoder): FlorisRef {
            return from(decoder.decodeString())
        }
    }
}
