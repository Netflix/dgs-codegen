/*
 *
 *  Copyright 2026 Netflix, Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 */
package com.netflix.graphql.dgs

import org.assertj.core.api.Assertions.assertThat
import org.gradle.testkit.runner.GradleRunner
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/** The default `language` must follow the Kotlin JVM plugin however and whenever it is applied. */
class CodegenGradlePluginKotlinDefaultLanguageTest {
    @TempDir
    lateinit var tempDir: File

    private val kotlinVersion = "2.3.21"

    @Test
    fun kotlinAppliedAfterTaskIsRealized() {
        write(
            "build.gradle",
            """
            plugins {
                id 'com.netflix.dgs.codegen'
                id 'org.jetbrains.kotlin.jvm' version '$kotlinVersion' apply false
            }
            $CODEGEN_CONFIG
            tasks.named('generateJava').get()
            apply plugin: 'org.jetbrains.kotlin.jvm'
            """,
        )

        generate(":generateJava")

        assertGenerated("build/generated", "Item.kt")
    }

    @Test
    fun kotlinVersionDeclaredInSubprojectOnly() {
        write("settings.gradle", "rootProject.name = 'root'\ninclude 'sub'")
        write(
            "build.gradle",
            """
            plugins {
                id 'com.netflix.dgs.codegen' apply false
            }
            """,
        )
        // kotlin is resolved from the plugin portal, codegen from the TestKit plugin classpath
        write(
            "sub/build.gradle",
            """
            plugins {
                id 'org.jetbrains.kotlin.jvm' version '$kotlinVersion'
                id 'com.netflix.dgs.codegen'
            }
            $CODEGEN_CONFIG
            """,
        )
        write("sub/src/main/resources/schema/schema.graphqls", SCHEMA)

        generate(":sub:generateJava")

        assertGenerated("sub/build/generated", "Item.kt")
    }

    @Test
    fun explicitLanguageWinsOverKotlinPlugin() {
        write(
            "build.gradle",
            """
            plugins {
                id 'com.netflix.dgs.codegen'
                id 'org.jetbrains.kotlin.jvm' version '$kotlinVersion'
            }
            $CODEGEN_CONFIG
            generateJava.language = 'JAVA'
            """,
        )

        generate(":generateJava")

        assertGenerated("build/generated", "Item.java")
    }

    private fun write(
        path: String,
        content: String,
    ) = File(tempDir, path).apply { parentFile.mkdirs() }.writeText(content.trimIndent())

    private fun generate(task: String) {
        if (!File(tempDir, "settings.gradle").exists()) write("settings.gradle", "rootProject.name = 'root'")
        if (!File(tempDir, "src/main/resources/schema/schema.graphqls").exists() && !File(tempDir, "sub").exists()) {
            write("src/main/resources/schema/schema.graphqls", SCHEMA)
        }
        GradleRunner
            .create()
            .withTestKitDir(File("build/tmp/test-kit", tempDir.name).absoluteFile)
            .withProjectDir(tempDir)
            .withPluginClasspath()
            .withArguments("--stacktrace", task)
            .build()
    }

    private fun assertGenerated(
        dir: String,
        fileName: String,
    ) = assertThat(
        File(tempDir, dir)
            .walkTopDown()
            .filter { it.name.startsWith("Item.") }
            .map { it.name }
            .toList(),
    ).containsExactly(fileName)

    companion object {
        const val SCHEMA = "type Query { item: Item } type Item { id: ID }"
        const val CODEGEN_CONFIG = """
            configurations { CodeGenConfiguration.exclude group: "com.netflix.graphql.dgs.codegen", module: "graphql-dgs-codegen-core" }
            generateJava { packageName = 'com.example' }
            codegen.clientCoreConventionsEnabled = false
        """
    }
}
