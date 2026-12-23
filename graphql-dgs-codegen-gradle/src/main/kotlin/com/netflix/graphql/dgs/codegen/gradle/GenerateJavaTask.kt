/*
 *
 *  Copyright 2020 Netflix, Inc.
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

package com.netflix.graphql.dgs.codegen.gradle

import com.netflix.graphql.dgs.codegen.CodeGen
import com.netflix.graphql.dgs.codegen.CodeGenConfig
import com.netflix.graphql.dgs.codegen.JacksonVersion
import com.netflix.graphql.dgs.codegen.Language
import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.Directory
import org.gradle.api.file.FileCollection
import org.gradle.api.file.RegularFile
import org.gradle.api.model.ObjectFactory
import org.gradle.api.plugins.JavaPlugin
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ProviderFactory
import org.gradle.api.tasks.*
import org.jetbrains.kotlin.gradle.plugin.KotlinPluginWrapper
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.*
import java.util.jar.JarFile
import javax.inject.Inject

@CacheableTask
open class GenerateJavaTask
    @Inject
    constructor(
        private val objectFactory: ObjectFactory,
        private val providerFactory: ProviderFactory,
    ) : DefaultTask() {
        private val generatedSourcesRoot: Property<String> =
            objectFactory
                .property(String::class.java)
                .convention(project.layout.buildDirectory.map { it.asFile.absolutePath })

        @get:Internal
        var generatedSourcesDir: String
            get() = generatedSourcesRoot.get()
            set(value) {
                generatedSourcesRoot.set(value)
            }

        private val sourcesOutputDirectory =
            objectFactory.directoryProperty().convention(
                project.layout.dir(generatedSourcesRoot.map { File(it, "generated/sources/dgs-codegen") }),
            )

        private val examplesOutputDirectory =
            objectFactory.directoryProperty().convention(
                project.layout.dir(generatedSourcesRoot.map { File(it, "generated/sources/dgs-codegen-generated-examples") }),
            )

        @get:OutputDirectory
        val generatedSourcesDirectory: Provider<Directory> = sourcesOutputDirectory

        @get:OutputDirectory
        val generatedExamplesDirectory: Provider<Directory> = examplesOutputDirectory

        @get:Internal
        val generatedDocsDirectory: Provider<Directory> =
            project.layout.dir(generatedSourcesRoot.map { File(it, "generated/docs/dgs-codegen") })

        private val absentDocsDirectory: Provider<Directory> = project.objects.directoryProperty()

        // Declared as an output only while docs are on, so Gradle neither creates the directory nor tracks it otherwise.
        @get:OutputDirectory
        @get:org.gradle.api.tasks.Optional
        protected val trackedGeneratedDocsDirectory: Provider<Directory>
            get() = if (generateDocs) generatedDocsDirectory else absentDocsDirectory

        @get:Internal
        val generatedTypeMappingsDirectory: Provider<Directory> =
            project.layout.buildDirectory.dir("generated/resources/dgs-codegen")

        private val typeMappingsFile = generatedTypeMappingsDirectory.map { it.file("META-INF/dgs.codegen.typemappings") }
        private val absentTypeMappingsFile: Provider<RegularFile> = objectFactory.fileProperty()

        @get:OutputFile
        @get:org.gradle.api.tasks.Optional
        protected val trackedTypeMappingsFile: Provider<RegularFile>
            get() = if (generateTypeMappings) typeMappingsFile else absentTypeMappingsFile

        @get:Internal
        var schemaPaths: MutableList<Any> = mutableListOf("${project.projectDir}/src/main/resources/schema")

        @get:InputFiles
        @get:PathSensitive(PathSensitivity.RELATIVE)
        val schemaFiles: ConfigurableFileCollection =
            objectFactory.fileCollection().from(providerFactory.provider { schemaPaths })

        /**
         * Fingerprints root contents in a path-based heuristic order without their absolute paths.
         * The name-based heuristic avoids filesystem probes while the configuration cache is stored.
         * [schemaRootOrder] corrects this order at execution time for directories with schema-file suffixes.
         * Nested roots are not modeled because their files can interleave and be read more than once.
         */
        @get:Classpath
        val orderedSchemaRoots: ConfigurableFileCollection =
            objectFactory.fileCollection().from(
                providerFactory.provider { schemaFiles.files.sortedBy { if (it.isSchemaFileName()) it.path else it.path + "/" } },
            )

        private fun File.isSchemaFileName(): Boolean = name.endsWith(".graphql") || name.endsWith(".graphqls")

        /**
         * Records the root permutation using actual directory types without putting paths in the cache key.
         * A scalar input is read after producer tasks run, so directory probes do not make the roots' initial absence a configuration cache input.
         */
        @get:Input
        protected val schemaRootOrder: List<Int>
            get() =
                orderedSchemaRoots.files
                    .withIndex()
                    .sortedBy { (_, root) -> if (root.isDirectory) root.path + File.separator else root.path }
                    .map { it.index }

        init {
            outputs.doNotCacheIf("Generated sources contain timestamps") {
                addGeneratedAnnotation &&
                    generatedAnnotationType == "jakarta.annotation.Generated" &&
                    !disableDatesInGeneratedAnnotation
            }
        }

        fun setSchemaPaths(paths: FileCollection) {
            schemaPaths = mutableListOf(paths)
        }

        fun setSchemaPaths(paths: Provider<out Iterable<Any>>) {
            schemaPaths = mutableListOf(paths)
        }

        @Input
        var packageName = "com.netflix.dgs.codegen.generated"

        @Input
        var subPackageNameClient = "client"

        @Input
        var subPackageNameDatafetchers = "datafetchers"

        @Input
        var subPackageNameTypes = "types"

        private val hasKotlinPluginWrapperClass =
            try {
                this.javaClass.classLoader.loadClass("org.jetbrains.kotlin.gradle.plugin.KotlinPluginWrapper")
                true
            } catch (ex: Exception) {
                false
            }

        @Input
        var language = if (hasKotlinPluginWrapperClass && project.plugins.hasPlugin(KotlinPluginWrapper::class.java)) "KOTLIN" else "JAVA"

        @Input
        var typeMapping = mutableMapOf<String, String>()

        @Input
        var generateTypeMappings = false

        /** Replaces the exported mapping set when supplied. Null exports the local typeMapping. */
        @Input
        @org.gradle.api.tasks.Optional
        var exportedTypeMappings: Map<String, String>? = null

        @Input
        var generateBoxedTypes = false

        @Input
        var generateIsGetterForPrimitiveBooleanFields = false

        @Input
        var generateClient = false

        @Input
        var generateClientv2 = false

        @Input
        var generateKotlinNullableClasses = false

        @Input
        var generateKotlinClosureProjections = false

        @Input
        var generateDataTypes = true

        @Input
        var generateInterfaces = false

        @Input
        var generateInterfaceSetters = true

        @Input
        var generateInterfaceMethodsForInterfaceFields = false

        @Input
        var generateDocs = false

        @Input
        var implementSerializable = false

        @Input
        var javaGenerateAllConstructor = true

        @Internal
        var fileWriteParallelism = CodeGenConfig.DEFAULT_FILE_WRITE_PARALLELISM

        @Internal
        fun getOutputDir(): File = generatedSourcesDirectory.get().asFile

        fun setOutputDir(directory: File) {
            sourcesOutputDirectory.set(directory)
        }

        fun setOutputDir(directory: Provider<out Directory>) {
            sourcesOutputDirectory.set(directory)
        }

        @Internal
        fun getExampleOutputDir(): File = generatedExamplesDirectory.get().asFile

        fun setExampleOutputDir(directory: File) {
            examplesOutputDirectory.set(directory)
        }

        fun setExampleOutputDir(directory: Provider<out Directory>) {
            examplesOutputDirectory.set(directory)
        }

        @Input
        var includeQueries = mutableListOf<String>()

        @Input
        var includeMutations = mutableListOf<String>()

        @Input
        var includeSubscriptions = mutableListOf<String>()

        @Input
        var skipEntityQueries = false

        @Input
        var shortProjectionNames = false

        @Input
        var kotlinAllFieldsOptional = false

        @Input
        var snakeCaseConstantNames = false

        @Input
        var addGeneratedAnnotation = true

        @Input
        var disableDatesInGeneratedAnnotation = true

        @Input
        @org.gradle.api.tasks.Optional
        var generatedAnnotationType: String? = null

        @Input
        var addDeprecatedAnnotation = false

        @Input
        var generateCustomAnnotations = false

        @Input
        var generateJSpecifyAnnotations = false

        @Input
        var trackInputFieldSet = false

        @Input
        var includeImports = mutableMapOf<String, String>()

        @Input
        var includeEnumImports = mutableMapOf<String, MutableMap<String, String>>()

        @Input
        var includeClassImports = mutableMapOf<String, MutableMap<String, String>>()

        @Classpath
        val dgsCodegenClasspath: ConfigurableFileCollection =
            objectFactory.fileCollection().from(
                project.configurations.findByName("dgsCodegen"),
            )

        /**
         * `CodeGen` orders dependency jars by absolute path, which `dgsCodegenClasspath` (classpath order, no paths)
         * cannot see. Same reasoning as [orderedSchemaRoots]. Type mapping precedence follows classpath order and is
         * already covered by `dgsCodegenClasspath`.
         */
        @get:Classpath
        val sortedDgsCodegenJars: ConfigurableFileCollection =
            objectFactory.fileCollection().from(providerFactory.provider { dgsCodegenClasspath.files.sorted() })

        /**
         * `CodeGen` reads schema entries in ZIP order, which Gradle's classpath fingerprint ignores.
         * Record that order separately so jars with the same entries in a different order cannot share cached output.
         */
        @get:Input
        val dependencySchemaEntryOrder: List<String>
            get() =
                dgsCodegenClasspath.files.sorted().flatMapIndexed { jarIndex, file ->
                    JarFile(file).use { jar ->
                        jar
                            .entries()
                            .asSequence()
                            .filter { !it.isDirectory && it.name.isDependencySchemaEntryName() }
                            .map { "$jarIndex:${it.name}" }
                            .toList()
                    }
                }

        private fun String.isDependencySchemaEntryName(): Boolean = endsWith(".graphqls") || endsWith(".graphql") || endsWith(".gqls")

        @Input
        val jacksonVersionOverride: ListProperty<String> =
            objectFactory.listProperty(String::class.java).convention(emptyList())

        private val detectedJacksonVersions: Provider<Set<JacksonVersion>> =
            project.configurations
                .named(JavaPlugin.COMPILE_CLASSPATH_CONFIGURATION_NAME)
                .flatMap { it.incoming.resolutionResult.rootComponent }
                .map { JacksonVersionDetector.detect(it) }

        /**
         * Effective Jackson versions for this run. Jackson annotations are only emitted and the
         * override is only resolved when [generateKotlinNullableClasses] is enabled.
         */
        @get:Input
        val effectiveJacksonVersions: Provider<Set<JacksonVersion>> =
            jacksonVersionOverride.flatMap { override ->
                when {
                    !generateKotlinNullableClasses -> providerFactory.provider { emptySet<JacksonVersion>() }
                    override.isNotEmpty() -> providerFactory.provider { JacksonVersionDetector.resolve(override, emptySet()) }
                    else -> detectedJacksonVersions
                }
            }

        @TaskAction
        fun generate() {
            require(fileWriteParallelism > 0) { "fileWriteParallelism must be greater than zero" }

            if (!generateDocs) {
                // Docs from an earlier run with docs on would otherwise linger, untracked by Gradle.
                generatedDocsDirectory.get().asFile.deleteRecursively()
            }

            if (!generateTypeMappings) {
                typeMappingsFile.get().asFile.delete()
            }

            val schemaJarFilesFromDependencies = dgsCodegenClasspath.files.toList()
            val resolvedSchemaFiles =
                schemaFiles.files
                    .sorted()
                    .toSet()
            resolvedSchemaFiles.filter { !it.exists() }.forEach {
                logger.warn("Schema location ${it.absolutePath} does not exist")
            }
            logger.info("Processing schema files:")
            resolvedSchemaFiles.forEach {
                logger.info("Processing $it")
            }

            val config =
                CodeGenConfig(
                    schemas = emptySet(),
                    schemaFiles = resolvedSchemaFiles,
                    schemaJarFilesFromDependencies = schemaJarFilesFromDependencies,
                    outputDir = getOutputDir().toPath(),
                    examplesOutputDir = getExampleOutputDir().toPath(),
                    writeToFiles = true,
                    packageName = packageName,
                    subPackageNameClient = subPackageNameClient,
                    subPackageNameDatafetchers = subPackageNameDatafetchers,
                    subPackageNameTypes = subPackageNameTypes,
                    language = Language.valueOf(language.uppercase(Locale.getDefault())),
                    generateBoxedTypes = generateBoxedTypes,
                    generateIsGetterForPrimitiveBooleanFields = generateIsGetterForPrimitiveBooleanFields,
                    generateClientApi = generateClient || generateClientv2, // Allow setting either for backwards compatibility
                    generateKotlinNullableClasses = generateKotlinNullableClasses,
                    generateKotlinClosureProjections = generateKotlinClosureProjections,
                    generateInterfaces = generateInterfaces,
                    generateInterfaceSetters = generateInterfaceSetters,
                    generateInterfaceMethodsForInterfaceFields = generateInterfaceMethodsForInterfaceFields,
                    generateDocs = generateDocs,
                    generatedDocsFolder = generatedDocsDirectory.get().asFile.toPath(),
                    typeMapping = typeMapping,
                    includeQueries = includeQueries.toSet(),
                    includeMutations = includeMutations.toSet(),
                    includeSubscriptions = includeSubscriptions.toSet(),
                    skipEntityQueries = skipEntityQueries,
                    shortProjectionNames = shortProjectionNames,
                    generateDataTypes = generateDataTypes,
                    kotlinAllFieldsOptional = kotlinAllFieldsOptional,
                    snakeCaseConstantNames = snakeCaseConstantNames,
                    implementSerializable = implementSerializable,
                    addGeneratedAnnotation = addGeneratedAnnotation,
                    disableDatesInGeneratedAnnotation = disableDatesInGeneratedAnnotation,
                    generatedAnnotationType = generatedAnnotationType,
                    addDeprecatedAnnotation = addDeprecatedAnnotation,
                    includeImports = includeImports,
                    includeEnumImports = includeEnumImports,
                    includeClassImports = includeClassImports,
                    generateCustomAnnotations = generateCustomAnnotations,
                    javaGenerateAllConstructor = javaGenerateAllConstructor,
                    trackInputFieldSet = trackInputFieldSet,
                    generateJSpecifyAnnotations = generateJSpecifyAnnotations,
                    jacksonVersions = effectiveJacksonVersions.get(),
                ).apply { fileWriteParallelism = this@GenerateJavaTask.fileWriteParallelism }

            logger.info("Codegen config: {}", config)

            val codegen = CodeGen(config)
            codegen.generate()

            if (generateTypeMappings) {
                writeTypeMappings()
            }
        }

        private fun writeTypeMappings() {
            val properties = Properties().apply { putAll(exportedTypeMappings ?: typeMapping) }
            val serialized = ByteArrayOutputStream().also { properties.store(it, null) }
            // Properties.store escapes keys and values for Properties.load, but adds a timestamp
            // and does not guarantee ordering. Remove the header and sort the property lines.
            val lines =
                serialized
                    .toString(Charsets.ISO_8859_1)
                    .lineSequence()
                    .drop(1)
                    .filter { it.isNotEmpty() }
                    .sorted()
                    .toList()
            val output = typeMappingsFile.get().asFile
            output.parentFile.mkdirs()
            output.writeText(lines.joinToString("\n", postfix = if (lines.isEmpty()) "" else "\n"), Charsets.ISO_8859_1)
        }
    }
