/*
 * Copyright 2024 Zeppelin Bend Pty Ltd
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package com.zepben.zconf.sources

import com.zepben.zconf.model.ConfigObject
import com.zepben.zconf.model.ConfigValue
import io.kotest.core.spec.style.FunSpec
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.cinterop.*
import kotlinx.io.Buffer
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import platform.posix.getcwd

@OptIn(ExperimentalForeignApi::class)
class JsonFileSourceProcessorTest : FunSpec({

    val currentWorkingDir = memScoped {
        val tmp = allocArray<ByteVar>(512)
        getcwd(tmp, 512.convert())
        tmp.toKString()
    }

    val fixtures = "$currentWorkingDir/src/nativeTest/resources/fixtures"
    val optionalRefFixtures = "$fixtures/optional-ref"
    val testConfigDir = "$currentWorkingDir/build/zconf-test-fixtures"

    fun fileRef(absolutePath: String) = "file://$absolutePath"

    fun writeTestConfig(name: String, json: String): String {
        val path = Path("$testConfigDir/$name")
        path.parent?.let { SystemFileSystem.createDirectories(it) }
        SystemFileSystem.sink(path).use { sink ->
            val buffer = Buffer().apply { write(json.encodeToByteArray()) }
            sink.write(buffer, buffer.size)
        }
        return path.toString()
    }

    fun writeTestBytes(name: String, bytes: ByteArray): String {
        val path = Path("$testConfigDir/$name")
        path.parent?.let { SystemFileSystem.createDirectories(it) }
        SystemFileSystem.sink(path).use { sink ->
            val buffer = Buffer().apply { write(bytes) }
            sink.write(buffer, buffer.size)
        }
        return path.toString()
    }

    val secretMarker = "SYNTHETIC-SECRET-MARKER"

    fun loadConfig(mainPath: String): ConfigObject =
        JsonFileSourceProcessor(mainPath).properties as ConfigObject

    fun ConfigObject.shouldBeEmpty() {
        contents().isEmpty() shouldBe true
    }

    fun ConfigObject.shouldHavePaths(expected: Map<String, ConfigValue<*>?>) {
        expected.forEach { (path, value) -> this[path] shouldBe value }
    }

    context("basic file loading") {
        test("rejects a missing required file") {
            shouldThrow<IllegalArgumentException> { loadConfig("$currentWorkingDir/fake/directory/fake.json") }
        }

        test("invalid JSON diagnostic names the file without quoting its contents") {
            val path = writeTestConfig("malformed-top-level.json", """{ "password": "$secretMarker", """)

            val diagnostic = shouldThrow<IllegalArgumentException> { loadConfig(path) }.stackTraceToString()

            diagnostic shouldContain path
            diagnostic shouldNotContain secretMarker
        }

        test("parses a complex JSON var") {
            loadConfig("$fixtures/sample.json").shouldHavePaths(
                mapOf(
                    "menu.id" to ConfigValue("file"),
                    "menu.value" to ConfigValue("File"),
                    "menu.popup.menuitem.0.value" to ConfigValue("New"),
                    "menu.popup.v1__kubernetes__zepben__com/node-class" to ConfigValue("high-memory"),
                    "menu.numberThree" to ConfigValue(3L),
                    "menu.numberThreeString" to ConfigValue("3"),
                    "menu.pi" to ConfigValue(3.14),
                    "menu.piString" to ConfigValue("3.14"),
                    "menu.isTrue" to ConfigValue(true),
                    "menu.isTrueString" to ConfigValue("true"),
                ),
            )
        }
    }

    context("\$optionalRef") {
        test("inlines optional ref when target exists") {
            val path = writeTestConfig(
                "present-ref.json",
                """
                {
                  "app": { "name": "parent" },
                  "metricsDatabase": {
                    "$OPTIONAL_REF": "${fileRef("$optionalRefFixtures/ref-target.json")}"
                  }
                }
                """.trimIndent(),
            )
            val config = loadConfig(path)

            config.shouldHavePaths(
                mapOf(
                    "app.name" to ConfigValue("parent"),
                    "metricsDatabase.host" to ConfigValue("db.example.com"),
                    "metricsDatabase.port" to ConfigValue(5432L),
                ),
            )
        }

        test("omits key when optional ref target is missing") {
            val path = writeTestConfig(
                "missing-ref.json",
                """
                {
                  "app": { "name": "parent" },
                  "metricsDatabase": {
                    "$OPTIONAL_REF": "${fileRef("$optionalRefFixtures/does-not-exist.json")}"
                  }
                }
                """.trimIndent(),
            )
            val config = loadConfig(path)

            config.shouldHavePaths(
                mapOf(
                    "app.name" to ConfigValue("parent"),
                    "metricsDatabase" to null,
                ),
            )
        }

        test("invalid JSON diagnostic for a referenced file names both files without quoting the target's contents") {
            val target = writeTestConfig("malformed-ref-target.json", """{ "password": "$secretMarker", """)
            val path = writeTestConfig(
                "malformed-ref.json",
                """
                {
                  "metricsDatabase": {
                    "$OPTIONAL_REF": "${fileRef(target)}"
                  }
                }
                """.trimIndent(),
            )

            val diagnostic = shouldThrow<IllegalArgumentException> { loadConfig(path) }.stackTraceToString()

            diagnostic shouldContain target
            diagnostic shouldContain path
            diagnostic shouldNotContain secretMarker
        }
        
        test("removes array element when optional ref target is missing") {
            val path = writeTestConfig(
                "array-missing-ref.json",
                """
                {
                  "items": [
                    { "$OPTIONAL_REF": "${fileRef("$optionalRefFixtures/array-ref-target.json")}" },
                    { "$OPTIONAL_REF": "${fileRef("$optionalRefFixtures/missing.json")}" },
                    { "static": true }
                  ]
                }
                """.trimIndent(),
            )
            val config = loadConfig(path)

            config.shouldHavePaths(
                mapOf(
                    "items.0.inlined" to ConfigValue(true),
                    "items.1.static" to ConfigValue(true),
                    "items.2.static" to null, // Actually removed missing.json ref
                ),
            )
        }

        test("rejects a non-file optional ref") {
            val path = writeTestConfig(
                "bad-scheme.json",
                """
                {
                  "metricsDatabase": {
                    "$OPTIONAL_REF": "http://example.com/config.json"
                  }
                }
                """.trimIndent(),
            )

            shouldThrow<IllegalArgumentException> { loadConfig(path) }
        }

        test("resolves root document from optional ref when target exists") {
            val path = writeTestConfig(
                "root-present-ref.json",
                """
                {
                  "$OPTIONAL_REF": "${fileRef("$optionalRefFixtures/ref-target.json")}"
                }
                """.trimIndent(),
            )
            val config = loadConfig(path)

            config.shouldHavePaths(
                mapOf(
                    "host" to ConfigValue("db.example.com"),
                    "port" to ConfigValue(5432L),
                ),
            )
        }

        test("recursively resolves optional refs") {
            val rootPath = "$testConfigDir/root-ref.json"
            writeTestConfig(
                "root-ref.json",
                """
                {
                  "$OPTIONAL_REF": "${fileRef("$testConfigDir/middle-ref.json")}"
                }
                """.trimIndent(),
            )
            writeTestConfig(
                "middle-ref.json",
                """
                {
                  "$OPTIONAL_REF": "${fileRef("$testConfigDir/leaf-ref.json")}"
                }
                """.trimIndent(),
            )
            writeTestConfig(
                "leaf-ref.json",
                """
                {
                  "leaf-value": "resolved"
                }
                """.trimIndent(),
            )
            val config = loadConfig(rootPath)

            config["leaf-value"] shouldBe ConfigValue("resolved")

        }

        test("returns empty config when root optional ref target is missing") {
            val path = writeTestConfig(
                "root-missing-ref.json",
                """
                {
                  "$OPTIONAL_REF": "${fileRef("$optionalRefFixtures/does-not-exist.json")}"
                }
                """.trimIndent(),
            )

            loadConfig(path).shouldBeEmpty()
        }
    }

    context("\$secretRef") {
        test("replaces leaves with the exact secret value") {
            val secret = "quote: \"; backslash: \\; unicode: ☃\ntrailing newline\n"
            val secretPath = writeTestBytes("secret-ref/value", secret.encodeToByteArray())
            val path = writeTestConfig(
                "secret-ref/exact-value.json",
                """
                {
                  "database": {
                    "url": { "$SECRET_REF": "${fileRef(secretPath)}" },
                    "driver": "org.postgresql.Driver"
                  },
                  "items": [
                    { "$SECRET_REF": "${fileRef(secretPath)}" },
                    "unchanged"
                  ]
                }
                """.trimIndent(),
            )

            loadConfig(path).shouldHavePaths(
                mapOf(
                    "database.url" to ConfigValue(secret),
                    "database.driver" to ConfigValue("org.postgresql.Driver"),
                    "items.0" to ConfigValue(secret),
                    "items.1" to ConfigValue("unchanged"),
                ),
            )
        }

        test("fails for unusable secret targets") {
            val directoryPath = "$testConfigDir/secret-ref/directory-target"
            SystemFileSystem.createDirectories(Path(directoryPath))
            val invalidUtf8Path = writeTestBytes(
                "secret-ref/invalid-utf8",
                byteArrayOf(0x73, 0x65, 0x63, 0x72, 0x65, 0x74, 0xc3.toByte(), 0x28),
            )
            val targets = listOf(
                "missing" to "$testConfigDir/secret-ref/does-not-exist",
                "directory" to directoryPath,
                "invalid UTF-8" to invalidUtf8Path,
            )

            targets.forEach { (name, target) ->
                val path = writeTestConfig(
                    "secret-ref/failing-$name.json",
                    """{ "value": { "$SECRET_REF": "${fileRef(target)}" } }""",
                )

                shouldThrow<SecretReferenceException> { loadConfig(path) }
            }
        }

        test("rejects invalid directive objects") {
            val invalidDirectives = listOf(
                "sibling" to """{ "$SECRET_REF": "file:///unused", "other": true }""",
                "non-string" to """{ "$SECRET_REF": 123 }""",
                "scheme" to """{ "$SECRET_REF": "https://example.com/secret" }""",
            )

            invalidDirectives.forEach { (name, directive) ->
                val path = writeTestConfig(
                    "secret-ref/invalid-$name.json",
                    """{ "value": $directive }""",
                )

                shouldThrow<SecretReferenceException> { loadConfig(path) }
            }
        }
    }
})
