/*
 * Copyright 2026 Netflix, Inc.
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

package com.netflix.graphql.dgs.codegen

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

class RecursiveInputDocsTest {
    private fun example(inputs: String): String {
        val schema = "$inputs type Query { search(filter: Filter!): String }"
        val config = CodeGenConfig(schemas = setOf(schema), generateClientApi = true, generateDocs = true)
        val doc = CodeGen(config).generate().docFiles.single()
        return buildString { doc.writeTo(this) }.replace(" ", "")
    }

    @Test
    fun `self references stop without dropping sibling inputs`() {
        val markdown = example("input Filter { term: String, exclude: Filter, children: [Filter!]! }")
        assertThat(markdown).contains("term:", "exclude:null", "children:[]")
    }

    @Test
    fun `sibling fields can reuse the same input type`() {
        val markdown = example("input Filter { left: Child, right: Child } input Child { term: String }")
        assertThat(markdown).containsOnlyOnce("left:").containsOnlyOnce("right:")
        assertThat(markdown.split("term:")).hasSize(3)
    }

    @Test
    fun `mutual recursion stops at a nullable field`() {
        val markdown = example("input Filter { left: Child, right: Child } input Child { owner: Filter! }")
        assertThat(markdown).contains("left:null", "right:null")
    }
}
