/*
 * Copyright 2024 Zeppelin Bend Pty Ltd
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package com.zepben.zconf

import com.zepben.zconf.sources.*

data class SourceTypeParseResult(val type: SourceType, val param: String)

enum class SourceType(val protocol: String, val sourceProcessor: (String) -> SourceProcessor) {
    NULL("null", ::NullSourceProcessor),
    ENV_BLOB_GZ("env-blob-gz", ::EnvBlobGzSourceProcessor),
    ENV_BLOB("env-blob", ::EnvBlobSourceProcessor),
    ENV_PREFIX("env-prefix", ::EnvPrefixSourceProcessor),
    FILE("file", ::JsonFileSourceProcessor),;

    companion object  {
        private const val PROTOCOL_SEPARATOR = "://"

        fun parse(input: String): SourceTypeParseResult {
            val parts = input.split(PROTOCOL_SEPARATOR, limit = 2)
            require(parts.size == 2) { "Expected scheme://argument" }
            val (scheme, arg) = parts
            val type = requireNotNull(entries.firstOrNull { it.protocol == scheme }) { "Unknown source type: $scheme" }
            require(type == NULL || arg.isNotBlank()) { "Missing argument for $scheme" }
            return SourceTypeParseResult(type, arg)
        }
    }
}
