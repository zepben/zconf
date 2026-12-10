/*
 * Copyright 2026 Zeppelin Bend Pty Ltd
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package com.zepben.zconf.sources

import com.zepben.zconf.model.CompositeConfig
import com.zepben.zconf.model.ConfigArray
import com.zepben.zconf.model.ConfigElement
import com.zepben.zconf.model.ConfigObject
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.io.readString
import kotlinx.serialization.json.*

const val OPTIONAL_REF = "\$optionalRef"
const val SECRET_REF = "\$secretRef"

class SecretReferenceException(message: String) : IllegalArgumentException(message)

open class JsonFileSourceProcessor(input: String) : SourceProcessor(input) {

    private val logger = KotlinLogging.logger {}

    override fun execute(): ConfigElement {
        try {
            val contents = SystemFileSystem.source(Path(input)).buffered().readString()
            val json = parseJsonRedacted(contents, "'$input'")
            require(json is JsonObject) { "Expected a JSON object in '$input'" }
            val resolvedJson = resolveReferences(json, baseFile = Path(input))
                ?: return ConfigObject()

            return convertToIntermediateForm(resolvedJson)

        } catch (e: SecretReferenceException) {
            logger.error(e) { "Failed to read secretRef file at $input.. bailing out.." }
            throw e
        } catch (e: Exception) {
            throw IllegalArgumentException("Failed to read JSON file at $input", e)
        }
    }

    /**
     * Parse [text] as JSON without letting the parser's diagnostic escape. kotlinx.serialization includes an excerpt of the
     * input in its exception messages, and the input may hold secrets, so the failure names only [source] and has no cause.
     */
    protected fun parseJsonRedacted(text: String, source: String): JsonElement =
        try {
            Json.Default.parseToJsonElement(text)
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid JSON in $source")
        }

    protected fun convertToIntermediateForm(json: JsonElement): ConfigObject {
        require(json is JsonObject)
        val accumulator = ConfigObject() // just assume that we always return a full json document
        convertToIntermediateForm(json, "", accumulator)
        return accumulator
    }

    private fun resolveReferences(element: JsonElement, baseFile: Path): JsonElement? {
        return when (element) {
            is JsonObject -> {


                /*
                 Handle $secretRefs. This feature replaces a single, scalar value, within a larger object. For example:

                     {
                       "username": "Obama",
                       "password": { "$secretRef": "file:///obama/password.txt" }
                     }

                 Would populate the password, or fail if there was an issue reading /obama/password.txt

                */
                if (SECRET_REF in element) {
                    return resolveSecretReference(element, baseFile)
                }
                /*
                 Handle $optionalRefs. The semantics work as follows. Given the following:
                      "metricsDatabase": {
                        "$optionalRef": "file:///path/to/metrics/config.json"
                      }

                 In the case that the config.json exists and is the valid JSON, "metricsDatabase" will refernce it.
                 In the case that it does not exist, "metricsDatabase" key will be removed.
                 In the case that it exists but is not valid JSON, then we log an error and fail.
                 */
                val ref = element[OPTIONAL_REF]?.jsonPrimitive?.contentOrNull
                if (ref != null) {
                    require(ref.startsWith("file://")) {
                        "$OPTIONAL_REF must use file:// scheme at $baseFile, got: $ref"
                    }

                    val refPath = Path(ref.removePrefix("file://"))

                    val metadata = SystemFileSystem.metadataOrNull(refPath)
                    if (metadata == null) {
                        logger.debug { "Skipping $OPTIONAL_REF to missing file: $refPath" }
                        return null
                    }

                    require(metadata.isRegularFile) { "Expected a regular file at $refPath" }
                    val contents = SystemFileSystem.source(refPath).buffered().readString()
                    val resolved = parseJsonRedacted(
                        contents,
                        "$OPTIONAL_REF target '$refPath' (referenced from $baseFile)",
                    )
                    return resolveReferences(resolved, refPath)
                }

                JsonObject(
                    element.mapNotNull { (k, v) ->
                        resolveReferences(v, baseFile)?.let { k to it }
                    }.toMap()
                )
            }

            is JsonArray -> JsonArray(
                element.mapNotNull { resolveReferences(it, baseFile) }
            )

            else -> element
        }
    }

    private fun resolveSecretReference(
        directive: JsonObject,
        baseFile: Path,
    ): JsonPrimitive {
        try {
            require(directive.size == 1)
            val ref = (directive[SECRET_REF] as? JsonPrimitive)
                ?.takeIf { it.isString }
                ?.content
            require(ref?.startsWith("file://") == true)

            val refPath = Path(ref.removePrefix("file://"))
            require(SystemFileSystem.metadataOrNull(refPath)?.isRegularFile == true)

            val bytes = SystemFileSystem.source(refPath).buffered().use { it.readByteArray() }
            val value = bytes.decodeToString(throwOnInvalidSequence = true)
            return JsonPrimitive(value)
        } catch (_: Exception) {
            throw SecretReferenceException(
                "Failed to resolve $SECRET_REF in '$baseFile'"
            )
        }
    }

    private fun convertToIntermediateForm(json: JsonElement, path: String, thing: CompositeConfig) {
        when (json) {
            is JsonNull -> return // We don't care about nulls
            is JsonPrimitive -> thing[path.removePrefix(".")] = json.toKotlinValue()
            is JsonArray -> {
                val arr = ConfigArray().apply {
                    thing[path] = this
                } // Create the ConfigArray here and don't rely on the model doing it.
                json.forEachIndexed { index, nextElement ->
                    val (newPath, obj) = if (nextElement is JsonObject)
                        "" to ConfigObject().apply {
                            arr[index.toString()] = this
                        } // If the nextElement is a JsonObject, we create a new ConfigObject and assign it to the array at the index.
                    else
                        index.toString() to arr

                    convertToIntermediateForm(nextElement, newPath, obj)
                }
            }

            is JsonObject -> json.entries.forEach { (key, nextElement) ->
                convertToIntermediateForm(
                    nextElement,
                    key.replace(
                        ".",
                        "__"
                    ), // NOTE: We do this key replacement of 'dots' with double underscores to be able to differentiate between nested objects and JSON object keys that contain 'dots' in them.
                    if (nextElement is JsonObject) ConfigObject().apply {
                        thing[key] = this
                    } else thing // Create the ConfigObject here and don't rely on the model doing it.
                )
            }
        }
    }

    private fun JsonPrimitive.toKotlinValue(): Any? =
        when {
            this is JsonNull -> null
            isString -> content
            booleanOrNull != null -> boolean
            longOrNull != null -> long
            doubleOrNull != null -> double
            intOrNull != null -> int
            floatOrNull != null -> float
            else -> content
        }
}
