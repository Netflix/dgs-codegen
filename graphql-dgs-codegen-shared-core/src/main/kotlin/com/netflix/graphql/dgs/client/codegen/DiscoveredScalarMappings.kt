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

import graphql.schema.Coercing
import java.util.ServiceLoader

internal class DiscoveredScalarMappings {
    private data class Cache(
        val classLoader: ClassLoader?,
        val mappings: Map<Class<*>, Coercing<*, *>>,
    )

    // Kotlin projections share a default serializer. Do not reuse its mappings across context classloaders.
    @Volatile
    private var cache: Cache? = null

    fun coercingFor(inputClass: Class<*>): Coercing<*, *>? {
        val classLoader = Thread.currentThread().contextClassLoader ?: ScalarMappingProvider::class.java.classLoader
        val mappings = mappingsFor(classLoader)
        mappings[inputClass]?.let { return it }

        val matches = mappings.keys.filter { it.isAssignableFrom(inputClass) }
        if (matches.size <= 1) {
            return matches.firstOrNull()?.let(mappings::getValue)
        }

        val mostSpecific = matches.filter { candidate -> matches.none { it != candidate && candidate.isAssignableFrom(it) } }
        check(mostSpecific.size == 1) {
            "Ambiguous discovered scalar mappings for ${inputClass.name}: ${mostSpecific.map { it.name }.sorted().joinToString()}"
        }
        return mappings.getValue(mostSpecific.single())
    }

    private fun mappingsFor(classLoader: ClassLoader?): Map<Class<*>, Coercing<*, *>> {
        val current = cache
        if (current != null && current.classLoader === classLoader) {
            return current.mappings
        }

        return synchronized(this) {
            val cached = cache
            if (cached != null && cached.classLoader === classLoader) {
                cached.mappings
            } else {
                loadMappings(classLoader).also { cache = Cache(classLoader, it) }
            }
        }
    }

    private fun loadMappings(classLoader: ClassLoader?): Map<Class<*>, Coercing<*, *>> {
        val mappings = mutableMapOf<Class<*>, Coercing<*, *>>()
        val owners = mutableMapOf<Class<*>, String>()
        for (provider in ServiceLoader.load(ScalarMappingProvider::class.java, classLoader)) {
            val providerName = provider.javaClass.name
            // Validate even providers implemented in Java, which can return null or raw map entries.
            val registered: Map<*, *>? = provider.scalarMappings()
            checkNotNull(registered) { "Scalar mapping provider $providerName returned null" }
            for ((type, coercing) in registered) {
                check(type is Class<*> && !type.isPrimitive && coercing is Coercing<*, *>) {
                    "Invalid scalar mapping from $providerName: expected a non-primitive JVM class and a Coercing instance"
                }
                val previous = owners.putIfAbsent(type, providerName)
                check(previous == null) {
                    "Duplicate discovered scalar mapping for ${type.name}: $previous and $providerName"
                }
                mappings[type] = coercing
            }
        }
        return mappings
    }
}
