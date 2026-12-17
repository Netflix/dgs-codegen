/*
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.netflix.graphql.dgs.client.codegen

import com.netflix.graphql.dgs.codegen.GraphQLProjection
import graphql.GraphQLContext
import graphql.language.ObjectValue
import graphql.language.OperationDefinition
import graphql.language.StringValue
import graphql.language.Value
import graphql.schema.Coercing
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.Serializable
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.ServiceConfigurationError
import java.util.UUID
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class DiscoveredScalarMappingsTest {
    @TempDir
    lateinit var tempDir: Path

    private val range = DateRange(LocalDate.of(2020, 1, 1), LocalDate.of(2021, 1, 1))
    private val literal = "01/01/2020-01/01/2021"

    @Test
    fun `discovers Kotlin and Java providers from separate dependency jars`() {
        withProviders(KotlinProvider::class.java.name, JavaScalarMappingProvider::class.java.name) {
            val serializer = InputValueSerializer()
            val uuid = UUID.fromString("c66cbcf2-49c1-4d06-86d4-59ee265b0038")
            assertThat(serializer.serialize(range)).isEqualTo("\"$literal\"")
            assertThat(serializer.serialize(uuid)).isEqualTo("\"$uuid\"")
            assertThat(JavaScalarMappingProvider.serializeQuery(uuid)).contains("id: \"$uuid\"")
            assertThat(serializer.serialize(ZoneId.of("Europe/Amsterdam"))).isEqualTo("\"Europe/Amsterdam\"")
            assertThat(serializer.serialize(listOf(range, uuid))).isEqualTo("[\"$literal\", \"$uuid\"]")
        }
    }

    @Test
    fun `explicit mappings still win even over exact discovered matches`() {
        withProviders(KotlinProvider::class.java.name) {
            val coercer = LiteralCoercing("explicit")
            assertThat(InputValueSerializer(mapOf(DateRange::class.java to coercer)).serialize(range)).isEqualTo("\"explicit\"")
            assertThat(InputValueSerializer(mapOf(Any::class.java to coercer)).serialize(range)).isEqualTo("\"explicit\"")
        }
    }

    @Test
    fun `discovered coercers receive the configured GraphQL context`() {
        withProviders(KotlinProvider::class.java.name) {
            val context = GraphQLContext.getDefault().put("formatter", DateTimeFormatter.ofPattern("yyyy"))
            val serializer = InputValueSerializer(graphQLContext = context)
            assertThat(serializer.serialize(range)).isEqualTo("\"2020-2021\"")
        }
    }

    @Test
    fun `missing providers preserve existing built-in and object serialization`() {
        withProviders {
            val serializer = InputValueSerializer()
            assertThat(serializer.serialize("hello")).isEqualTo("\"hello\"")
            assertThat(serializer.serialize(42)).isEqualTo("42")
            assertThat(serializer.toValue(range)).isInstanceOf(ObjectValue::class.java)
            assertThat(InputValueSerializer(mapOf(DateRange::class.java to DateRangeScalar())).serialize(range)).isEqualTo("\"$literal\"")
        }
    }

    @Test
    fun `rejects duplicate mappings across dependency jars`() {
        withProviders(KotlinProvider::class.java.name, DuplicateProvider::class.java.name) {
            assertThatThrownBy { InputValueSerializer().serialize(range) }
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining(DateRange::class.java.name)
                .hasMessageContaining(KotlinProvider::class.java.name)
                .hasMessageContaining(DuplicateProvider::class.java.name)
        }
    }

    @Test
    fun `rejects invalid mappings returned by a Java provider`() {
        withProviders(JavaScalarMappingProvider.Invalid::class.java.name) {
            assertThatThrownBy { InputValueSerializer().serialize(range) }
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining(JavaScalarMappingProvider.Invalid::class.java.name)
        }
    }

    @Test
    fun `reports malformed provider configuration`() {
        withProviders("example.MissingScalarMappingProvider") {
            assertThatThrownBy { InputValueSerializer().serialize(range) }
                .isInstanceOf(ServiceConfigurationError::class.java)
                .hasMessageContaining("example.MissingScalarMappingProvider")
        }
    }

    @Test
    fun `prefers more specific registrations independent of map order`() {
        withProviders(SpecificityProvider::class.java.name) {
            val serializer = InputValueSerializer()
            assertThat(serializer.serialize(ChildValue())).isEqualTo("\"child\"")
            assertThat(serializer.serialize(LeafValue())).isEqualTo("\"child\"")
        }
    }

    @Test
    fun `reports ambiguous assignable mappings rather than depending on classpath order`() {
        withProviders(AmbiguousProvider::class.java.name) {
            assertThatThrownBy { InputValueSerializer().serialize("hello") }
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("Ambiguous discovered scalar mappings")
                .hasMessageContaining(Serializable::class.java.name)
                .hasMessageContaining(CharSequence::class.java.name)
        }
    }

    @Test
    fun `generated query requests use discovered scalars without explicit options`() {
        withProviders(KotlinProvider::class.java.name) {
            val query =
                object : GraphQLQuery() {
                    override fun getOperationName(): String = "test"
                }.apply { input["range"] = range }
            assertThat(GraphQLQueryRequest(query).serialize()).contains("range: \"$literal\"")
        }
    }

    @Test
    fun `nullable request serialization retains null properties and discovered scalars`() {
        withProviders(KotlinProvider::class.java.name) {
            data class Filter(
                val range: DateRange,
                val optional: String? = null,
            )

            val query =
                object : GraphQLQuery() {
                    override fun getOperationName(): String = "test"
                }.apply { input["filter"] = Filter(range) }
            val options = GraphQLQueryRequest.GraphQLQueryRequestOptions().apply { allowNullablePropertyInputValues = true }
            assertThat(GraphQLQueryRequest(query, options = options).serialize()).contains("range : \"$literal\"", "optional : null")
        }
    }

    @Test
    fun `default Kotlin projections discover providers without leaking them across classloaders`() {
        withProviders(KotlinProvider::class.java.name) {
            val query = GraphQLProjection.asQuery(OperationDefinition.Operation.QUERY, RangeProjection()) { filter(range) }
            assertThat(query).contains("range: \"$literal\"")
        }
        withProviders {
            assertThat(GraphQLProjection.defaultInputValueSerializer.toValue(range)).isInstanceOf(ObjectValue::class.java)
        }
    }

    private fun withProviders(
        vararg providerNames: String,
        block: () -> Unit,
    ) {
        val jars =
            providerNames.map { providerName ->
                val path = Files.createTempFile(tempDir, "provider-", ".jar")
                JarOutputStream(Files.newOutputStream(path)).use { jar ->
                    jar.putNextEntry(JarEntry("META-INF/services/${ScalarMappingProvider::class.java.name}"))
                    jar.write("$providerName\n".toByteArray(Charsets.UTF_8))
                    jar.closeEntry()
                }
                path.toUri().toURL()
            }
        val thread = Thread.currentThread()
        val previous = thread.contextClassLoader
        URLClassLoader(jars.toTypedArray(), javaClass.classLoader).use { loader ->
            thread.contextClassLoader = loader
            try {
                block()
            } finally {
                thread.contextClassLoader = previous
            }
        }
    }

    class KotlinProvider : ScalarMappingProvider {
        override fun scalarMappings(): Map<Class<*>, Coercing<*, *>> =
            mapOf(DateRange::class.java to DateRangeScalar(), ZoneId::class.java to ZoneIdScalar())
    }

    class DuplicateProvider : ScalarMappingProvider {
        override fun scalarMappings(): Map<Class<*>, Coercing<*, *>> = mapOf(DateRange::class.java to DateRangeScalar())
    }

    class SpecificityProvider : ScalarMappingProvider {
        override fun scalarMappings(): Map<Class<*>, Coercing<*, *>> =
            mapOf(ParentValue::class.java to LiteralCoercing("parent"), ChildValue::class.java to LiteralCoercing("child"))
    }

    class AmbiguousProvider : ScalarMappingProvider {
        override fun scalarMappings(): Map<Class<*>, Coercing<*, *>> =
            mapOf(Serializable::class.java to LiteralCoercing("serializable"), CharSequence::class.java to LiteralCoercing("sequence"))
    }

    private open class ParentValue

    private open class ChildValue : ParentValue()

    private class LeafValue : ChildValue()

    private class RangeProjection : GraphQLProjection(defaultFields = emptySet()) {
        fun filter(range: DateRange): RangeProjection = apply { field("test", "range" to range) }
    }

    private class LiteralCoercing(
        private val literal: String,
    ) : Coercing<Any, String> {
        override fun valueToLiteral(
            input: Any,
            graphQLContext: GraphQLContext,
            locale: Locale,
        ): Value<*> = StringValue.of(literal)
    }
}
