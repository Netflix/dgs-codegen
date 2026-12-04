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

package com.netflix.graphql.dgs.codegen

import com.netflix.graphql.dgs.codegen.generators.java.disableJsonTypeInfoAnnotation
import com.palantir.javapoet.AnnotationSpec
import com.palantir.javapoet.ClassName
import com.palantir.javapoet.CodeBlock
import com.palantir.javapoet.JavaFile
import com.palantir.javapoet.MethodSpec
import com.palantir.javapoet.ParameterizedTypeName
import com.palantir.javapoet.TypeName
import com.palantir.javapoet.TypeSpec
import com.palantir.javapoet.WildcardTypeName
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Assertions
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.Arguments.arguments
import org.junit.jupiter.params.provider.ArgumentsProvider
import org.junit.jupiter.params.provider.ArgumentsSource
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.File
import java.io.FilterReader
import java.io.Reader
import java.io.Serializable
import java.nio.file.Files
import java.nio.file.Paths
import java.util.jar.JarFile
import java.util.jar.JarOutputStream
import java.util.stream.Stream
import java.util.zip.ZipEntry

class CodeGenTest {
    @Test
    fun `Successful schema parsing opens and closes each schema file once`() {
        val schemaFile = Files.createTempFile("codegen-schema", ".graphqls").toFile()
        schemaFile.writeText("type Query { greeting: String }")
        val readerTracker = ReaderTracker()

        CodeGen
            .withSchemaSources(
                CodeGenConfig(schemaFiles = setOf(schemaFile), packageName = BASE_PACKAGE_NAME),
                readerTracker::open,
                ::JarFile,
            ).generate()

        assertThat(readerTracker.opened).isEqualTo(1)
        assertThat(readerTracker.closed).isEqualTo(1)
    }

    @Test
    fun `Failed schema parsing reopens files for diagnostics and closes both readers`() {
        val schemaFile = Files.createTempFile("invalid-codegen-schema", ".graphqls").toFile()
        schemaFile.writeText("type Query { greeting: String")
        val readerTracker = ReaderTracker()

        assertThatThrownBy {
            CodeGen.withSchemaSources(
                CodeGenConfig(schemaFiles = setOf(schemaFile), packageName = BASE_PACKAGE_NAME),
                readerTracker::open,
                ::JarFile,
            )
        }.isInstanceOf(CodeGenSchemaParsingException::class.java)
            .hasMessageContaining("Full Schema:", "type Query { greeting: String")

        assertThat(readerTracker.opened).isEqualTo(2)
        assertThat(readerTracker.closed).isEqualTo(2)
    }

    @Test
    fun `Dependency jar schema is included in diagnostics and the jar is closed`() {
        val schema = "type Query { greeting: String"
        val schemaJar = createSchemaJar(schema)
        var jarCloses = 0

        assertThatThrownBy {
            CodeGen.withSchemaSources(
                CodeGenConfig(schemaJarFilesFromDependencies = listOf(schemaJar), packageName = BASE_PACKAGE_NAME),
                File::reader,
                { file -> TrackingJarFile(file) { jarCloses++ } },
            )
        }.isInstanceOf(CodeGenSchemaParsingException::class.java)
            .hasMessageContaining("Full Schema:", schema)

        assertThat(jarCloses).isEqualTo(1)
    }

    @Test
    fun `Dependency schemas and type mappings are loaded in one closed jar pass`() {
        val schemaJar =
            createSchemaJar(
                """
                scalar BigDecimal
                type Person { value: BigDecimal }
                """.trimIndent(),
                "BigDecimal=java.math.BigDecimal",
            )
        var jarCloses = 0

        val result =
            CodeGen
                .withSchemaSources(
                    CodeGenConfig(schemaJarFilesFromDependencies = listOf(schemaJar), packageName = BASE_PACKAGE_NAME),
                    File::reader,
                    { file -> TrackingJarFile(file) { jarCloses++ } },
                ).generate()

        assertThat(jarCloses).isEqualTo(1)
        val generatedType = result.javaDataTypes.single()
        val generatedField = generatedType.typeSpec().fieldSpecs().single()
        assertThat(generatedField.type().toString()).isEqualTo("java.math.BigDecimal")
    }

    @Test
    fun `When the schema fails to parse, is able to print the error message along with the schema`() {
        val schema =
            """
            type Query {
                people: [Person]
            }
            type Person {
                firstname: String
                lastname: String
            }
            type Mutation {
            """.trimIndent()

        assertThatThrownBy {
            CodeGen(CodeGenConfig(schemas = setOf(schema), packageName = BASE_PACKAGE_NAME)).generate()
        }.isInstanceOf(CodeGenSchemaParsingException::class.java)
            .hasMessageContainingAll(
                "Unable to parse the schema...",
                "Invalid syntax with offending token '<EOF>' at line 8 column 16",
                """
                |Schema Section:
                |>>>
                |    firstname: String
                |    lastname: String
                |}
                |type Mutation {
                |
                """.trimMargin(),
                """Full Schema:
                |type Query {
                |    people: [Person]
                |}
                |type Person {
                |    firstname: String
                |    lastname: String
                |}
                |type Mutation {
                """.trimMargin(),
            )
    }

    @Test
    fun `When the schema is empty, there is no parsing error`() {
        assertDoesNotThrow {
            CodeGen(CodeGenConfig(schemas = setOf(""), packageName = BASE_PACKAGE_NAME)).generate()
        }
    }

    @Test
    fun `When the schema contains just whitespace, there is no parsing error`() {
        assertDoesNotThrow {
            CodeGen(CodeGenConfig(schemas = setOf("     "), packageName = BASE_PACKAGE_NAME)).generate()
        }
    }

    @Test
    fun `When the schema is just an opening bracket, a parsing error is thrown`() {
        assertThatThrownBy {
            CodeGen(CodeGenConfig(schemas = setOf("{"), packageName = BASE_PACKAGE_NAME)).generate()
        }.isInstanceOf(CodeGenSchemaParsingException::class.java)
    }

    @Test
    fun generateDataClassWithStringProperties() {
        val schema =
            """
            type Query {
                people: [Person]
            }
            
            type Person {
                firstname: String
                lastname: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes.size).isEqualTo(1)
        val typeSpec = dataTypes[0].typeSpec()
        assertThat(typeSpec.name()).isEqualTo("Person")
        assertThat(dataTypes[0].packageName()).isEqualTo(TYPES_PACKAGE_NAME)

        assertThat(typeSpec.fieldSpecs().size).isEqualTo(2)
        assertThat(typeSpec.fieldSpecs()).extracting("name").contains("firstname", "lastname")
        assertThat(typeSpec.methodSpecs()).flatExtracting("parameters").extracting("name").contains("firstname", "lastname")
        dataTypes[0].writeTo(System.out)
        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateDataClassWithNullablePrimitive() {
        val schema =
            """
            type MyType {
                count: Int
                truth: Boolean
                floaty: Float
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val typeSpec = dataTypes[0].typeSpec()
        assertThat(typeSpec.fieldSpecs()[0].type().toString()).isEqualTo("java.lang.Integer")
        assertThat(typeSpec.fieldSpecs()[1].type().toString()).isEqualTo("java.lang.Boolean")
        assertThat(typeSpec.fieldSpecs()[2].type().toString()).isEqualTo("java.lang.Double")
    }

    @Test
    fun generateDataClassWithNonNullablePrimitive() {
        val schema =
            """
            type MyType {
                count: Int!
                truth: Boolean!
                floaty: Float!
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val typeSpec = dataTypes[0].typeSpec()
        assertThat(typeSpec.fieldSpecs()[0].type().toString()).isEqualTo("int")
        assertThat(typeSpec.fieldSpecs()[1].type().toString()).isEqualTo("boolean")
        assertThat(typeSpec.fieldSpecs()[2].type().toString()).isEqualTo("double")
    }

    @Test
    fun generateDataClassWithBooleanPrimitiveCreatesIsGetter() {
        val schema =
            """
            type MyType {
                truth: Boolean!
                boxedTruth: Boolean
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateIsGetterForPrimitiveBooleanFields = true,
                ),
            ).generate()
        val typeSpec = dataTypes[0].typeSpec()
        assertThat(typeSpec.fieldSpecs()[0].type().toString()).isEqualTo("boolean")
        assertThat(typeSpec.methodSpecs()[0].returnType().toString()).isEqualTo("boolean")
        assertThat(typeSpec.methodSpecs()[0].name().toString()).isEqualTo("isTruth")
        assertThat(typeSpec.methodSpecs()[1].name().toString()).isEqualTo("setTruth")

        assertThat(typeSpec.fieldSpecs()[1].type().toString()).isEqualTo("java.lang.Boolean")
        assertThat(typeSpec.methodSpecs()[2].returnType().toString()).isEqualTo("java.lang.Boolean")
        assertThat(typeSpec.methodSpecs()[2].name().toString()).isEqualTo("getBoxedTruth")
        assertThat(typeSpec.methodSpecs()[3].name().toString()).isEqualTo("setBoxedTruth")
    }

    @Test
    fun generateBoxedDataClassWithNonNullablePrimitive() {
        val schema =
            """
            type MyType {
                count: Int!
                truth: Boolean!
                floaty: Float!
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(schemas = setOf(schema), packageName = BASE_PACKAGE_NAME, generateBoxedTypes = true),
            ).generate()
        val typeSpec = dataTypes[0].typeSpec()
        assertThat(typeSpec.fieldSpecs()[0].type().toString()).isEqualTo("java.lang.Integer")
        assertThat(typeSpec.fieldSpecs()[1].type().toString()).isEqualTo("java.lang.Boolean")
        assertThat(typeSpec.fieldSpecs()[2].type().toString()).isEqualTo("java.lang.Double")
    }

    @Test
    fun generateDataClassWithNonNullablePrimitiveInList() {
        val schema =
            """
            type MyType {
                count: [Int!]
                truth: [Boolean!]
                floaty: [Float!]
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val typeSpec = dataTypes[0].typeSpec()
        assertThat(typeSpec.fieldSpecs()[0].type().toString()).isEqualTo("java.util.List<java.lang.Integer>")
        assertThat(typeSpec.fieldSpecs()[1].type().toString()).isEqualTo("java.util.List<java.lang.Boolean>")
        assertThat(typeSpec.fieldSpecs()[2].type().toString()).isEqualTo("java.util.List<java.lang.Double>")
    }

    @Test
    fun `When generateJSpecifyAnnotations is enabled, primitive types should be annotated in fields, constructors, getters and setters`() {
        val schema =
            """
            type MyType {
                count: Int
                truth: Boolean!
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateBoxedTypes = true,
                    generateJSpecifyAnnotations = true,
                ),
            ).generate()

        val typeSpec = dataTypes[0].typeSpec()
        // With @NullMarked, the class is annotated and non-null is the default
        assertThat(typeSpec.annotations()).matches(hasJspecifyNullMarkedAnnotation())

        // Fields: nullable ones have @Nullable, non-null ones have no annotation (default non-null)
        assertThat(typeSpec.fieldSpecs()[0].annotations()).matches(hasJspecifyNullableAnnotation())
        assertThat(typeSpec.fieldSpecs()[1].annotations()).isEmpty() // non-null by default with @NullMarked

        val allArgsConstructor =
            typeSpec.methodSpecs().find { it.isConstructor && it.parameters().isNotEmpty() }
                ?: Assertions.fail("Unable to find all args constructor")
        assertThat(allArgsConstructor.parameters()[0].annotations()).matches(hasJspecifyNullableAnnotation())
        assertThat(allArgsConstructor.parameters()[1].annotations()).isEmpty() // non-null by default with @NullMarked

        val methodSpecs = typeSpec.methodSpecs().associateBy { it.name() }
        assertThat(methodSpecs["getCount"]!!.annotations()).matches(hasJspecifyNullableAnnotation())
        assertThat(methodSpecs["getTruth"]!!.annotations()).isEmpty() // non-null by default with @NullMarked

        assertThat(methodSpecs["setCount"]!!.parameters()[0].annotations()).matches(hasJspecifyNullableAnnotation())
        assertThat(methodSpecs["setTruth"]!!.parameters()[0].annotations()).isEmpty() // non-null by default with @NullMarked
    }

    @Test
    fun `When generateJSpecifyAnnotations is enabled, list types should be annotated in fields, constructors, getters and setters`() {
        val schema =
            """
            type MyType {
                count: [Int]
                truth: [Boolean!]
                floaty: [Float!]!
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateJSpecifyAnnotations = true,
                ),
            ).generate()

        val typeSpec = dataTypes[0].typeSpec()
        // With @NullMarked, the class is annotated
        assertThat(typeSpec.annotations()).matches(hasJspecifyNullMarkedAnnotation())

        val countField = typeSpec.fieldSpecs()[0]
        assertThat(countField.annotations()).matches(hasJspecifyNullableAnnotation())
        assertThat(countField.type()).matches(jspecifyAnnotatedListField("Integer", true))

        val truthField = typeSpec.fieldSpecs()[1]
        assertThat(truthField.annotations()).matches(hasJspecifyNullableAnnotation())
        assertThat(truthField.type()).matches(jspecifyAnnotatedListField("Boolean", false))

        val floatyField = typeSpec.fieldSpecs()[2]
        assertThat(floatyField.annotations()).isEmpty() // non-null by default with @NullMarked
        assertThat(floatyField.type()).matches(jspecifyAnnotatedListField("Double", false))

        val allArgsConstructor =
            typeSpec.methodSpecs().find { it.isConstructor && it.parameters().isNotEmpty() }
                ?: Assertions.fail("Unable to find all args constructor")
        val countConstructorParameter = allArgsConstructor.parameters()[0]
        assertThat(countConstructorParameter.annotations()).matches(hasJspecifyNullableAnnotation())
        assertThat(countConstructorParameter.type()).matches(jspecifyAnnotatedListField("Integer", true))

        val truthConstructorParameter = allArgsConstructor.parameters()[1]
        assertThat(truthConstructorParameter.annotations()).matches(hasJspecifyNullableAnnotation())
        assertThat(truthConstructorParameter.type()).matches(jspecifyAnnotatedListField("Boolean", false))

        val floatyConstructorParameter = allArgsConstructor.parameters()[2]
        assertThat(floatyConstructorParameter.annotations()).isEmpty() // non-null by default with @NullMarked
        assertThat(floatyConstructorParameter.type()).matches(jspecifyAnnotatedListField("Double", false))

        val methodSpecs = typeSpec.methodSpecs().associateBy { it.name() }
        val getCountMethod = methodSpecs["getCount"]!!
        assertThat(getCountMethod.annotations()).matches(hasJspecifyNullableAnnotation())
        assertThat(getCountMethod.returnType()).matches(jspecifyAnnotatedListField("Integer", true))

        val getTruthMethod = methodSpecs["getTruth"]!!
        assertThat(getTruthMethod.annotations()).matches(hasJspecifyNullableAnnotation())
        assertThat(getTruthMethod.returnType()).matches(jspecifyAnnotatedListField("Boolean", false))

        val getFloatyMethod = methodSpecs["getFloaty"]!!
        assertThat(getFloatyMethod.annotations()).isEmpty() // non-null by default with @NullMarked
        assertThat(getFloatyMethod.returnType()).matches(jspecifyAnnotatedListField("Double", false))

        val setCountParameter = methodSpecs["setCount"]!!.parameters()[0]
        assertThat(setCountParameter.annotations()).matches(hasJspecifyNullableAnnotation())
        assertThat(setCountParameter.type()).matches(jspecifyAnnotatedListField("Integer", true))

        val setTruthParameter = methodSpecs["setTruth"]!!.parameters()[0]
        assertThat(setTruthParameter.annotations()).matches(hasJspecifyNullableAnnotation())
        assertThat(setTruthParameter.type()).matches(jspecifyAnnotatedListField("Boolean", false))

        val setFloatyParameter = methodSpecs["setFloaty"]!!.parameters()[0]
        assertThat(setFloatyParameter.annotations()).isEmpty() // non-null by default with @NullMarked
        assertThat(setFloatyParameter.type()).matches(jspecifyAnnotatedListField("Double", false))
    }

    @Test
    fun `When generateJSpecifyAnnotations is enabled with generateInterfaces, interfaces should have proper annotations`() {
        val schema =
            """
            type Query {
                search: [Result]
            }

            interface Result {
                id: ID!
                name: String
                score: Int
            }

            type Movie implements Result {
                id: ID!
                name: String
                score: Int
                director: String!
                rating: Float
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateInterfaces = true,
                    generateJSpecifyAnnotations = true,
                ),
            ).generate()

        // Verify the GraphQL interface (Result) has @NullMarked
        val resultInterface =
            codeGenResult.javaInterfaces.find { it.typeSpec().name() == "Result" }
                ?: Assertions.fail("Unable to find Result interface")
        val resultInterfaceSpec = resultInterface.typeSpec()

        // GraphQL interface should have @NullMarked
        assertThat(resultInterfaceSpec.annotations()).matches(hasJspecifyNullMarkedAnnotation())

        // Methods should have @Nullable only for nullable returns (non-null is default with @NullMarked)
        val resultInterfaceMethodSpecs = resultInterfaceSpec.methodSpecs().associateBy { it.name() }
        assertThat(resultInterfaceMethodSpecs["getId"]!!.annotations()).isEmpty() // non-null by default
        assertThat(resultInterfaceMethodSpecs["getName"]!!.annotations()).matches(hasJspecifyNullableAnnotation())
        assertThat(resultInterfaceMethodSpecs["getScore"]!!.annotations()).matches(hasJspecifyNullableAnnotation())

        // Verify the concrete type interface (IMovie) has @NullMarked
        val movieInterface =
            codeGenResult.javaInterfaces.find { it.typeSpec().name() == "IMovie" }
                ?: Assertions.fail("Unable to find IMovie interface")
        val movieInterfaceSpec = movieInterface.typeSpec()

        // Concrete type interface should have @NullMarked
        assertThat(movieInterfaceSpec.annotations()).matches(hasJspecifyNullMarkedAnnotation())

        // IMovie should only have methods for fields not inherited from Result
        val movieInterfaceMethodSpecs = movieInterfaceSpec.methodSpecs().associateBy { it.name() }
        assertThat(movieInterfaceMethodSpecs["getDirector"]!!.annotations()).isEmpty() // non-null by default
        assertThat(movieInterfaceMethodSpecs["getRating"]!!.annotations()).matches(hasJspecifyNullableAnnotation())

        // Verify the implementing type also has @NullMarked
        val movieType =
            codeGenResult.javaDataTypes.find { it.typeSpec().name() == "Movie" }
                ?: Assertions.fail("Unable to find Movie data type")
        assertThat(movieType.typeSpec().annotations()).matches(hasJspecifyNullMarkedAnnotation())

        assertCompilesJava(codeGenResult)
    }

    private fun hasJspecifyNullMarkedAnnotation(): (List<AnnotationSpec>) -> Boolean = hasJspecifyAnnotation("NullMarked")

    private fun hasJspecifyNullableAnnotation(): (List<AnnotationSpec>) -> Boolean = hasJspecifyAnnotation("Nullable")

    private fun hasJspecifyAnnotation(annotation: String): (List<AnnotationSpec>) -> Boolean =
        { annotations ->
            annotations.map { it.toString() }.contains("@org.jspecify.annotations.$annotation")
        }

    private fun jspecifyAnnotatedListField(
        boxedType: String,
        nullable: Boolean,
    ): (TypeName) -> Boolean =
        { typeName ->
            if (nullable) {
                // Nullable elements have @Nullable annotation
                typeName.toString() == "java.util.List<java.lang. @org.jspecify.annotations.Nullable $boxedType>"
            } else {
                // With @NullMarked, non-null elements don't need annotation (default is non-null)
                typeName.toString() == "java.util.List<java.lang.$boxedType>"
            }
        }

    @Test
    fun generateDataClassWithoutAllConstructor() {
        val schema =
            """
            type Person {
                name: String!
                age: Int!
            }
            """.trimIndent()

        val codeGenConfig =
            CodeGenConfig(
                schemas = setOf(schema),
                packageName = "com.example",
                javaGenerateAllConstructor = false,
            )

        val codeGenResult = CodeGen(codeGenConfig).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes).hasSize(1)
        val personType = dataTypes[0].typeSpec()
        assertThat(personType.name()).isEqualTo("Person")

        // Verify that there is no constructor with all fields
        val constructors = personType.methodSpecs().filter { it.isConstructor }
        assertThat(constructors).hasSize(1)
        assertThat(constructors[0].parameters()).isEmpty()

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateDataClassWithToString() {
        val schema =
            """
            type Query {
                people: [Person]
            }
            
            type Person {
                firstname: String
                lastname: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes.size).isEqualTo(1)
        assertThat(dataTypes[0].typeSpec().name()).isEqualTo("Person")
        val toString = assertThat(dataTypes[0].typeSpec().methodSpecs()).filteredOn("name", "toString")
        toString.extracting("code").allMatch { "return \"Person{" in it.toString() }

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateDataClassWithEquals() {
        val schema =
            """
            type Query {
                people: [Person]
            }
            
            type Person {
                firstname: String
                lastname: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes.size).isEqualTo(1)
        assertThat(dataTypes[0].typeSpec().name()).isEqualTo("Person")
        assertThat(dataTypes[0].typeSpec().methodSpecs()).extracting("name").contains("equals")

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateDataClassWithNoFields() {
        val schema =
            """
            type Query {
                me: Person
            }
            
            type Person {
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes.size).isEqualTo(1)
        assertThat(dataTypes[0].typeSpec().name()).isEqualTo("Person")

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateDataClassWithBuilder() {
        val schema =
            """
            type Query {
                people: [Person]
            }
            
            type Person {
                firstname: String
                lastname: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes.size).isEqualTo(1)
        assertThat(dataTypes[0].typeSpec().name()).isEqualTo("Person")
        assertThat(dataTypes[0].typeSpec().methodSpecs()).extracting("name").contains("newBuilder")
        val builderType = dataTypes[0].typeSpec().typeSpecs()[0]
        assertThat(builderType.name()).isEqualTo("Builder")
        assertThat(builderType.methodSpecs()).extracting("name").contains("firstname", "lastname", "build")
        assertThat(builderType.methodSpecs()).filteredOn("name", "firstname").extracting("returnType.simpleName").contains("Builder")
        assertThat(builderType.methodSpecs()).filteredOn("name", "build").extracting("returnType.simpleName").contains("Person")
        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateDataClassWithHashcode() {
        val schema =
            """
            type Query {
                people: [Person]
            }
            
            type Person {
                firstname: String
                lastname: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes.size).isEqualTo(1)
        assertThat(dataTypes[0].typeSpec().name()).isEqualTo("Person")
        assertThat(dataTypes[0].typeSpec().methodSpecs()).extracting("name").contains("hashCode")

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateDataClassWithCustomPackagename() {
        val schema =
            """
            type Query {
                people: [Person]
            }
            
            type Person {
                firstname: String
                lastname: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = "com.mypackage",
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes.size).isEqualTo(1)
        assertThat(dataTypes[0].typeSpec().name()).isEqualTo("Person")
        assertThat(dataTypes[0].packageName()).isEqualTo("com.mypackage.types")

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateDataClassWithListProperties() {
        val schema =
            """
            type Query {
                people: [Person]
            }
            
            type Person {
                name: String
                email: [String]
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes.size).isEqualTo(1)
        assertThat(dataTypes[0].typeSpec().name()).isEqualTo("Person")
        assertThat(dataTypes[0].typeSpec().fieldSpecs().size).isEqualTo(2)
        assertThat(dataTypes[0].typeSpec().fieldSpecs()).extracting("name").contains("name", "email")
        val type = assertThat(dataTypes[0].typeSpec().fieldSpecs()).filteredOn("name", "email").extracting("type")
        type.extracting("rawType.canonicalName").contains("java.util.List")
        type.flatExtracting("typeArguments").extracting("canonicalName").contains("java.lang.String")

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateDataClassWithNonNullableProperties() {
        val schema =
            """
            type Query {
                people: [Person!]
            }
            
            type Person {
                name: String!
                email: [String!]!
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes.size).isEqualTo(1)
        assertThat(dataTypes[0].typeSpec().name()).isEqualTo("Person")
        assertThat(dataTypes[0].typeSpec().fieldSpecs().size).isEqualTo(2)
        assertThat(dataTypes[0].typeSpec().fieldSpecs()).extracting("name").contains("name", "email")
        val type = assertThat(dataTypes[0].typeSpec().fieldSpecs()).filteredOn("name", "email").extracting("type")
        type.extracting("rawType.canonicalName").contains("java.util.List")
        type.flatExtracting("typeArguments").extracting("canonicalName").contains("java.lang.String")

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateInterfaceClassWithNonNullableFields() {
        val schema =
            """
            type Query {
                people: [Person]
            }
            
            interface Person {
                firstname: String!
                lastname: String
            }
            
            type Employee implements Person {
                firstname: String!
                lastname: String
                company: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes, interfaces) = codeGenResult

        assertThat(dataTypes.size).isEqualTo(1)
        val employee = dataTypes.single().typeSpec()
        // Check data class
        assertThat(employee.name()).isEqualTo("Employee")
        assertThat(employee.fieldSpecs().size).isEqualTo(3)
        assertThat(employee.fieldSpecs()).extracting("name").contains("firstname", "lastname", "company")

        val annotations = employee.annotations()
        assertThat(annotations).contains(disableJsonTypeInfoAnnotation())

        val person = interfaces.find { it.typeSpec().name() == "Person" }
        assertThat(person.toString()).isEqualTo(
            """
               |package com.netflix.graphql.dgs.codegen.tests.generated.types;
               |
               |import com.fasterxml.jackson.annotation.JsonSubTypes;
               |import com.fasterxml.jackson.annotation.JsonTypeInfo;
               |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
               |import java.lang.String;
               |
               |@Generated
               |@JsonTypeInfo(
               |    use = JsonTypeInfo.Id.NAME,
               |    include = JsonTypeInfo.As.PROPERTY,
               |    property = "__typename"
               |)
               |@JsonSubTypes(@JsonSubTypes.Type(value = Employee.class, name = "Employee"))
               |public interface Person {
               |  String getFirstname();
               |
               |  void setFirstname(String firstname);
               |
               |  String getLastname();
               |
               |  void setLastname(String lastname);
               |}
               |
            """.trimMargin(),
        )

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateInterfaceClassWithBooleanPrimitiveCreatesIsGetter() {
        val schema =
            """
            type Query {
                featureToggles: [FeatureToggle]
            }
            
            interface FeatureToggle {
                enabled: Boolean!
                boxedEnabled: Boolean
            }
            
            type AdminFeatureToggle implements FeatureToggle {
                enabled: Boolean!
                boxedEnabled: Boolean
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateIsGetterForPrimitiveBooleanFields = true,
                ),
            ).generate()
        val (dataTypes, interfaces) = codeGenResult

        assertThat(dataTypes.size).isEqualTo(1)
        val employee = dataTypes.single().typeSpec()
        // Check data class
        assertThat(employee.name()).isEqualTo("AdminFeatureToggle")
        assertThat(employee.fieldSpecs().size).isEqualTo(2)
        assertThat(employee.fieldSpecs()).extracting("name").contains("enabled", "boxedEnabled")

        val annotations = employee.annotations()
        assertThat(annotations).contains(disableJsonTypeInfoAnnotation())

        val person = interfaces.find { it.typeSpec().name() == "FeatureToggle" }
        assertThat(person.toString()).isEqualTo(
            """
               |package com.netflix.graphql.dgs.codegen.tests.generated.types;
               |
               |import com.fasterxml.jackson.annotation.JsonSubTypes;
               |import com.fasterxml.jackson.annotation.JsonTypeInfo;
               |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
               |import java.lang.Boolean;
               |
               |@Generated
               |@JsonTypeInfo(
               |    use = JsonTypeInfo.Id.NAME,
               |    include = JsonTypeInfo.As.PROPERTY,
               |    property = "__typename"
               |)
               |@JsonSubTypes(@JsonSubTypes.Type(value = AdminFeatureToggle.class, name = "AdminFeatureToggle"))
               |public interface FeatureToggle {
               |  boolean isEnabled();
               |
               |  void setEnabled(boolean enabled);
               |
               |  Boolean getBoxedEnabled();
               |
               |  void setBoxedEnabled(Boolean boxedEnabled);
               |}
               |
            """.trimMargin(),
        )

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateInterfaceClassWithInterfaceFields() {
        // schema contains nullable, non-nullable and list types as interface fields  and fields that are
        // not interfaces
        val schema =
            """
            |interface Pet {
            |   id: ID!
            |   name: String
            |   address: [String!]!
            |   mother: Pet!
            |   father: Pet
            |   parents: [Pet]
            |   friends: [[Pet]]
            |   siblings: [Pet]!
            |}
            |
            |type Dog implements Pet {
            |    id: ID!
            |    name: String
            |    address: [String!]!
            |    mother: Dog!
            |    father: Dog
            |    parents: [Dog]
            |    friends: [[Dog]]
            |    siblings: [Dog]!
            |}
            | 
            |type Bird implements Pet {
            |   id: ID!
            |   name: String
            |   address: [String!]!
            |   mother: Bird!
            |   father: Bird
            |   parents: [Bird]
            |   friends: [[Bird]]
            |   siblings: [Bird]!
            |}
            """.trimMargin()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes, interfaces) = codeGenResult

        assertThat(interfaces[0].toString()).isEqualTo(
            """
                |package com.netflix.graphql.dgs.codegen.tests.generated.types;
                |
                |import com.fasterxml.jackson.annotation.JsonSubTypes;
                |import com.fasterxml.jackson.annotation.JsonTypeInfo;
                |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
                |import java.lang.String;
                |import java.util.List;
                |
                |@Generated
                |@JsonTypeInfo(
                |    use = JsonTypeInfo.Id.NAME,
                |    include = JsonTypeInfo.As.PROPERTY,
                |    property = "__typename"
                |)
                |@JsonSubTypes({
                |    @JsonSubTypes.Type(value = Dog.class, name = "Dog"),
                |    @JsonSubTypes.Type(value = Bird.class, name = "Bird")
                |})
                |public interface Pet {
                |  String getId();
                |
                |  void setId(String id);
                |
                |  String getName();
                |
                |  void setName(String name);
                |
                |  List<String> getAddress();
                |
                |  void setAddress(List<String> address);
                |
                |  Pet getMother();
                |
                |  Pet getFather();
                |}
            |
            """.trimMargin(),
        )

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateInterfaceClassWithInterfaceFieldsOfDifferentType() {
        val schema =
            """
            |interface Pet {
            |   name: String
            |   diet: Diet
            |}
            |     
            |interface Diet {
            |   calories: String
            |}
            |    
            |type Vegetarian implements Diet {
            |    calories: String
            |    vegetables: [String]
            |}
            |    
            |type Dog implements Pet {
            |    name: String
            |    diet: Vegetarian
            |}
            """.trimMargin()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes, interfaces) = codeGenResult

        assertThat(interfaces[0].toString()).isEqualTo(
            """
                |package com.netflix.graphql.dgs.codegen.tests.generated.types;
                |
                |import com.fasterxml.jackson.annotation.JsonSubTypes;
                |import com.fasterxml.jackson.annotation.JsonTypeInfo;
                |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
                |import java.lang.String;
                |
                |@Generated
                |@JsonTypeInfo(
                |    use = JsonTypeInfo.Id.NAME,
                |    include = JsonTypeInfo.As.PROPERTY,
                |    property = "__typename"
                |)
                |@JsonSubTypes(@JsonSubTypes.Type(value = Dog.class, name = "Dog"))
                |public interface Pet {
                |  String getName();
                |
                |  void setName(String name);
                |
                |  Diet getDiet();
                |}
            |
            """.trimMargin(),
        )

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateDataClassWithInterface() {
        val schema =
            """
            type Query {
                people: [Person]
            }
            
            interface Person {
                firstname: String
                lastname: String
            }
            
            type Employee implements Person {
                firstname: String
                lastname: String
                company: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes, interfaces) = codeGenResult

        assertThat(dataTypes.size).isEqualTo(1)
        val employee = dataTypes.single().typeSpec()
        // Check data class
        assertThat(employee.name()).isEqualTo("Employee")
        assertThat(employee.fieldSpecs().size).isEqualTo(3)
        assertThat(employee.fieldSpecs()).extracting("name").contains("firstname", "lastname", "company")

        val annotations = employee.annotations()
        assertThat(annotations).contains(disableJsonTypeInfoAnnotation())

        val person = interfaces.find { it.typeSpec().name() == "Person" }
        assertThat(person.toString()).isEqualTo(
            """
               |package com.netflix.graphql.dgs.codegen.tests.generated.types;
               |
               |import com.fasterxml.jackson.annotation.JsonSubTypes;
               |import com.fasterxml.jackson.annotation.JsonTypeInfo;
               |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
               |import java.lang.String;
               |
               |@Generated
               |@JsonTypeInfo(
               |    use = JsonTypeInfo.Id.NAME,
               |    include = JsonTypeInfo.As.PROPERTY,
               |    property = "__typename"
               |)
               |@JsonSubTypes(@JsonSubTypes.Type(value = Employee.class, name = "Employee"))
               |public interface Person {
               |  String getFirstname();
               |
               |  void setFirstname(String firstname);
               |
               |  String getLastname();
               |
               |  void setLastname(String lastname);
               |}
               |
            """.trimMargin(),
        )

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateDataClassWitRecursiveField() {
        val schema =
            """
            type Query {
                people: [Person]
            }

            type Person {
                firstname: String
                lastname: String
                friends: [Person]
            }

            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        // Check data class
        assertThat(dataTypes.size).isEqualTo(1)
        assertThat(dataTypes[0].typeSpec().name()).isEqualTo("Person")
        assertThat(dataTypes[0].typeSpec().fieldSpecs().size).isEqualTo(3)
        assertThat(dataTypes[0].typeSpec().fieldSpecs()).extracting("name").contains("firstname", "lastname", "friends")

        // Check type of friends field
        val parameterizedType = ParameterizedTypeName.get(ClassName.get(List::class.java), ClassName.get(TYPES_PACKAGE_NAME, "Person"))
        assertThat(dataTypes[0].typeSpec().fieldSpecs())
            .withFailMessage("Incorrect type for friends field. List<Person> expected.")
            .filteredOn { it.name() == "friends" }
            .extracting("type", ParameterizedTypeName::class.java)
            .contains(parameterizedType)

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateDataClassWitDeeplyNestedComplexField() {
        val schema =
            """
            type Query {
                cars: [Car]
            }
            
            type Car {
                make: String
                model: String
                engine: Engine
            }

            type Engine {
                type: String
                bhp: Int
                size: Float
                performance: Performance
            }
            
            type Performance {
                zeroToSixty: Float
                quarterMile: Float
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes).extracting("typeSpec.name").contains("Car", "Engine", "Performance")
        assertThat(dataTypes)
            .filteredOn("typeSpec.name", "Engine")
            .extracting("typeSpec")
            .flatExtracting("fieldSpecs")
            .filteredOn("name", "performance")
            .extracting("type.simpleName")
            .containsExactly("Performance")

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateDataClassWithNoAllConstructor() {
        val schema =
            """
            type Query {
                cars: [Car]
            }
            
            type Car {
                make: String
                model: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    javaGenerateAllConstructor = false,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes[0].typeSpec().methodSpecs())
            .filteredOn { it.name().equals("<init>") && it.parameters().isNotEmpty() }
            .hasSize(0)
        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateDataClassWithAllConstructor() {
        val schema =
            """
            type Query {
                cars: [Car]
            }
            
            type Car {
                make: String
                model: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes[0].typeSpec().methodSpecs())
            .filteredOn { it.name().equals("<init>") && it.parameters().isNotEmpty() }
            .hasSize(1)
        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateEnum() {
        val schema =
            """
            type Query {
                people: [Person]
            }
            
            enum EmployeeTypes {
                ENGINEER
                MANAGER
                DIRECTOR
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()

        // Check generated enum type
        assertThat(codeGenResult.javaEnumTypes.size).isEqualTo(1)
        assertThat(codeGenResult.javaEnumTypes[0].typeSpec().name()).isEqualTo("EmployeeTypes")
        assertThat(
            codeGenResult.javaEnumTypes[0]
                .typeSpec()
                .enumConstants()
                .size,
        ).isEqualTo(3)
        assertThat(codeGenResult.javaEnumTypes[0].typeSpec().enumConstants()).containsKeys("ENGINEER", "MANAGER", "DIRECTOR")

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateEnumWithReservedKeywords() {
        val schema =
            """
            type Query {
                people: [Person]
            }
            
            enum EmployeeTypes {
                default
                root
                new
                name
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()

        // Check generated enum type
        assertThat(codeGenResult.javaEnumTypes.size).isEqualTo(1)
        assertThat(codeGenResult.javaEnumTypes[0].typeSpec().name()).isEqualTo("EmployeeTypes")
        assertThat(codeGenResult.javaEnumTypes[0].typeSpec().enumConstants()).containsOnlyKeys("_default", "_root", "_new", "name")

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateDataWithReservedKeywords() {
        val schema =
            """
            type Query {
                people: [Person]
            }
            
            type Person {
                package: Parcel
            }
            
            type Parcel {
                 name: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateClientApi = true,
                ),
            ).generate()

        assertCompilesJava(codeGenResult)
    }

    @Nested
    inner class EnumAnnotationTest {
        @Test
        fun `generates annotations from directive`() {
            val schema =
                """
                enum EmployeeTypes {
                    ENGINEER @deprecated(reason: "chatGPT does the engineering now")
                    MANAGER
                    DIRECTOR
                }
                """.trimIndent()

            val codeGenResult =
                CodeGen(
                    CodeGenConfig(
                        schemas = setOf(schema),
                        packageName = BASE_PACKAGE_NAME,
                        addDeprecatedAnnotation = true,
                    ),
                ).generate()

            val enum = codeGenResult.javaEnumTypes[0].toString()

            assertThat(enum).isEqualTo(
                """
                package com.netflix.graphql.dgs.codegen.tests.generated.types;
                
                import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
                import java.lang.Deprecated;
                
                @Generated
                public enum EmployeeTypes {
                  /**
                   * chatGPT does the engineering now
                   */
                  @Deprecated
                  ENGINEER,
                
                  MANAGER,
                
                  DIRECTOR
                }
                
                """.trimIndent(),
            )

            assertCompilesJava(codeGenResult)
        }

        @Test
        fun `adds custom annotation when setting enabled`() {
            val schema =
                """
                enum SomeEnum {
                    ENUM_VALUE @annotate(name: "ValidName", type: "validator")
                }
                """.trimIndent()

            val codeGenResult =
                CodeGen(
                    CodeGenConfig(
                        schemas = setOf(schema),
                        packageName = BASE_PACKAGE_NAME,
                        generateCustomAnnotations = true,
                    ),
                ).generate()

            val enum = codeGenResult.javaEnumTypes[0].toString()

            assertThat(enum).isEqualTo(
                """
                |package com.netflix.graphql.dgs.codegen.tests.generated.types;
                |
                |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
                |
                |@Generated
                |public enum SomeEnum {
                |  @ValidName
                |  ENUM_VALUE
                |}
                |
                """.trimMargin(),
            )
        }
    }

    @Test
    fun generateExtendedEnum() {
        val schema =
            """
             type Query {
                people: [Person]
            }
            
            enum EmployeeTypes {
                ENGINEER
                MANAGER
                DIRECTOR
            }
            
            extend enum EmployeeTypes {
                QA
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()

        // Check generated enum type
        assertThat(codeGenResult.javaEnumTypes.size).isEqualTo(1)
        assertThat(codeGenResult.javaEnumTypes[0].typeSpec().name()).isEqualTo("EmployeeTypes")
        assertThat(
            codeGenResult.javaEnumTypes[0]
                .typeSpec()
                .enumConstants()
                .size,
        ).isEqualTo(4)
        assertThat(codeGenResult.javaEnumTypes[0].typeSpec().enumConstants()).containsKeys("ENGINEER", "MANAGER", "DIRECTOR", "QA")

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateDataFetcherClass() {
        val schema =
            """
            type Query {
                people: [Person]
            }
            
            type Person {
                firstname: String
                lastname: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val dataFetchers = codeGenResult.javaDataFetchers
        val dataTypes = codeGenResult.javaDataTypes

        assertThat(dataFetchers.size).isEqualTo(1)
        assertThat(dataFetchers[0].typeSpec().name()).isEqualTo("PeopleDatafetcher")
        assertThat(dataFetchers[0].packageName()).isEqualTo(DATA_FETCHER_PACKAGE_NAME)
        assertCompilesJava(codeGenResult)
    }

    class MappedTypesTestCases : ArgumentsProvider {
        override fun provideArguments(context: ExtensionContext): Stream<out Arguments> =
            Stream.of(
                arguments("java.time.LocalDateTime", "java.time.LocalDateTime"),
                arguments("String", "java.lang.String"),
                arguments("BigDecimal", "java.math.BigDecimal"),
                arguments("Map", "java.util.Map"),
                arguments("ArrayList", "java.util.ArrayList"),
                arguments("ArrayList<String>", "java.util.ArrayList<java.lang.String>"),
                arguments("java.util.Map", "java.util.Map"),
                arguments("java.lang.String", "java.lang.String"),
                arguments("Map<String, Object>", "java.util.Map<java.lang.String, java.lang.Object>"),
                arguments("ArrayList<? extends Number>", "java.util.ArrayList<? extends java.lang.Number>"),
                arguments("ArrayList<? super Integer>", "java.util.ArrayList<? super java.lang.Integer>"),
                arguments("Map<? extends Double, ? super Float>", "java.util.Map<? extends java.lang.Double, ? super java.lang.Float>"),
                arguments(
                    "ArrayList<LinkedList<Set<HashSet<String>>>>",
                    "java.util.ArrayList<java.util.LinkedList<java.util.Set<java.util.HashSet<java.lang.String>>>>",
                ),
                arguments(
                    "Map<Map<Byte, Short>, Map<Long, Boolean>>",
                    "java.util.Map<java.util.Map<java.lang.Byte, java.lang.Short>, java.util.Map<java.lang.Long, java.lang.Boolean>>",
                ),
                arguments("ArrayList<?>", "java.util.ArrayList<java.lang.Object>"),
                arguments("Map<?, ?>", "java.util.Map<java.lang.Object, java.lang.Object>"),
            )
    }

    @Nested
    inner class GenerateDataClassesWithMappedTypes {
        private val schema =
            """
            type Query {
                data: JSON
                person: Person
            }
            
            type Person {
                firstname: String
                data: JSON
                dataNotNullable: JSON!
            }
            """.trimIndent()

        @Nested
        inner class ValidCases {
            @ParameterizedTest
            @ArgumentsSource(MappedTypesTestCases::class)
            fun testValidCase(
                mappedTypeAsString: String,
                expected: String,
            ) {
                val codeGenResult =
                    CodeGen(
                        CodeGenConfig(
                            schemas = setOf(schema),
                            packageName = BASE_PACKAGE_NAME,
                            typeMapping = mapOf("JSON" to mappedTypeAsString),
                        ),
                    ).generate()
                val (dataTypes) = codeGenResult
                assertThat(dataTypes.size).isEqualTo(1)
                assertThat(dataTypes[0].typeSpec().name()).isEqualTo("Person")
                assertThat(dataTypes[0].packageName()).isEqualTo(TYPES_PACKAGE_NAME)
                assertThat(dataTypes[0].typeSpec().fieldSpecs()).hasSize(3)
                assertThat(dataTypes[0].typeSpec().fieldSpecs())
                    .extracting("name")
                    .contains("firstname", "data", "dataNotNullable")
                assertThat(
                    dataTypes[0]
                        .typeSpec()
                        .fieldSpecs()[1]
                        .type()
                        .toString(),
                ).isEqualTo(expected)
                assertThat(
                    dataTypes[0]
                        .typeSpec()
                        .fieldSpecs()[2]
                        .type()
                        .toString(),
                ).isEqualTo(expected)
                assertCompilesJava(codeGenResult)
            }
        }

        @Nested
        inner class WrongCases {
            @ParameterizedTest
            @ValueSource(
                strings = [
                    "",
                    "java.util.Map<",
                    "java.util.Map>",
                    "java.util.Map><",
                    "java.util.Map<>",
                    "java.util.Map<String, java.util.ArrayList<>",
                    "java.util.Map<<String, java.util.ArrayList<String>>",
                    "java.util.Map<String, java.util.ArrayList<>>>",
                    "java.util.Map<? extends>",
                    "java.util.Map<? super>",
                    "java.util.Map<extends>",
                    "java.util.Map<super>",
                    "?",
                ],
            )
            fun testWrongCase(mappedTypeAsString: String) {
                assertThrows<IllegalArgumentException> {
                    CodeGen(
                        CodeGenConfig(
                            schemas = setOf(schema),
                            packageName = BASE_PACKAGE_NAME,
                            typeMapping = mapOf("JSON" to mappedTypeAsString),
                        ),
                    ).generate()
                }
            }
        }
    }

    @Test
    fun `Skip generating a data class when the type is mapped`() {
        val schema =
            """
            type Query {
                person: Person
            }
            
            type Person {
                firstname: String
                lastname: String
                birthDate: Date
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping = mapOf("Person" to "mypackage.Person"),
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(0)
    }

    @Test
    fun `Use mapped type name when the type is mapped`() {
        val schema =
            """
            type Query {                
                search: SearchResult
            }
            
            type SearchResult {
                person: Person
            }
            
            type Person {
                firstname: String
                lastname: String
                birthDate: Date
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping = mapOf("Person" to "mypackage.Person"),
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        assertThat(
            dataTypes[0]
                .typeSpec()
                .fieldSpecs()[0]
                .type()
                .toString(),
        ).isEqualTo("mypackage.Person")
    }

    @Test
    fun `Use mapped type name when the type implements not-mapped interface`() {
        val schema =
            """
            interface Pet {
              name: ID!
            }
            type Cat implements Pet {
              name: ID!
            }
            type Dog implements Pet {
              name: ID!
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    language = Language.JAVA,
                    typeMapping =
                        mapOf(
                            "Cat" to "mypackage.Cat",
                        ),
                ),
            ).generate()
        val interfaces = codeGenResult.javaInterfaces

        assertThat(interfaces.size).isEqualTo(2)
        assertThat(interfaces[0].toString()).isEqualTo(
            """
                |package com.netflix.graphql.dgs.codegen.tests.generated.types;
                |
                |import com.fasterxml.jackson.annotation.JsonSubTypes;
                |import com.fasterxml.jackson.annotation.JsonTypeInfo;
                |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
                |import java.lang.String;
                |import mypackage.Cat;
                |
                |@Generated
                |@JsonTypeInfo(
                |    use = JsonTypeInfo.Id.NAME,
                |    include = JsonTypeInfo.As.PROPERTY,
                |    property = "__typename"
                |)
                |@JsonSubTypes({
                |    @JsonSubTypes.Type(value = Cat.class, name = "Cat"),
                |    @JsonSubTypes.Type(value = Dog.class, name = "Dog")
                |})
                |public interface Pet {
                |  String getName();
                |
                |  void setName(String name);
                |}
                |
            """.trimMargin(),
        )
    }

    @Test
    fun `Use mapped type name when the type is mapped for interface`() {
        val schema =
            """
            type Query {                
                search: SearchResult
            }
            
            type SearchResult {
                item: SomethingWithAName
            }
            
            interface SomethingWithAName {
                name: String
            }
            
            type Person implements SomethingWithAName {
                name: String
            }
            """.trimIndent()

        val (dataTypes, javaInterfaces) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping =
                        mapOf(
                            "SomethingWithAName" to "mypackage.SomethingWithAName",
                            "Person" to "mypackage.Person",
                        ),
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        assertThat(
            dataTypes[0]
                .typeSpec()
                .fieldSpecs()[0]
                .type()
                .toString(),
        ).isEqualTo("mypackage.SomethingWithAName")
    }

    @Test
    fun `Use mapped type name when the type is mapped for interface without custom implementation type`() {
        val schema =
            """
            type Query {                
                search: SearchResult
            }
            
            type SearchResult {
                item: SomethingWithAName
            }
            
            interface SomethingWithAName {
                name: String
            }
            
            type Person implements SomethingWithAName {
                name: String
            }
            """.trimIndent()

        val (dataTypes, javaInterfaces) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping =
                        mapOf(
                            "SomethingWithAName" to "mypackage.SomethingWithAName",
                        ),
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(2)
        assertThat(
            dataTypes[0]
                .typeSpec()
                .fieldSpecs()[0]
                .type()
                .toString(),
        ).isEqualTo("mypackage.SomethingWithAName")
        assertThat((dataTypes[1].typeSpec().superinterfaces()[0].toString())).contains("mypackage.SomethingWithAName")
    }

    @Test
    fun `Use mapped type name when the type is mapped for union`() {
        val schema =
            """
            type Query {                
                search: SearchResult
            }
            
            union SearchResult = Actor | Movie
                     
            type Movie {
                title: String
            }
            
            type Actor {
                name: String
            }
            """.trimIndent()

        val (dataTypes, javaInterfaces) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping =
                        mapOf(
                            "SearchResult" to "mypackage.SearchResult",
                            "Movie" to "mypackage.Movie",
                            "Actor" to "mypackage.Actor",
                        ),
                ),
            ).generate()

        assertThat(dataTypes).isEmpty()
    }

    @Test
    fun `Use mapped type name when a concrete type of a union is mapped`() {
        val schema =
            """
            type Query {                
                search: SearchResult
            }
            
            union SearchResult = Actor | Movie
                     
            type Movie {
                title: String
            }
            
            type Actor {
                name: String
            }
            """.trimIndent()

        val (dataTypes, javaInterfaces) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping =
                        mapOf(
                            "Actor" to "mypackage.Actor",
                        ),
                ),
            ).generate()

        assertThat(dataTypes).hasSize(1)
        assertThat(javaInterfaces).hasSize(2)
        assertThat(dataTypes[0].typeSpec().name()).isEqualTo("Movie")
    }

    @Test
    fun `Use mapped type name for input type`() {
        val schema =
            """
             type Query {                
                 search(input: SearchInput): String
             }
             
            input SearchInput {
             title: String
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping =
                        mapOf(
                            "SearchInput" to "mypackage.SearchInput",
                        ),
                ),
            ).generate()

        assertThat(dataTypes).hasSize(0)
    }

    @Test
    fun `Use mapped type name for enum`() {
        val schema =
            """
             type Query {                
                 state: State
             }
             
            enum State {
                 ACTIVE, 
                 TERMINATED
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping =
                        mapOf(
                            "State" to "mypackage.State",
                        ),
                ),
            ).generate()

        assertThat(result.javaDataTypes).isEmpty()
        assertThat(result.javaEnumTypes).isEmpty()
    }

    @Test
    fun generateInputTypes() {
        val schema =
            """
            type Query {
                movies(filter: MovieFilter)
            }
            
            input MovieFilter {
                genre: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes.size).isEqualTo(1)
        assertThat(dataTypes[0].typeSpec().name()).isEqualTo("MovieFilter")
        assertThat(dataTypes[0].packageName()).isEqualTo(TYPES_PACKAGE_NAME)

        assertThat(dataTypes[0].typeSpec().fieldSpecs().size).isEqualTo(1)
        assertThat(dataTypes[0].typeSpec().fieldSpecs()).extracting("name").contains("genre")

        assertCompilesJava(codeGenResult)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun generateInputWithDefaultValueForEnum(trackInputFieldSet: Boolean) {
        val schema =
            """
            enum Color {
                red
            }
            
            input ColorFilter {
                color: Color = red
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(schemas = setOf(schema), packageName = BASE_PACKAGE_NAME, trackInputFieldSet = trackInputFieldSet),
            ).generate()
        val (dataTypes, _, enumTypes) = codeGenResult
        assertThat(dataTypes).hasSize(1)

        val data = dataTypes[0]
        assertThat(data.packageName()).isEqualTo(TYPES_PACKAGE_NAME)

        val type = data.typeSpec()
        assertThat(type.name()).isEqualTo("ColorFilter")

        val fields = type.fieldSpecs()
        assertThat(fields).hasSize(1)

        val colorField = fields[0]
        assertThat(colorField.name()).isEqualTo("color")
        if (trackInputFieldSet) {
            assertThat(colorField.type().toString()).isEqualTo("java.util.Optional<$TYPES_PACKAGE_NAME.Color>")
            assertThat(colorField.initializer().toString()).isEqualTo("Optional.of($TYPES_PACKAGE_NAME.Color.red)")
        } else {
            assertThat(colorField.type().toString()).isEqualTo("$TYPES_PACKAGE_NAME.Color")
            assertThat(colorField.initializer().toString()).isEqualTo("$TYPES_PACKAGE_NAME.Color.red")
        }

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateInputWithDefaultValueForComplexType() {
        val schema =
            """
            enum Color {
                red
            }
            
            input ColorFilter {
                color: Color = red
            }
            
            input Car {
                color: Color = red
                make: String
            }
            
            input MyCar {
                car: Car = {color: red}
            }
            """.trimIndent()

        val codeGenResult = CodeGen(CodeGenConfig(schemas = setOf(schema), packageName = BASE_PACKAGE_NAME)).generate()
        val (dataTypes, _, enumTypes) = codeGenResult

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateInputWithDefaultValueForArray() {
        val schema =
            """
            input SomeType {
                names: [String] = []
            }
            """.trimIndent()

        val codeGenResult = CodeGen(CodeGenConfig(schemas = setOf(schema), packageName = BASE_PACKAGE_NAME)).generate()
        val (dataTypes) = codeGenResult
        assertThat(dataTypes).hasSize(1)

        val data = dataTypes[0]
        assertThat(data.packageName()).isEqualTo(TYPES_PACKAGE_NAME)

        val type = data.typeSpec()
        assertThat(type.name()).isEqualTo("SomeType")

        val fields = type.fieldSpecs()
        assertThat(fields).hasSize(1)

        val colorField = fields[0]
        assertThat(colorField.name()).isEqualTo("names")
        assertThat(colorField.initializer().toString()).isEqualTo("java.util.Collections.emptyList()")

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateInputWithDefaultStringValueForArray() {
        val schema =
            """
            input SomeType {
                names: [String] = ["A", "B"]
            }
            """.trimIndent()

        val codeGenResult = CodeGen(CodeGenConfig(schemas = setOf(schema), packageName = BASE_PACKAGE_NAME)).generate()
        val (dataTypes) = codeGenResult
        assertThat(dataTypes).hasSize(1)

        val data = dataTypes[0]
        assertThat(data.packageName()).isEqualTo(TYPES_PACKAGE_NAME)

        val type = data.typeSpec()
        assertThat(type.name()).isEqualTo("SomeType")

        val fields = type.fieldSpecs()
        assertThat(fields).hasSize(1)

        val colorField = fields[0]
        assertThat(colorField.name()).isEqualTo("names")
        assertThat(colorField.initializer().toString()).isEqualTo("""java.util.Arrays.asList("A", "B")""")

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateInputWithDefaultIntValueForArray() {
        val schema =
            """
            input SomeType {
                numbers: [Int] = [1, 2, 3]
            }
            """.trimIndent()

        val codeGenResult = CodeGen(CodeGenConfig(schemas = setOf(schema), packageName = BASE_PACKAGE_NAME)).generate()
        val (dataTypes) = codeGenResult
        assertThat(dataTypes).hasSize(1)

        val data = dataTypes[0]
        assertThat(data.packageName()).isEqualTo(TYPES_PACKAGE_NAME)

        val type = data.typeSpec()
        assertThat(type.name()).isEqualTo("SomeType")

        val fields = type.fieldSpecs()
        assertThat(fields).hasSize(1)

        val colorField = fields[0]
        assertThat(colorField.name()).isEqualTo("numbers")
        assertThat(colorField.initializer().toString()).isEqualTo("""java.util.Arrays.asList(1, 2, 3)""")

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateInputWithDefaultEnumValueForArray() {
        val schema =
            """
            input SomeType {
                colors: [Color] = [red]
            }
            
            enum Color {
                red,
                blue
            }
            """.trimIndent()

        val codeGenResult = CodeGen(CodeGenConfig(schemas = setOf(schema), packageName = BASE_PACKAGE_NAME)).generate()
        val (dataTypes, _, enumTypes) = codeGenResult
        assertThat(dataTypes).hasSize(1)

        val data = dataTypes[0]
        assertThat(data.packageName()).isEqualTo(TYPES_PACKAGE_NAME)

        val type = data.typeSpec()
        assertThat(type.name()).isEqualTo("SomeType")

        val fields = type.fieldSpecs()
        assertThat(fields).hasSize(1)

        val colorField = fields[0]
        assertThat(colorField.name()).isEqualTo("colors")
        assertThat(colorField.initializer().toString()).isEqualTo("""java.util.Arrays.asList($TYPES_PACKAGE_NAME.Color.red)""")

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateInputWithDefaultNullValue() {
        val schema =
            """
            input QuantityRuleInput {
                maximum: Int = null
                minimum: Int!
            }
            """.trimIndent()

        val codeGenResult = CodeGen(CodeGenConfig(schemas = setOf(schema), packageName = BASE_PACKAGE_NAME)).generate()
        val (dataTypes) = codeGenResult
        assertThat(dataTypes).hasSize(1)

        val data = dataTypes[0]
        assertThat(data.packageName()).isEqualTo(TYPES_PACKAGE_NAME)

        val type = data.typeSpec()
        assertThat(type.name()).isEqualTo("QuantityRuleInput")

        val fields = type.fieldSpecs()
        val maximumField = fields.find { it.name() == "maximum" }
        assertThat(maximumField).isNotNull
        assertThat(maximumField!!.initializer().toString()).isEqualTo("null")

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateExtendedInputTypes() {
        val schema =
            """
            type Query {
                movies(filter: MovieFilter)
            }
            
            input MovieFilter {
                genre: String
            }
            
            extend input MovieFilter {
                releaseYear: Int
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes.size).isEqualTo(1)
        assertThat(dataTypes[0].typeSpec().name()).isEqualTo("MovieFilter")
        assertThat(dataTypes[0].packageName()).isEqualTo(TYPES_PACKAGE_NAME)

        assertThat(dataTypes[0].typeSpec().fieldSpecs().size).isEqualTo(2)
        assertThat(dataTypes[0].typeSpec().fieldSpecs()).extracting("name").contains("genre", "releaseYear")
        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateToStringMethodForTypes() {
        val schema =
            """
            type Query {
                people: [Person]
            }
            
            type Person {
                firstname: String
                lastname: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes[0].typeSpec().methodSpecs()).extracting("name").contains("toString")
        val expectedString = """return "Person{firstname='" + firstname + "', lastname='" + lastname + "'}";"""
        val generatedString =
            dataTypes[0]
                .typeSpec()
                .methodSpecs()
                .single { it.name() == "toString" }
                .code()
                .toString()
                .trimIndent()
        assertThat(generatedString).isEqualTo(expectedString)
        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateToStringMethodForSensitiveType() {
        val schema =
            """
            type Query {
                people: [Person]
            }

            type Person {
                firstname: String
                lastname: String
                password: String @sensitive(reason:"PII")
            }
            directive @sensitive on FIELD_DEFINITION
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes[0].typeSpec().methodSpecs()).extracting("name").contains("toString")
        val expectedString = """return "Person{firstname='" + firstname + "', lastname='" + lastname + "', password='*****'}";"""
        val generatedString =
            dataTypes[0]
                .typeSpec()
                .methodSpecs()
                .single { it.name() == "toString" }
                .code()
                .toString()
                .trimIndent()
        assertThat(generatedString).isEqualTo(expectedString)
        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateToStringMethodForSensitiveInputType() {
        val schema =
            """
            type Query {
                people(filter: PersonFilter): [Person]
            }
            input PersonFilter {
                email: String @sensitive
            }
            directive @sensitive on INPUT_FIELD_DEFINITION
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes[0].typeSpec().methodSpecs()).extracting("name").contains("toString")
        val expectedString = """return "PersonFilter{email='*****'}";"""
        val generatedString =
            dataTypes[0]
                .typeSpec()
                .methodSpecs()
                .single { it.name() == "toString" }
                .code()
                .toString()
                .trimIndent()
        assertThat(generatedString).isEqualTo(expectedString)
        assertCompilesJava(codeGenResult)
    }

    @ParameterizedTest(name = "{index} => Snake Case? {0}; expected names {1}")
    @MethodSource("generateConstantsArguments")
    fun `Generates constants from Type names available via the DgsConstants class`(
        snakeCaseEnabled: Boolean,
        constantNames: List<String>,
    ) {
        val schema =
            """
            type Query {
                people: [Person]
            }

            type Person {
                firstname: String
                lastname: String
                metadata: PersonMetaData
            }
            
            type PersonMetaData { data: [String] }
            type VPersonMetaData { data: [String] }
            type V1PersonMetaData { data: [String] }
            type URLMetaData { data: [String] }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    snakeCaseConstantNames = snakeCaseEnabled,
                ),
            ).generate()
        val type = result.javaConstants[0].typeSpec()
        assertThat(type.name()).isEqualTo("DgsConstants")
        assertThat(type.typeSpecs()).extracting("name").containsExactlyElementsOf(constantNames)
        assertThat(type.typeSpecs()[0].fieldSpecs()).extracting("name").containsExactly("TYPE_NAME", "People")
    }

    @Test
    fun generateConstantsForInputTypes() {
        val schema =
            """
            type Query {
                people(filter: PersonFilter): [Person]
            }
            
            type Person {
                firstname: String
                lastname: String
            }
            
            input PersonFilter {
                email: String
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val type = result.javaConstants[0].typeSpec()
        assertThat(type.typeSpecs()).extracting("name").containsExactly("QUERY", "PERSON", "PERSONFILTER")
        assertThat(type.typeSpecs()[2].fieldSpecs()).extracting("name").containsExactly("TYPE_NAME", "Email")
        assertThat(
            type
                .typeSpecs()[2]
                .fieldSpecs()[0]
                .initializer()
                .toString(),
        ).contains("\"PersonFilter\"")
    }

    @Test
    fun generateConstantsWithExtendedInputTypes() {
        val schema =
            """
            type Query {
                people(filter: PersonFilter): [Person]
            }
            
            type Person {
                firstname: String
                lastname: String
            }
            
            input PersonFilter {
                email: String
            }
            
            extend input PersonFilter {
                birthYear: Int
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val type = result.javaConstants[0].typeSpec()
        assertThat(type.typeSpecs()).extracting("name").containsExactly("QUERY", "PERSON", "PERSONFILTER")
        assertThat(type.typeSpecs()[2].fieldSpecs()).extracting("name").containsExactly("TYPE_NAME", "Email", "BirthYear")
    }

    @Test
    fun generateConstantsWithExtendedTypes() {
        val schema =
            """
            type Query {
                people: [Person]
            }
            
            type Person {
                firstname: String
                lastname: String
            }
            
            extend type Person {
                email: String
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val type = result.javaConstants[0].typeSpec()
        assertThat(type.typeSpecs()).extracting("name").containsExactly("QUERY", "PERSON")
        assertThat(type.typeSpecs()[1].fieldSpecs()).extracting("name").containsExactly("TYPE_NAME", "Firstname", "Lastname", "Email")
    }

    @Test
    fun generateConstantsWithExtendedQuery() {
        val schema =
            """
            type Query {
                people: [Person]
            }
            
            type Person {
                firstname: String
                lastname: String
            }
            
            extend type Query {
                friends: [Person]
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val type = result.javaConstants[0].typeSpec()
        assertThat(type.typeSpecs()).extracting("name").containsExactly("QUERY", "PERSON")
        assertThat(type.typeSpecs()[0].fieldSpecs()).extracting("name").containsExactly("TYPE_NAME", "People", "Friends")
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun generateConstantsForQueryInputArguments(snakeCaseEnabled: Boolean) {
        val schema =
            """
            type Query {
                shows(titleFilter: String,moveFilter: MovieFilter): [Show]
            }
            
            type Show {
                name: String
            }
            
            input MovieFilter {
                title: String
                genre: Genre
                language: Language
                tags: [String]
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    snakeCaseConstantNames = snakeCaseEnabled,
                ),
            ).generate()
        val type = result.javaConstants[0].typeSpec()
        val movieFilterName = if (snakeCaseEnabled) "MOVIE_FILTER" else "MOVIEFILTER"
        assertThat(type.typeSpecs()).extracting("name").containsExactly("QUERY", "SHOW", movieFilterName)
        assertThat(type.typeSpecs()[0].typeSpecs()).extracting("name").containsExactly("SHOWS_INPUT_ARGUMENT")
        assertThat(type.typeSpecs()[0].typeSpecs()[0].fieldSpecs())
            .extracting("name")
            .containsExactly("TitleFilter", "MoveFilter")
    }

    @Test
    fun `Dedupe Query in Constants to support multiple schema files`() {
        val schema =
            """
            type Query {
                q1: String
            }
            
            type Query {
                q2: String
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val type = result.javaConstants[0].typeSpec()
        assertThat(type.typeSpecs()).extracting("name").containsExactly("QUERY")
        assertThat(type.typeSpecs()[0].fieldSpecs())
            .extracting("name")
            .contains("Q1", "Q2")
    }

    @Test
    fun `Dedupe type names in Constants to support multiple schema files`() {
        val schema =
            """
            type Person {
                q1: String
            }
            
            type Person {
                q2: String
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val type = result.javaConstants[0].typeSpec()
        assertThat(type.typeSpecs()).extracting("name").containsExactly("PERSON")
        assertThat(type.typeSpecs()[0].fieldSpecs())
            .extracting("name")
            .contains("Q1", "Q2")
    }

    @Test
    fun `Dedupe input type names in Constants to support multiple schema files`() {
        val schema =
            """
            input QueryInput {
                q1: String
            }
            
            input QueryInput {
                q2: String
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val type = result.javaConstants[0].typeSpec()
        assertThat(type.typeSpecs()).extracting("name").containsExactly("QUERYINPUT")
        assertThat(type.typeSpecs()[0].fieldSpecs())
            .extracting("name")
            .contains("Q1", "Q2")
    }

    @Test
    fun `Dedupe interface type names in Constants to support multiple schema files`() {
        val schema =
            """
            interface SomeInterface {
                q1: String
            }
            
            interface SomeInterface {
                q2: String
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val type = result.javaConstants[0].typeSpec()
        assertThat(type.typeSpecs()).extracting("name").containsExactly("SOMEINTERFACE")
        assertThat(type.typeSpecs()[0].fieldSpecs())
            .extracting("name")
            .contains("Q1", "Q2")
    }

    @Test
    fun generateUnion() {
        val schema =
            """
            type Query {
                search: [SearchResult]
            }
            
            union SearchResult = Movie | Actor

            type Movie {
                title: String
            }

            type Actor {
                name: String
            }
            """.trimIndent()

        val (dataTypes, interfaces) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        assertThat(dataTypes[0].typeSpec().name()).isEqualTo("Movie")
        assertThat(dataTypes[1].typeSpec().name()).isEqualTo("Actor")
        assertThat(interfaces[0].typeSpec().name()).isEqualTo("SearchResult")
        val typeSpec = dataTypes[0]

        assertThat(
            typeSpec.typeSpec().superinterfaces()[0],
        ).isEqualTo(ClassName.get("com.netflix.graphql.dgs.codegen.tests.generated.types", "SearchResult"))
    }

    @Test
    fun generateExtendedUnion() {
        val schema =
            """
            type Query {
                search: [SearchResult]
            }
            
            union SearchResult = Movie | Actor

            type Movie {
                title: String
            }

            type Actor {
                name: String
            }
            
            type Rating {
                stars: Int
            }
            
            extend union SearchResult = Rating
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        assertThat(result.javaDataTypes[0].typeSpec().name()).isEqualTo("Movie")
        assertThat(result.javaDataTypes[1].typeSpec().name()).isEqualTo("Actor")
        assertThat(result.javaDataTypes[2].typeSpec().name()).isEqualTo("Rating")
        assertThat(result.javaInterfaces[0].typeSpec().name()).isEqualTo("SearchResult")

        assertThat(result.javaInterfaces[0].toString()).isEqualTo(
            """
                |package com.netflix.graphql.dgs.codegen.tests.generated.types;
                |
                |import com.fasterxml.jackson.annotation.JsonSubTypes;
                |import com.fasterxml.jackson.annotation.JsonTypeInfo;
                |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
                |
                |@Generated
                |@JsonTypeInfo(
                |    use = JsonTypeInfo.Id.NAME,
                |    include = JsonTypeInfo.As.PROPERTY,
                |    property = "__typename"
                |)
                |@JsonSubTypes({
                |    @JsonSubTypes.Type(value = Movie.class, name = "Movie"),
                |    @JsonSubTypes.Type(value = Actor.class, name = "Actor"),
                |    @JsonSubTypes.Type(value = Rating.class, name = "Rating")
                |})
                |public interface SearchResult {
                |}
            |
            """.trimMargin(),
        )

        assertCompilesJava(result)
    }

    @Test
    fun generateOnlyRequiredDataTypesForQuery() {
        val schema =
            """
            type Query {
                shows(showFilter: ShowFilter): [Video]
                people(personFilter: PersonFilter): [Person]
            }
            
            union Video = Show | Movie
            
            type Movie {
                title: String
                duration: Int
                related: Related
            }
            
            type Related {
                 video: Video
            }
            
            type Show {
                title: String
                tags(from: Int, to: Int, sourceType: SourceType): [ShowTag]
                isLive(countryFilter: CountryFilter): Boolean
            }
            
            enum ShouldNotInclude { YES, NO }
            
            input NotUsed {
                field: String
            }
            
            input ShowFilter {
                title: String
                showType: ShowType
                similarTo: SimilarityInput
            }
            
            input SimilarityInput {
                tags: [String]
            }
            
            enum ShowType {
                MOVIE, SERIES
            }
            
            input CountryFilter {
                countriesToExclude: [String]
            }
                 
            enum SourceType { FOO, BAR }
            
            type Person {
                name: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeQueries = setOf("shows"),
                    generateDataTypes = false,
                    writeToFiles = false,
                ),
            ).generate()

        assertThat(codeGenResult.javaDataTypes)
            .extracting("typeSpec")
            .extracting("name")
            .containsExactly("ShowFilter", "SimilarityInput", "CountryFilter")
        assertThat(codeGenResult.javaEnumTypes)
            .extracting("typeSpec")
            .extracting("name")
            .containsExactly("ShowType", "SourceType")
        assertThat(codeGenResult.clientProjections).isEmpty()

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateAllDataTypesForAllQueriesWhenSetToTrue() {
        val schema =
            """
            type Query {
                shows(showFilter: ShowFilter): [Video]
                people(personFilter: PersonFilter): [Person]
            }
            
            union Video = Show | Movie
            
            type Movie {
                title: String
                duration: Int
                related: Related
            }
            
            type Related {
                 video: Video
            }
            
            type Show {
                title: String
                isLive(countryFilter: CountryFilter): Boolean
            }
            
            enum ShouldNotInclude { YES, NO }
            
            input NotUsed {
                field: String
            }
            
            input ShowFilter {
                title: String
                showType: ShowType
                similarTo: SimilarityInput
            }
            
            input SimilarityInput {
                tags: [String]
            }
            
            enum ShowType {
                MOVIE, SERIES
            }
            
            input CountryFilter {
                countriesToExclude: [String]
            }
                 
            enum SourceType { FOO, BAR }
            
            type Person {
                name: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeQueries = setOf("shows"),
                    generateDataTypes = true,
                    writeToFiles = false,
                ),
            ).generate()

        assertThat(codeGenResult.javaDataTypes)
            .extracting(
                "typeSpec",
            ).extracting(
                "name",
            ).containsExactly("Movie", "Related", "Show", "Person", "NotUsed", "ShowFilter", "SimilarityInput", "CountryFilter")
        assertThat(codeGenResult.javaEnumTypes)
            .extracting("typeSpec")
            .extracting("name")
            .containsExactly("ShouldNotInclude", "ShowType", "SourceType")
        assertThat(codeGenResult.clientProjections).isEmpty()

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun skipCodegenOnTypes() {
        val schema =
            """
            type Person {
                name: String
            }

            type Car @skipcodegen {
                make: String
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        assertThat(dataTypes.size).isEqualTo(1)
        assertThat(dataTypes[0].typeSpec().name()).isEqualTo("Person")
    }

    @Test
    fun skipCodegenOnFields() {
        val schema =
            """
            type Person {
                name: String
                email: String @skipcodegen
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        assertThat(dataTypes[0].typeSpec().name()).isEqualTo("Person")
        assertThat(dataTypes[0].typeSpec().fieldSpecs()).extracting("name").containsExactly("name")
    }

    @Test
    fun skipCodegenOnInterfaceFields() {
        val schema =
            """
            interface Person {
                name: String
                email: String @skipcodegen
            }
            """.trimIndent()

        val (_, interfaces) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        assertThat(interfaces[0].typeSpec().name()).isEqualTo("Person")
        assertThat(interfaces[0].typeSpec().methodSpecs()).extracting("name").containsExactly("getName", "setName")
    }

    @Test
    fun generateWithCustomSubPackageName() {
        val schema =
            """
            type Person {
                firstname: String
                lastname: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(schemas = setOf(schema), packageName = BASE_PACKAGE_NAME, subPackageNameTypes = "mytypes"),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes.size).isEqualTo(1)
        val typeSpec = dataTypes[0].typeSpec()
        assertThat(typeSpec.name()).isEqualTo("Person")
        assertThat(dataTypes[0].packageName()).isEqualTo("$BASE_PACKAGE_NAME.mytypes")
        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateDataClassWithInterfaceInheritance() {
        val schema =
            """
            type Query {
                people: [Person]
            }

            interface Person {
                firstname: String!
                lastname: String
            }

            interface Employee implements Person {
                firstname: String!
                lastname: String
                company: String
            }

            type Talent implements Employee {
                firstname: String!
                lastname: String
                company: String
                imdbProfile: String
            }

            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes, interfaces) = codeGenResult

        assertThat(dataTypes.size).isEqualTo(1)
        val talent = dataTypes.single().typeSpec()
        // Check data class
        assertThat(talent.name()).isEqualTo("Talent")
        assertThat(talent.fieldSpecs().size).isEqualTo(4)
        assertThat(talent.fieldSpecs())
            .extracting("name")
            .contains("firstname", "lastname", "company", "imdbProfile")

        val annotations = talent.annotations()
        assertThat(annotations).contains(disableJsonTypeInfoAnnotation())

        assertThat(interfaces).hasSize(3)

        val person = interfaces[0]
        assertThat(person.toString()).isEqualTo(
            """
               |package com.netflix.graphql.dgs.codegen.tests.generated.types;
               |
               |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
               |import java.lang.String;
               |
               |@Generated
               |public interface Person {
               |  String getFirstname();
               |
               |  void setFirstname(String firstname);
               |
               |  String getLastname();
               |
               |  void setLastname(String lastname);
               |}
               |
            """.trimMargin(),
        )

        val employee = interfaces[1]
        assertThat(employee.toString()).isEqualTo(
            """
               |package com.netflix.graphql.dgs.codegen.tests.generated.types;
               |
               |import com.fasterxml.jackson.annotation.JsonSubTypes;
               |import com.fasterxml.jackson.annotation.JsonTypeInfo;
               |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
               |import java.lang.String;
               |
               |@Generated
               |@JsonTypeInfo(
               |    use = JsonTypeInfo.Id.NAME,
               |    include = JsonTypeInfo.As.PROPERTY,
               |    property = "__typename"
               |)
               |@JsonSubTypes(@JsonSubTypes.Type(value = Talent.class, name = "Talent"))
               |public interface Employee extends Person {
               |  String getFirstname();
               |
               |  void setFirstname(String firstname);
               |
               |  String getLastname();
               |
               |  void setLastname(String lastname);
               |
               |  String getCompany();
               |
               |  void setCompany(String company);
               |}
               |
            """.trimMargin(),
        )

        assertThat(JavaFile.builder("$BASE_PACKAGE_NAME.types", talent).build().toString()).isEqualTo(
            """
                |package com.netflix.graphql.dgs.codegen.tests.generated.types;
                |
                |import com.fasterxml.jackson.annotation.JsonTypeInfo;
                |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
                |import java.lang.Object;
                |import java.lang.Override;
                |import java.lang.String;
                |import java.util.Objects;
                |
                |@Generated
                |@JsonTypeInfo(
                |    use = JsonTypeInfo.Id.NONE
                |)
                |public class Talent implements com.netflix.graphql.dgs.codegen.tests.generated.types.Employee {
                |  private String firstname;
                |
                |  private String lastname;
                |
                |  private String company;
                |
                |  private String imdbProfile;
                |
                |  public Talent() {
                |  }
                |
                |  public Talent(String firstname, String lastname, String company, String imdbProfile) {
                |    this.firstname = firstname;
                |    this.lastname = lastname;
                |    this.company = company;
                |    this.imdbProfile = imdbProfile;
                |  }
                |
                |  public String getFirstname() {
                |    return firstname;
                |  }
                |
                |  public void setFirstname(String firstname) {
                |    this.firstname = firstname;
                |  }
                |
                |  public String getLastname() {
                |    return lastname;
                |  }
                |
                |  public void setLastname(String lastname) {
                |    this.lastname = lastname;
                |  }
                |
                |  public String getCompany() {
                |    return company;
                |  }
                |
                |  public void setCompany(String company) {
                |    this.company = company;
                |  }
                |
                |  public String getImdbProfile() {
                |    return imdbProfile;
                |  }
                |
                |  public void setImdbProfile(String imdbProfile) {
                |    this.imdbProfile = imdbProfile;
                |  }
                |
                |  @Override
                |  public String toString() {
                |    return "Talent{firstname='" + firstname + "', lastname='" + lastname + "', company='" + company + "', imdbProfile='" + imdbProfile + "'}";
                |  }
                |
                |  @Override
                |  public boolean equals(Object o) {
                |    if (this == o) return true;
                |    if (o == null || getClass() != o.getClass()) return false;
                |    Talent that = (Talent) o;
                |    return Objects.equals(firstname, that.firstname) &&
                |        Objects.equals(lastname, that.lastname) &&
                |        Objects.equals(company, that.company) &&
                |        Objects.equals(imdbProfile, that.imdbProfile);
                |  }
                |
                |  @Override
                |  public int hashCode() {
                |    return Objects.hash(firstname, lastname, company, imdbProfile);
                |  }
                |
                |  public static Builder newBuilder() {
                |    return new Builder();
                |  }
                |
                |  @Generated
                |  public static class Builder {
                |    private String firstname;
                |
                |    private String lastname;
                |
                |    private String company;
                |
                |    private String imdbProfile;
                |
                |    public Talent build() {
                |      Talent result = new Talent();
                |      result.firstname = this.firstname;
                |      result.lastname = this.lastname;
                |      result.company = this.company;
                |      result.imdbProfile = this.imdbProfile;
                |      return result;
                |    }
                |
                |    public Builder firstname(String firstname) {
                |      this.firstname = firstname;
                |      return this;
                |    }
                |
                |    public Builder lastname(String lastname) {
                |      this.lastname = lastname;
                |      return this;
                |    }
                |
                |    public Builder company(String company) {
                |      this.company = company;
                |      return this;
                |    }
                |
                |    public Builder imdbProfile(String imdbProfile) {
                |      this.imdbProfile = imdbProfile;
                |      return this;
                |    }
                |  }
                |}
                |
            """.trimMargin(),
        )

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateInterfaceThatExtendsInterfaceWithInterfaceFields() {
        val schema =
            """
            interface Person {
                name: String
                age: Int
            }

            interface Employee implements Person {
                name: String
                age: Int
                boss: Employee
                team: [Employee]
            }

            type Manager implements Employee {
                name: String
                age: Int
                boss: Manager
                team: [Contributor]
            }
            
            type Contributor implements Employee {
                name: String
                age: Int
                boss: Manager
                team: [Contributor]
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes, interfaces) = codeGenResult

        assertThat(interfaces).hasSize(3)

        val person = interfaces.find { it.typeSpec().name() == "Person" }!!
        assertThat(person.toString()).isEqualTo(
            """
            |package com.netflix.graphql.dgs.codegen.tests.generated.types;
            |
            |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
            |import java.lang.Integer;
            |import java.lang.String;
            |
            |@Generated
            |public interface Person {
            |  String getName();
            |
            |  void setName(String name);
            |
            |  Integer getAge();
            |
            |  void setAge(Integer age);
            |}
            |
            """.trimMargin(),
        )

        val employee = interfaces.find { it.typeSpec().name() == "Employee" }!!
        assertThat(employee.toString()).isEqualTo(
            """
            |package com.netflix.graphql.dgs.codegen.tests.generated.types;
            |
            |import com.fasterxml.jackson.annotation.JsonSubTypes;
            |import com.fasterxml.jackson.annotation.JsonTypeInfo;
            |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
            |import java.lang.Integer;
            |import java.lang.String;
            |
            |@Generated
            |@JsonTypeInfo(
            |    use = JsonTypeInfo.Id.NAME,
            |    include = JsonTypeInfo.As.PROPERTY,
            |    property = "__typename"
            |)
            |@JsonSubTypes({
            |    @JsonSubTypes.Type(value = Manager.class, name = "Manager"),
            |    @JsonSubTypes.Type(value = Contributor.class, name = "Contributor")
            |})
            |public interface Employee extends Person {
            |  String getName();
            |
            |  void setName(String name);
            |
            |  Integer getAge();
            |
            |  void setAge(Integer age);
            |
            |  Employee getBoss();
            |}
            |
            """.trimMargin(),
        )

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateInterfaceSettersForInterfaceInheritance() {
        val schema =
            """
            interface Person {
                name: String
                age: Int
                parents: [Person]!
                friend: Person
            }

            interface Employee implements Person {
                name: String
                age: Int
                parents: [Person]!
                friend: Person
            }

            type Manager implements Employee {
                name: String
                age: Int
                parents: [Person]!
                friend: Person
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateInterfaceMethodsForInterfaceFields = true,
                ),
            ).generate()
        val (dataTypes, interfaces) = codeGenResult

        assertThat(interfaces).hasSize(3)

        val person = interfaces.find { it.typeSpec().name() == "Person" }!!
        assertThat(person.toString()).isEqualTo(
            """
            |package com.netflix.graphql.dgs.codegen.tests.generated.types;
            |
            |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
            |import java.lang.Integer;
            |import java.lang.String;
            |import java.util.List;
            |
            |@Generated
            |public interface Person {
            |  String getName();
            |
            |  void setName(String name);
            |
            |  Integer getAge();
            |
            |  void setAge(Integer age);
            |
            |  List<Person> getParents();
            |
            |  void setParents(List<Person> parents);
            |
            |  Person getFriend();
            |
            |  void setFriend(Person friend);
            |}
            |
            """.trimMargin(),
        )

        val employee = interfaces.find { it.typeSpec().name() == "Employee" }!!
        assertThat(employee.toString()).isEqualTo(
            """
            |package com.netflix.graphql.dgs.codegen.tests.generated.types;
            |
            |import com.fasterxml.jackson.annotation.JsonSubTypes;
            |import com.fasterxml.jackson.annotation.JsonTypeInfo;
            |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
            |import java.lang.Integer;
            |import java.lang.String;
            |import java.util.List;
            |
            |@Generated
            |@JsonTypeInfo(
            |    use = JsonTypeInfo.Id.NAME,
            |    include = JsonTypeInfo.As.PROPERTY,
            |    property = "__typename"
            |)
            |@JsonSubTypes(@JsonSubTypes.Type(value = Manager.class, name = "Manager"))
            |public interface Employee extends Person {
            |  String getName();
            |
            |  void setName(String name);
            |
            |  Integer getAge();
            |
            |  void setAge(Integer age);
            |
            |  List<Person> getParents();
            |
            |  void setParents(List<Person> parents);
            |
            |  Person getFriend();
            |
            |  void setFriend(Person friend);
            |}
            |
            """.trimMargin(),
        )

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateInterfacesWithoutSetters() {
        val schema =
            """
            type Query {
                people: [Person]
            }

            interface Person {
                firstname: String!
                lastname: String
            }

            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateInterfaceSetters = false,
                ),
            ).generate()
        val (dataTypes, interfaces) = codeGenResult

        assertThat(interfaces).hasSize(2)

        val person = interfaces.find { it.typeSpec().name() == "Person" }
        assertThat(person.toString()).isEqualTo(
            """
               |package com.netflix.graphql.dgs.codegen.tests.generated.types;
               |
               |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
               |import java.lang.String;
               |
               |@Generated
               |public interface Person {
               |  String getFirstname();
               |
               |  String getLastname();
               |}
               |
            """.trimMargin(),
        )
        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateConstantsWithExtendedInterface() {
        val schema =
            """
            type Query {
                people: [Person]
            }

            interface Person {
                firstname: String!
                lastname: String
            }

            extend interface Person {
                age: Int
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()

        assertThat(result.javaInterfaces).hasSize(2)
        val person = result.javaInterfaces.single { it.typeSpec().name() == "Person" }
        assertThat(person.typeSpec().methodSpecs()).hasSize(6)
        assertThat(person.typeSpec().methodSpecs())
            .extracting("name")
            .containsExactly("getFirstname", "setFirstname", "getLastname", "setLastname", "getAge", "setAge")
    }

    @Test
    fun generateWithJavaTypeDirective() {
        val schema =
            """
            type Query {
                movieCountry(movieId: MovieID): MovieCountry
            }
            
            type MovieCountry {
              country: String
              movieId: MovieID
            }
            scalar MovieID @javaType(name : "java.lang.String")
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(schemas = setOf(schema), packageName = BASE_PACKAGE_NAME, generateClientApi = true, typeMapping = mapOf()),
            ).generate()
        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateObjectTypeInterfaceShouldNotRedeclareFields() {
        val schema =
            """
            interface Fruit {
              seeds: [Seed]
            }

            type Apple implements Fruit {
              seeds: [Seed]
              truth: Boolean!
            }

            type Seed {
              shape: String
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateInterfaces = true,
                    generateIsGetterForPrimitiveBooleanFields = true,
                ),
            ).generate()

        val interfaces = result.javaInterfaces
        val dataTypes = result.javaDataTypes

        val iapple = interfaces[0]
        assertThat(iapple.typeSpec().name()).isEqualTo("IApple")
        assertThat(iapple.typeSpec().fieldSpecs()).isEmpty()

        assertCompilesJava(result)
    }

    @Test
    fun generatedInterfacesShouldShouldHaveCorrectJsonTypeAnnotations() {
        val schema =
            """
            interface Fruit {
              seeds: [Seed]
            }

            type Apple implements Fruit {
              seeds: [Seed]
              truth: Boolean!
            }

            type Seed {
              shape: String
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateInterfaces = true,
                    generateIsGetterForPrimitiveBooleanFields = true,
                ),
            ).generate()

        val interfaces = result.javaInterfaces
        val dataTypes = result.javaDataTypes

        val iFruit = interfaces[2]
        val jsonTypeInfo =
            iFruit.typeSpec().annotations().single {
                (it.type() as ClassName).canonicalName() == "com.fasterxml.jackson.annotation.JsonTypeInfo"
            }
        assertThat(jsonTypeInfo.toString()).isEqualTo(
            "@com.fasterxml.jackson.annotation.JsonTypeInfo(use = com.fasterxml.jackson.annotation.JsonTypeInfo.Id.NAME, include = com.fasterxml.jackson.annotation.JsonTypeInfo.As.PROPERTY, property = \"__typename\")",
        )
        val jsonSubTypes =
            iFruit.typeSpec().annotations().single {
                (it.type() as ClassName).canonicalName() == "com.fasterxml.jackson.annotation.JsonSubTypes"
            }
        assertThat(jsonSubTypes.toString()).isEqualTo(
            "@com.fasterxml.jackson.annotation.JsonSubTypes(@com.fasterxml.jackson.annotation.JsonSubTypes.Type(value = com.netflix.graphql.dgs.codegen.tests.generated.types.Apple.class, name = \"Apple\"))",
        )
        assertCompilesJava(result)
    }

    @Test
    fun generateObjectTypeInterfaceWithPrimitiveBooleanShouldUseIsGetter() {
        val schema =
            """
            interface Truthy {
              truth: Boolean!
            }

            type Truth implements Truthy {
              truth: Boolean!
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateInterfaces = true,
                    generateIsGetterForPrimitiveBooleanFields = true,
                ),
            ).generate()

        val interfaces = result.javaInterfaces
        val dataTypes = result.javaDataTypes

        val itruth = interfaces[0]
        assertThat(itruth.typeSpec().name()).isEqualTo("ITruth")
        assertThat(itruth.typeSpec().fieldSpecs()).isEmpty()

        val itruthy = interfaces[1]
        assertThat(itruthy.typeSpec().name()).isEqualTo("Truthy")
        assertThat(itruthy.typeSpec().fieldSpecs()).isEmpty()
        assertThat(itruthy.typeSpec().methodSpecs()[0].name()).isEqualTo("isTruth")

        assertCompilesJava(result)
    }

    @Test
    fun generateInterfaceGettersWithoutSetters() {
        val schema =
            """
            interface Pet {
              name: String
              parent: Pet
            }
            
            type Dog implements Pet {
              name: String
              parent: Dog
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateInterfaceSetters = false,
                ),
            ).generate()
        val (dataTypes, interfaces) = codeGenResult

        assertThat(interfaces).hasSize(2)
        val petInterface = interfaces.find { it.typeSpec().name() == "Pet" }

        assertThat(petInterface.toString()).isEqualTo(
            """
                |package com.netflix.graphql.dgs.codegen.tests.generated.types;
                |
                |import com.fasterxml.jackson.annotation.JsonSubTypes;
                |import com.fasterxml.jackson.annotation.JsonTypeInfo;
                |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
                |import java.lang.String;
                |
                |@Generated
                |@JsonTypeInfo(
                |    use = JsonTypeInfo.Id.NAME,
                |    include = JsonTypeInfo.As.PROPERTY,
                |    property = "__typename"
                |)
                |@JsonSubTypes(@JsonSubTypes.Type(value = Dog.class, name = "Dog"))
                |public interface Pet {
                |  String getName();

                |  Pet getParent();
                |}
            |
            """.trimMargin(),
            assertCompilesJava(codeGenResult),
        )
    }

    @Test
    fun generateInterfaceMethodsForInterfaceFields() {
        val schema =
            """
            interface Fruit {
              seeds: [Seed]
            }
            
            interface FruitCategory {
                color: String
                fruit: Fruit
            }

            type Apple implements Fruit {
              seeds: [Seed]
            }

            type Seed {
              shape: String
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateInterfaceMethodsForInterfaceFields = true,
                ),
            ).generate()

        val interfaces = result.javaInterfaces
        val dataTypes = result.javaDataTypes

        val fruit = interfaces[0]
        assertThat(fruit.typeSpec().name()).isEqualTo("Fruit")
        assertThat(fruit.typeSpec().fieldSpecs()).isEmpty()
        assertThat(fruit.typeSpec().methodSpecs().size).isEqualTo(2)
        assertThat(fruit.typeSpec().methodSpecs()[0].name()).isEqualTo("getSeeds")
        assertThat(fruit.typeSpec().methodSpecs()[1].name()).isEqualTo("setSeeds")

        val category = interfaces[1]
        assertThat(category.typeSpec().name()).isEqualTo("FruitCategory")
        assertThat(category.typeSpec().fieldSpecs()).isEmpty()
        assertThat(category.typeSpec().methodSpecs().size).isEqualTo(4)
        assertThat(category.typeSpec().methodSpecs()[0].name()).isEqualTo("getColor")
        assertThat(category.typeSpec().methodSpecs()[1].name()).isEqualTo("setColor")
        assertThat(category.typeSpec().methodSpecs()[2].name()).isEqualTo("getFruit")
        assertThat(category.typeSpec().methodSpecs()[3].name()).isEqualTo("setFruit")

        assertCompilesJava(result)
    }

    @Test
    fun generateInterfacesWithMethodsForInterfaceFields() {
        val schema =
            """
            interface Fruit {
              seeds: [Seed]
            }
            
            interface FruitCategory {
                color: String
                fruit: Fruit
            }

            type Apple implements Fruit {
              seeds: [Seed]
            }

            type Seed {
              shape: String
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateInterfaceMethodsForInterfaceFields = true,
                    generateInterfaces = true,
                ),
            ).generate()

        val interfaces = result.javaInterfaces
        val dataTypes = result.javaDataTypes

        val iapple = interfaces[0]
        assertThat(iapple.typeSpec().name()).isEqualTo("IApple")

        val iseed = interfaces[1]
        assertThat(iseed.typeSpec().name()).isEqualTo("ISeed")
        assertThat(iseed.typeSpec().fieldSpecs()).isEmpty()
        assertThat(iseed.typeSpec().methodSpecs().size).isEqualTo(1)
        assertThat(iseed.typeSpec().methodSpecs()[0].name()).isEqualTo("getShape")

        val fruit = interfaces[2]
        assertThat(fruit.typeSpec().name()).isEqualTo("Fruit")
        assertThat(fruit.typeSpec().fieldSpecs()).isEmpty()
        assertThat(fruit.typeSpec().methodSpecs().size).isEqualTo(2)
        assertThat(fruit.typeSpec().methodSpecs()[0].name()).isEqualTo("getSeeds")
        val parameterizedTypeName = fruit.typeSpec().methodSpecs()[0].returnType() as ParameterizedTypeName
        val wildcardTypeName = parameterizedTypeName.typeArguments()[0] as WildcardTypeName
        assertThat(wildcardTypeName.upperBounds()[0]).extracting("simpleName").isEqualTo("ISeed")
        assertThat(fruit.typeSpec().methodSpecs()[1].name()).isEqualTo("setSeeds")

        val category = interfaces[3]
        assertThat(category.typeSpec().name()).isEqualTo("FruitCategory")
        assertThat(category.typeSpec().fieldSpecs()).isEmpty()
        assertThat(category.typeSpec().methodSpecs().size).isEqualTo(4)
        assertThat(category.typeSpec().methodSpecs()[0].name()).isEqualTo("getColor")
        assertThat(category.typeSpec().methodSpecs()[1].name()).isEqualTo("setColor")
        assertThat(category.typeSpec().methodSpecs()[2].name()).isEqualTo("getFruit")
        assertThat(category.typeSpec().methodSpecs()[3].name()).isEqualTo("setFruit")

        assertCompilesJava(result)
    }

    @Test
    fun generateInterfaceMethodsForInterfaceFieldsGeneratesListMethods() {
        // implementing class schemas contain fields that are lists of interfaces
        val schema =
            """
            |interface Pet {
            |   name: String
            |   friends: [Pet]
            |}
            |
            |type Dog implements Pet {
            |   name: String
            |   friends: [Pet]
            |}
            | 
            |type Bird implements Pet {
            |   name: String
            |   friends: [Pet]
            |}
            """.trimMargin()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateInterfaceMethodsForInterfaceFields = true,
                ),
            ).generate()
        val (dataTypes, interfaces) = codeGenResult

        assertThat(interfaces[0].toString()).isEqualTo(
            """
                |package com.netflix.graphql.dgs.codegen.tests.generated.types;
                |
                |import com.fasterxml.jackson.annotation.JsonSubTypes;
                |import com.fasterxml.jackson.annotation.JsonTypeInfo;
                |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
                |import java.lang.String;
                |import java.util.List;
                |
                |@Generated
                |@JsonTypeInfo(
                |    use = JsonTypeInfo.Id.NAME,
                |    include = JsonTypeInfo.As.PROPERTY,
                |    property = "__typename"
                |)
                |@JsonSubTypes({
                |    @JsonSubTypes.Type(value = Dog.class, name = "Dog"),
                |    @JsonSubTypes.Type(value = Bird.class, name = "Bird")
                |})
                |public interface Pet {
                |  String getName();
                |
                |  void setName(String name);
                |
                |  List<Pet> getFriends();
                |
                |  void setFriends(List<Pet> friends);
                |}
            |
            """.trimMargin(),
        )

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateInterfaceMethodsForInterfaceFieldsAndNoInterfaceSetters() {
        val schema =
            """
            interface Person {
                name: String
                age: Int
                parents: [Person]!
                friend: Person
            }

            interface Employee implements Person {
                name: String
                age: Int
                parents: [Person]!
                friend: Person
            }

            type Manager implements Employee {
                name: String
                age: Int
                parents: [Person]!
                friend: Person
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateInterfaceMethodsForInterfaceFields = true,
                    generateInterfaceSetters = false,
                ),
            ).generate()
        val (dataTypes, interfaces) = codeGenResult

        assertThat(interfaces).hasSize(3)

        val person = interfaces.find { it.typeSpec().name() == "Person" }!!
        assertThat(person.toString()).isEqualTo(
            """
            |package com.netflix.graphql.dgs.codegen.tests.generated.types;
            |
            |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
            |import java.lang.Integer;
            |import java.lang.String;
            |import java.util.List;
            |
            |@Generated
            |public interface Person {
            |  String getName();
            |
            |  Integer getAge();
            |
            |  List<Person> getParents();
            |
            |  Person getFriend();
            |}
            |
            """.trimMargin(),
        )

        val employee = interfaces.find { it.typeSpec().name() == "Employee" }!!
        assertThat(employee.toString()).isEqualTo(
            """
            |package com.netflix.graphql.dgs.codegen.tests.generated.types;
            |
            |import com.fasterxml.jackson.annotation.JsonSubTypes;
            |import com.fasterxml.jackson.annotation.JsonTypeInfo;
            |import com.netflix.graphql.dgs.codegen.tests.generated.Generated;
            |import java.lang.Integer;
            |import java.lang.String;
            |import java.util.List;
            |
            |@Generated
            |@JsonTypeInfo(
            |    use = JsonTypeInfo.Id.NAME,
            |    include = JsonTypeInfo.As.PROPERTY,
            |    property = "__typename"
            |)
            |@JsonSubTypes(@JsonSubTypes.Type(value = Manager.class, name = "Manager"))
            |public interface Employee extends Person {
            |  String getName();
            |
            |  Integer getAge();
            |
            |  List<Person> getParents();
            |
            |  Person getFriend();
            |}
            |
            """.trimMargin(),
        )

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateObjectTypeInterfaceWithInterfaceInheritance() {
        val schema =
            """
            
            interface Fruit {
                name: String
            }
            
            type Apple implements Fruit {
                name: String
            }
            
            type Basket {
                fruit: Fruit
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateInterfaces = true,
                ),
            ).generate()

        val interfaces = result.javaInterfaces
        val dataTypes = result.javaDataTypes

        val iapple = interfaces[0]
        assertThat(iapple.typeSpec().name()).isEqualTo("IApple")
        assertThat(iapple.typeSpec().superinterfaces().size).isEqualTo(1)
        assertThat((iapple.typeSpec().superinterfaces()[0] as ClassName).simpleName()).isEqualTo("Fruit")
        assertThat(iapple.typeSpec().methodSpecs()).isEmpty()

        val ibasket = interfaces[1]
        assertThat(ibasket.typeSpec().name()).isEqualTo("IBasket")
        assertThat((ibasket.typeSpec().methodSpecs()[0].returnType() as ClassName).simpleName()).isEqualTo("Fruit")
        assertThat(ibasket.typeSpec().methodSpecs()).extracting("name").containsExactly("getFruit")

        val fruit = interfaces[2]
        assertThat(fruit.typeSpec().name()).isEqualTo("Fruit")
        assertThat(fruit.typeSpec().methodSpecs()).extracting("name").containsExactly("getName", "setName")

        val apple = dataTypes[0]
        assertThat(apple.typeSpec().name()).isEqualTo("Apple")
        assertThat(apple.typeSpec().superinterfaces().size).isEqualTo(2)
        assertThat(apple.typeSpec().methodSpecs()).extracting("name").contains("getName")

        val basket = dataTypes[1]
        assertThat(basket.typeSpec().name()).isEqualTo("Basket")
        assertThat((basket.typeSpec().methodSpecs()[0].returnType() as ClassName).simpleName()).isEqualTo("Fruit")
        assertThat(basket.typeSpec().methodSpecs()).extracting("name").contains("getFruit")

        assertCompilesJava(result)
    }

    @Test
    fun generateInterfaceWithInterfaceInheritance() {
        val schema =
            """
            type Query {
                fruits: [Fruit]
            }
            
            type Seed {
                name: String
            }

            interface Fruit {
              seeds: [Seed]
            }
            
            interface StoneFruit implements Fruit {
              seeds: [Seed]
              fuzzy: Boolean
            }

            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes, interfaces) = codeGenResult

        assertThat(dataTypes).hasSize(1)
        assertThat(interfaces).hasSize(3)

        assertThat(interfaces[1].typeSpec().superinterfaces()).hasSize(1)
        assertThat((interfaces[1].typeSpec().superinterfaces()[0] as ClassName).simpleName()).isEqualTo("Fruit")

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateObjectTypeInterfaceWithInterface() {
        val schema =
            """
            type Team {
                name: String
            }

            type Player {
                name: String
            }

            interface Standing {
                position: Int!
                team: Team!
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateInterfaces = true,
                ),
            ).generate()

        val interfaces = result.javaInterfaces
        val dataTypes = result.javaDataTypes

        assertThat(interfaces).hasSize(4)

        val team = interfaces[0]
        assertThat(team.typeSpec().name()).isEqualTo("ITeam")
        assertThat(team.typeSpec().methodSpecs()).extracting("name").containsExactly("getName")
        assertThat(team.typeSpec().methodSpecs()[0].returnType()).extracting("simpleName").isEqualTo("String")

        val player = interfaces[1]
        assertThat(player.typeSpec().name()).isEqualTo("IPlayer")
        assertThat(player.typeSpec().methodSpecs()).extracting("name").containsExactly("getName")
        assertThat(player.typeSpec().methodSpecs()[0].returnType()).extracting("simpleName").isEqualTo("String")

        val standing = interfaces[2]
        assertThat(standing.typeSpec().name()).isEqualTo("Standing")
        assertThat(standing.typeSpec().methodSpecs()).extracting("name").containsExactly("getPosition", "setPosition", "getTeam", "setTeam")
        assertThat(
            standing
                .typeSpec()
                .methodSpecs()[0]
                .returnType()
                .toString(),
        ).contains("int")
        assertThat(standing.typeSpec().methodSpecs()[2].returnType()).extracting("simpleName").isEqualTo("ITeam")

        assertCompilesJava(result)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true])
    fun generateObjectTypeInterface(trackInputFieldSet: Boolean) {
        val schema =
            """
            type Query {
                movie(id: ID): Movie
                movies(filter: MovieFilter): MoviePage
            }

            input MovieFilter {
                title: String
                genre: Genre
                language: Language
                tags: [String]
            }

            type Movie {
                id: ID
                title: String
                genre: Genre
                language: Language
                tags: [String]
            }

            type MoviePage {
                items: [Movie]
            }

            type Genre {
                name: String
            }
            
            type Rating {
                name: String
            }
            
            enum Language {
                ENGLISH
            }
            
            extend input MovieFilter {
                rating: Rating
            }
            
            extend type Movie {
                rating: Rating
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateInterfaces = true,
                    trackInputFieldSet = trackInputFieldSet,
                ),
            ).generate()

        val interfaces = result.javaInterfaces
        val dataTypes = result.javaDataTypes

        assertThat(interfaces).hasSize(5) // IMovie, IMoviePage, IGenre, IRating, Generated
        assertThat(dataTypes).hasSize(5) // Movie, MoviePage, Genre, Rating, MovieFilter

        val iMovie = interfaces[0]
        assertThat(iMovie.typeSpec().name()).isEqualTo("IMovie")
        assertThat(
            iMovie.typeSpec().methodSpecs(),
        ).extracting("name").containsExactly("getId", "getTitle", "getGenre", "getLanguage", "getTags", "getRating")
        assertThat(iMovie.typeSpec().methodSpecs()[0].returnType()).extracting("simpleName").isEqualTo("String")
        assertThat(iMovie.typeSpec().methodSpecs()[1].returnType()).extracting("simpleName").isEqualTo("String")
        assertThat(iMovie.typeSpec().methodSpecs()[2].returnType()).extracting("simpleName").isEqualTo("IGenre")
        assertThat(iMovie.typeSpec().methodSpecs()[3].returnType()).extracting("simpleName").isEqualTo("Language")
        var parameterizedTypeName = iMovie.typeSpec().methodSpecs()[4].returnType() as ParameterizedTypeName
        assertThat(parameterizedTypeName.rawType()).extracting("simpleName").isEqualTo("List")
        assertThat(parameterizedTypeName.typeArguments()[0]).extracting("simpleName").isEqualTo("String")
        assertThat(iMovie.typeSpec().methodSpecs()[5].returnType()).extracting("simpleName").isEqualTo("IRating")

        val iMoviePage = interfaces[1]
        assertThat(iMoviePage.typeSpec().name()).isEqualTo("IMoviePage")
        assertThat(iMoviePage.typeSpec().methodSpecs()).extracting("name").containsExactly("getItems")
        parameterizedTypeName = iMoviePage.typeSpec().methodSpecs()[0].returnType() as ParameterizedTypeName
        assertThat(parameterizedTypeName.rawType()).extracting("simpleName").isEqualTo("List")
        val wildcardTypeName = parameterizedTypeName.typeArguments()[0] as WildcardTypeName
        assertThat(wildcardTypeName.upperBounds()[0]).extracting("simpleName").isEqualTo("IMovie")

        val iGenre = interfaces[2]
        assertThat(iGenre.typeSpec().name()).isEqualTo("IGenre")
        assertThat(iGenre.typeSpec().methodSpecs()).extracting("name").containsExactly("getName")

        val iRating = interfaces[3]
        assertThat(iRating.typeSpec().name()).isEqualTo("IRating")
        assertThat(iRating.typeSpec().methodSpecs()).extracting("name").containsExactly("getName")

        val movie = dataTypes[0]
        assertThat(movie.typeSpec().name()).isEqualTo("Movie")
        assertThat(movie.typeSpec().superinterfaces()).extracting("simpleName").containsExactly("IMovie")
        assertThat(movie.typeSpec().fieldSpecs()).extracting("name").containsExactly("id", "title", "genre", "language", "tags", "rating")
        assertThat(movie.typeSpec().fieldSpecs()[0].type()).extracting("simpleName").isEqualTo("String")
        assertThat(movie.typeSpec().fieldSpecs()[1].type()).extracting("simpleName").isEqualTo("String")
        assertThat(movie.typeSpec().fieldSpecs()[2].type()).extracting("simpleName").isEqualTo("IGenre")
        assertThat(movie.typeSpec().fieldSpecs()[3].type()).extracting("simpleName").isEqualTo("Language")
        parameterizedTypeName = movie.typeSpec().fieldSpecs()[4].type() as ParameterizedTypeName
        assertThat(parameterizedTypeName.rawType()).extracting("simpleName").isEqualTo("List")
        assertThat(parameterizedTypeName.typeArguments()[0]).extracting("simpleName").isEqualTo("String")
        assertThat(movie.typeSpec().fieldSpecs()[5].type()).extracting("simpleName").isEqualTo("IRating")

        val moviePage = dataTypes[1]
        assertThat(moviePage.typeSpec().name()).isEqualTo("MoviePage")
        assertThat(moviePage.typeSpec().superinterfaces()).extracting("simpleName").containsExactly("IMoviePage")
        assertThat(moviePage.typeSpec().fieldSpecs()).extracting("name").containsExactly("items")
        parameterizedTypeName = moviePage.typeSpec().fieldSpecs()[0].type() as ParameterizedTypeName
        assertThat(parameterizedTypeName.rawType()).extracting("simpleName").isEqualTo("List")
        val movieTypeName = parameterizedTypeName.typeArguments()[0] as WildcardTypeName
        assertThat(movieTypeName.upperBounds()[0]).extracting("simpleName").isEqualTo("IMovie")

        val genre = dataTypes[2]
        assertThat(genre.typeSpec().name()).isEqualTo("Genre")
        assertThat(genre.typeSpec().superinterfaces()).extracting("simpleName").containsExactly("IGenre")
        assertThat(genre.typeSpec().fieldSpecs()).extracting("name").containsExactly("name")

        val rating = dataTypes[3]
        assertThat(rating.typeSpec().name()).isEqualTo("Rating")
        assertThat(rating.typeSpec().superinterfaces()).extracting("simpleName").containsExactly("IRating")
        assertThat(rating.typeSpec().fieldSpecs()).extracting("name").containsExactly("name")

        val movieFilter = dataTypes[4]
        assertThat(movieFilter.typeSpec().name()).isEqualTo("MovieFilter")
        assertThat(movieFilter.typeSpec().superinterfaces().size).isEqualTo(0)
        assertThat(movieFilter.typeSpec().fieldSpecs()).extracting("name").containsExactly("title", "genre", "language", "tags", "rating")

        if (trackInputFieldSet) {
            assertThat(
                (movieFilter.typeSpec().fieldSpecs()[0].type() as ParameterizedTypeName).typeArguments()[0],
            ).extracting("simpleName").isEqualTo("String")
            assertThat(
                (movieFilter.typeSpec().fieldSpecs()[1].type() as ParameterizedTypeName).typeArguments()[0],
            ).extracting("simpleName").isEqualTo("Genre")
            assertThat(
                (movieFilter.typeSpec().fieldSpecs()[2].type() as ParameterizedTypeName).typeArguments()[0],
            ).extracting("simpleName").isEqualTo("Language")
            parameterizedTypeName =
                (movieFilter.typeSpec().fieldSpecs()[3].type() as ParameterizedTypeName).typeArguments()[0] as ParameterizedTypeName
            assertThat(parameterizedTypeName.rawType()).extracting("simpleName").isEqualTo("List")
            assertThat(parameterizedTypeName.typeArguments()[0]).extracting("simpleName").isEqualTo("String")
            assertThat(movieFilter.typeSpec().fieldSpecs()[4].type()).extracting("simpleName").isEqualTo("Rating")
        } else {
            assertThat(movieFilter.typeSpec().fieldSpecs()[0].type()).extracting("simpleName").isEqualTo("String")
            assertThat(movieFilter.typeSpec().fieldSpecs()[1].type()).extracting("simpleName").isEqualTo("Genre")
            assertThat(movieFilter.typeSpec().fieldSpecs()[2].type()).extracting("simpleName").isEqualTo("Language")
            parameterizedTypeName = movieFilter.typeSpec().fieldSpecs()[3].type() as ParameterizedTypeName
            assertThat(parameterizedTypeName.rawType()).extracting("simpleName").isEqualTo("List")
            assertThat(parameterizedTypeName.typeArguments()[0]).extracting("simpleName").isEqualTo("String")
            assertThat(movieFilter.typeSpec().fieldSpecs()[4].type()).extracting("simpleName").isEqualTo("Rating")
        }

        assertCompilesJava(result)
    }

    @Test
    fun generateObjectTypeInterfaceWithoutDataTypes() {
        val schema =
            """
            type Query {
                movie(id: ID): Movie
                movies(filter: MovieFilter): MoviePage
            }

            input MovieFilter {
                title: String
                genre: Genre
                language: Language
                tags: [String]
            }

            type Movie {
                id: ID
                title: String
                genre: Genre
                language: Language
                tags: [String]
            }

            type MoviePage {
                items: [Movie]
            }
            
            interface Genre {
                name: String
            }

            type ActionGenre implements Genre {
                name: String
                heroes: Int
            }
            
            type ComedyGenre implements Genre {
                name: String
                jokes: Int
            }
            
            type Rating {
                name: String
            }
            
            enum Language {
                ENGLISH
            }
            
            extend input MovieFilter {
                rating: Rating
            }
            
            extend type Movie {
                rating: Rating
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateInterfaces = true,
                    generateDataTypes = false,
                ),
            ).generate()

        val interfaces = result.javaInterfaces
        val dataTypes = result.javaDataTypes

        assertThat(interfaces).hasSize(7) // IMovie, IMoviePage, IGenre, IActionGenre, IComedyGenre, IRating, Generated
        assertThat(dataTypes).hasSize(0)

        val iMovie = interfaces[0]
        assertThat(iMovie.typeSpec().name()).isEqualTo("IMovie")
        assertThat(
            iMovie.typeSpec().methodSpecs(),
        ).extracting("name").containsExactly("getId", "getTitle", "getGenre", "getLanguage", "getTags", "getRating")
        assertThat(iMovie.typeSpec().methodSpecs()[0].returnType()).extracting("simpleName").isEqualTo("String")
        assertThat(iMovie.typeSpec().methodSpecs()[1].returnType()).extracting("simpleName").isEqualTo("String")
        assertThat(iMovie.typeSpec().methodSpecs()[2].returnType()).extracting("simpleName").isEqualTo("Genre")
        assertThat(iMovie.typeSpec().methodSpecs()[3].returnType()).extracting("simpleName").isEqualTo("Language")
        var parameterizedTypeName = iMovie.typeSpec().methodSpecs()[4].returnType() as ParameterizedTypeName
        assertThat(parameterizedTypeName.rawType()).extracting("simpleName").isEqualTo("List")
        assertThat(parameterizedTypeName.typeArguments()[0]).extracting("simpleName").isEqualTo("String")
        assertThat(iMovie.typeSpec().methodSpecs()[5].returnType()).extracting("simpleName").isEqualTo("IRating")

        val iMoviePage = interfaces[1]
        assertThat(iMoviePage.typeSpec().name()).isEqualTo("IMoviePage")
        assertThat(iMoviePage.typeSpec().methodSpecs()).extracting("name").containsExactly("getItems")
        parameterizedTypeName = iMoviePage.typeSpec().methodSpecs()[0].returnType() as ParameterizedTypeName
        assertThat(parameterizedTypeName.rawType()).extracting("simpleName").isEqualTo("List")
        val wildcardTypeName = parameterizedTypeName.typeArguments()[0] as WildcardTypeName
        assertThat(wildcardTypeName.upperBounds()[0]).extracting("simpleName").isEqualTo("IMovie")

        val iActionGenre = interfaces[2]
        assertThat(iActionGenre.typeSpec().name()).isEqualTo("IActionGenre")
        assertThat(iActionGenre.typeSpec().methodSpecs()).extracting("name").containsExactly("getHeroes")

        val iComedyGenre = interfaces[3]
        assertThat(iComedyGenre.typeSpec().name()).isEqualTo("IComedyGenre")
        assertThat(iComedyGenre.typeSpec().methodSpecs()).extracting("name").containsExactly("getJokes")

        val iRating = interfaces[4]
        assertThat(iRating.typeSpec().name()).isEqualTo("IRating")
        assertThat(iRating.typeSpec().methodSpecs()).extracting("name").containsExactly("getName")

        val iGenre = interfaces[5]
        assertThat(iGenre.typeSpec().name()).isEqualTo("Genre")
        assertThat(iGenre.typeSpec().methodSpecs()).extracting("name").containsExactly("getName", "setName")

        assertCompilesJava(result)
    }

    @Test
    fun generateInterfacesSupportingUnionTypes() {
        val schema =
            """
            type Query {
                search(text: String!): SearchResultPage
            }

            interface Character {
                id: ID!
                name: String!
            }
            
            type Human implements Character {
                id: ID!
                name: String!
                totalCredits: Int
            }

            type Droid implements Character {
                id: ID!
                name: String!
                primaryFunction: String
            }

            union SearchResult = Human | Droid
            
            type SearchResultPage {
                items: [SearchResult]
            }
            
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateInterfaces = true,
                ),
            ).generate()

        val interfaces = result.javaInterfaces
        val dataTypes = result.javaDataTypes

        assertThat(interfaces).hasSize(6) // IHuman, IDroid, ISearchResultPage, SearchResult, Character, Generated
        assertThat(dataTypes).hasSize(3) // Human, Droid, SearchResultPage

        assertThat(interfaces[0].typeSpec().name()).isEqualTo("IHuman")
        assertThat(interfaces[1].typeSpec().name()).isEqualTo("IDroid")

        val iSearchResultPage = interfaces[2]
        assertThat(iSearchResultPage.typeSpec().name()).isEqualTo("ISearchResultPage")
        assertThat(iSearchResultPage.typeSpec().methodSpecs()).extracting("name").containsExactly("getItems")
        var parameterizedTypeName = iSearchResultPage.typeSpec().methodSpecs()[0].returnType() as ParameterizedTypeName
        assertThat(parameterizedTypeName.rawType()).extracting("simpleName").isEqualTo("List")
        assertThat(parameterizedTypeName.typeArguments()[0]).extracting("simpleName").isEqualTo("SearchResult")

        assertThat(interfaces[3].typeSpec().name()).isEqualTo("SearchResult")
        assertThat(interfaces[4].typeSpec().name()).isEqualTo("Character")

        assertThat(dataTypes[0].typeSpec().name()).isEqualTo("Human")
        assertThat(
            dataTypes[0].typeSpec().superinterfaces(),
        ).extracting(
            "simpleName",
        ).containsExactly("SearchResult", "IHuman", "com.netflix.graphql.dgs.codegen.tests.generated.types.Character")
        assertThat(dataTypes[1].typeSpec().name()).isEqualTo("Droid")
        assertThat(
            dataTypes[1].typeSpec().superinterfaces(),
        ).extracting(
            "simpleName",
        ).containsExactly("SearchResult", "IDroid", "com.netflix.graphql.dgs.codegen.tests.generated.types.Character")

        val searchResultPage = dataTypes[2]
        assertThat(searchResultPage.typeSpec().name()).isEqualTo("SearchResultPage")
        assertThat(searchResultPage.typeSpec().superinterfaces()).extracting("simpleName").containsExactly("ISearchResultPage")
        assertThat(searchResultPage.typeSpec().fieldSpecs()).extracting("name").containsExactly("items")

        parameterizedTypeName = searchResultPage.typeSpec().fieldSpecs()[0].type() as ParameterizedTypeName
        assertThat(parameterizedTypeName.rawType()).extracting("simpleName").isEqualTo("List")
        assertThat(parameterizedTypeName.typeArguments()[0]).extracting("simpleName").isEqualTo("SearchResult")

        assertCompilesJava(result)
    }

    @Test
    fun generateClassJavaDoc() {
        val schema =
            """
            type Query {
                search(movieFilter: MovieFilter!): Movie
            }

            ""${'"'}
            Movies are fun to watch.
            They also work well as examples in GraphQL.
            ""${'"'}
            type Movie {
                title: String
            }
            
            ""${'"'}
            Example filter for Movies.
            
            It takes a title and such.
            ""${'"'}
            input MovieFilter {
                titleFilter: String
            }
            
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()

        assertThat(
            result.javaDataTypes[0]
                .typeSpec()
                .javadoc()
                .toString(),
        ).isEqualTo(
            """
            Movies are fun to watch.
They also work well as examples in GraphQL.
            """.trim(),
        )

        assertThat(
            result.javaDataTypes[1]
                .typeSpec()
                .javadoc()
                .toString(),
        ).isEqualTo(
            """
            Example filter for Movies.

It takes a title and such.
            """.trim(),
        )
    }

    @Test
    fun generateClassFieldsJavaDoc() {
        val schema =
            """
            type Query {
                search(movieFilter: MovieFilter!): Movie
            }
            
            type Movie {
                ""${'"'}
                The original, non localized title with some specials characters : %!({[*$,.:;.
                ""${'"'}
                title: String
            }
                 
            input MovieFilter {
                ""${'"'}
                Starts-with filter
                ""${'"'}
                titleFilter: String
            }
            
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()

        assertThat(
            result.javaDataTypes[0]
                .typeSpec()
                .fieldSpecs()[0]
                .javadoc()
                .toString(),
        ).isEqualTo(
            """
            The original, non localized title with some specials characters : %!({[*$,.:;.
            """.trimIndent(),
        )

        assertThat(
            result.javaDataTypes[1]
                .typeSpec()
                .fieldSpecs()[0]
                .javadoc()
                .toString(),
        ).isEqualTo(
            """
            Starts-with filter
            """.trimIndent(),
        )
    }

    @Test
    fun generateInterfaceJavaDoc() {
        val schema =
            """           
            ""${'"'}
            Anything with a title!
            ""${'"'}
            interface Titled {
                ""${'"'}
                The title field; must not contain '$'
                ""${'"'}
                title: String
            }                                 
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()

        assertThat(
            result.javaInterfaces[0]
                .typeSpec()
                .javadoc()
                .toString(),
        ).isEqualTo("Anything with a title!")
        assertThat(
            result.javaInterfaces[0]
                .typeSpec()
                .methodSpecs()[0]
                .javadoc()
                .toString(),
        ).isEqualTo("The title field; must not contain '$'")
    }

    @Test
    fun generateInterfaceFieldsJavaDoc() {
        val schema =
            """                       
            interface Titled {
               ""${'"'}
                The original, non localized title.
                ""${'"'}
                title: String
            }                                 
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()

        assertThat(
            result.javaInterfaces[0]
                .typeSpec()
                .methodSpecs()[0]
                .javadoc()
                .toString(),
        ).isEqualTo("The original, non localized title.")
    }

    @Test
    fun generateEnumJavaDoc() {
        val schema =
            """           
            ""${'"'}
            Some options
            ""${'"'}
            enum Color {
                ""${'"'}
                Option one!
                ""${'"'}
                red,
                white,              
                blue
            }                                 
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()

        assertThat(
            result.javaEnumTypes[0]
                .typeSpec()
                .javadoc()
                .toString(),
        ).isEqualTo(
            """
            Some options
            """.trimIndent(),
        )
        assertThat(
            result.javaEnumTypes[0]
                .typeSpec()
                .enumConstants()["red"]
                ?.javadoc()
                .toString(),
        ).isEqualTo(
            """
            Option one!
            """.trimIndent(),
        )
    }

    @Test
    fun generateSerializableDataClass() {
        val schema =
            """
            type Person {
                firstname: String
                lastname: String
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    implementSerializable = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        assertThat(dataTypes[0].packageName()).isEqualTo(TYPES_PACKAGE_NAME)
        assertThat(dataTypes[0].typeSpec().superinterfaces()).contains(ClassName.get(Serializable::class.java))
    }

    private val CodeGenResult.javaFiles: Collection<JavaFile>
        get() = javaDataTypes + javaInterfaces + javaEnumTypes + javaDataFetchers + javaQueryTypes + clientProjections + javaConstants

    companion object {
        @JvmStatic
        fun generateConstantsArguments(): Stream<Arguments> =
            Stream.of(
                arguments(
                    true,
                    listOf("QUERY", "PERSON", "PERSON_META_DATA", "V_PERSON_META_DATA", "V_1_PERSON_META_DATA", "URL_META_DATA"),
                ),
                arguments(
                    false,
                    listOf("QUERY", "PERSON", "PERSONMETADATA", "VPERSONMETADATA", "V1PERSONMETADATA", "URLMETADATA"),
                ),
            )
    }

    @Test
    fun generateSourceWithDefaultGeneratedAnnotation() {
        val schema = generatedAnnotationTestSchema

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    language = Language.JAVA,
                    generateClientApi = true,
                ),
            ).generate()

        val (generatedAnnotationFile, allSources) =
            codeGenResult
                .javaSources()
                .partition { it.typeSpec().name() == "Generated" && it.typeSpec().kind() == TypeSpec.Kind.ANNOTATION }

        allSources.assertJavaGeneratedAnnotation()
        assertThat(generatedAnnotationFile.single().toString())
            .contains("java.lang.annotation.Retention", "RetentionPolicy.CLASS")
        assertCompilesJava(codeGenResult)
    }

    @Test
    fun generateSourceWithJakartaGeneratedAnnotationWithDate() {
        val schema = generatedAnnotationTestSchema

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    language = Language.JAVA,
                    addGeneratedAnnotation = true,
                    disableDatesInGeneratedAnnotation = false,
                    generatedAnnotationType = "jakarta.annotation.Generated",
                    generateClientApi = true,
                ),
            ).generate()

        assertThat(codeGenResult.javaSources())
            .noneMatch { it.typeSpec().name() == "Generated" && it.typeSpec().kind() == TypeSpec.Kind.ANNOTATION }

        codeGenResult
            .javaSources()
            .assertJavaGeneratedAnnotation("jakarta.annotation.Generated", shouldHaveDate = true)
    }

    @Test
    fun generateSourceWithJakartaGeneratedAnnotationWithoutDate() {
        val schema = generatedAnnotationTestSchema

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    language = Language.JAVA,
                    addGeneratedAnnotation = true,
                    disableDatesInGeneratedAnnotation = true,
                    generatedAnnotationType = "jakarta.annotation.Generated",
                    generateClientApi = true,
                ),
            ).generate()

        assertThat(codeGenResult.javaSources())
            .noneMatch { it.typeSpec().name() == "Generated" && it.typeSpec().kind() == TypeSpec.Kind.ANNOTATION }

        codeGenResult
            .javaSources()
            .assertJavaGeneratedAnnotation("jakarta.annotation.Generated", shouldHaveDate = false)
    }

    @Test
    fun generateSourceWithoutGeneratedAnnotation() {
        val schema = generatedAnnotationTestSchema

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    language = Language.JAVA,
                    addGeneratedAnnotation = false,
                    generateClientApi = true,
                ),
            ).generate()

        assertThat(codeGenResult.javaSources())
            .noneMatch { it.typeSpec().name() == "Generated" && it.typeSpec().kind() == TypeSpec.Kind.ANNOTATION }

        codeGenResult.javaSources().forEach { file ->
            assertThat(file.typeSpec().annotations().map { it.canonicalName() })
                .`as`("no @Generated annotation on %s", file.typeSpec())
                .doesNotContain("$BASE_PACKAGE_NAME.Generated", "jakarta.annotation.Generated")
        }

        assertCompilesJava(codeGenResult)
    }

    private val generatedAnnotationTestSchema =
        """
        type Query {
            employees(filter:EmployeeFilterInput) : [Person]
        }

        interface Person {
            firstname: String
            lastname: String
        }

        type Employee implements Person {
            firstname: String
            lastname: String
            company: String
        }
        enum EmployeeTypes {
            ENGINEER
            MANAGER
            DIRECTOR
        }

        input EmployeeFilterInput {
            rank: String
        }
        """.trimIndent()

    @Test
    fun deprecateAnnotation() {
        val schema =
            """
            input Person @deprecated(reason: "This is going bye bye") {
                name: String @deprecated(reason: "This field is no longer available, replace with firstName")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = true,
                    addDeprecatedAnnotation = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        assertThat(person.javadoc().toString()).isEqualTo("This is going bye bye")
        val personDeprecated =
            person.annotations().single {
                (it.type() as ClassName).canonicalName() == "java.lang.Deprecated"
            }
        assertThat((personDeprecated.type() as ClassName).simpleName()).isEqualTo("Deprecated")
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        assertThat(fields[0].javadoc().toString()).isEqualTo("@deprecated This field is no longer available. Replaced by firstName")
        val fieldDeprecated =
            fields[0].annotations().single {
                (it.type() as ClassName).canonicalName() == "java.lang.Deprecated"
            }
        assertThat((fieldDeprecated.type() as ClassName).simpleName()).isEqualTo("Deprecated")
    }

    @Test
    fun annotateOnInput() {
        val schema =
            """
            input Person @annotate(name: "ValidPerson", type: "validator", inputs: {maxLimit: 10, types: ["husband", "wife"]}) {
                name: String @annotate(name: "ValidName", type: "validator")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        val validPerson =
            person.annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.validator.ValidPerson"
            }
        assertThat((validPerson.type() as ClassName).simpleName()).isEqualTo("ValidPerson")
        assertThat(validPerson.members()).hasSize(2)
        assertThat(validPerson.members()["maxLimit"]).isEqualTo(listOf(CodeBlock.of("\$L", 10)))
        assertThat(validPerson.members()["types"])
            .isEqualTo(listOf(CodeBlock.of("{\$L}", "\"husband\", \"wife\"")))
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        val validName =
            fields[0].annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.validator.ValidName"
            }
        assertThat((validName.type() as ClassName).simpleName()).isEqualTo("ValidName")
    }

    @Test
    fun annotateOnTypes() {
        val schema =
            """
            type Person @annotate(name: "ValidPerson", type: "validator", inputs: {maxLimit: 10, types: ["husband", "wife"]}) {
                name: String @annotate(name: "ValidName", type: "validator")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        val validPerson =
            person.annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.validator.ValidPerson"
            }
        assertThat((validPerson.type() as ClassName).simpleName()).isEqualTo("ValidPerson")
        assertThat(validPerson.members()).hasSize(2)
        assertThat(validPerson.members()["maxLimit"]).isEqualTo(listOf(CodeBlock.of("\$L", 10)))
        assertThat(validPerson.members()["types"])
            .isEqualTo(listOf(CodeBlock.of("{\$L}", "\"husband\", \"wife\"")))
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        val validName =
            fields[0].annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.validator.ValidName"
            }
        assertThat((validName.type() as ClassName).simpleName()).isEqualTo("ValidName")
    }

    @Test
    fun annotateWithNullType() {
        val schema =
            """
            type Person @annotate(name: "com.validator.ValidPerson", type: null, inputs: {maxLimit: 10, types: ["husband", "wife"]}) {
                name: String @annotate(name: "ValidName", type: "validator")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        val validPerson =
            person.annotations().single {
                (it.type() as ClassName).canonicalName() == "com.validator.ValidPerson"
            }
        assertThat((validPerson.type() as ClassName).simpleName()).isEqualTo("ValidPerson")
        assertThat(validPerson.members()).hasSize(2)
        assertThat(validPerson.members()["maxLimit"]).isEqualTo(listOf(CodeBlock.of("\$L", 10)))
        assertThat(validPerson.members()["types"])
            .isEqualTo(listOf(CodeBlock.of("{\$L}", "\"husband\", \"wife\"")))
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        assertThat(fields[0].annotations()).hasSize(1)
        assertThat(((fields[0].annotations()[0] as AnnotationSpec).type() as ClassName).simpleName()).isEqualTo("ValidName")
        assertThat(
            ((fields[0].annotations()[0] as AnnotationSpec).type() as ClassName).canonicalName(),
        ).isEqualTo("com.test.validator.ValidName")
    }

    @Test
    fun annotateWithNullName() {
        val schema =
            """
            type Person @annotate(name: "com.validator.ValidPerson", type: null, inputs: {maxLimit: 10, types: ["husband", "wife"]}) {
                name: String @annotate(name: null, type: "validator")
            }
            """.trimIndent()

        assertThrows<IllegalArgumentException> {
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateCustomAnnotations = true,
                ),
            ).generate()
        }
    }

    @Test
    fun annotateOnTypesWithDefaultPackage() {
        val schema =
            """
            type Person @annotate(name: "ValidPerson", type: "validator", inputs: {maxLimit: 10, types: ["husband", "wife"]}) {
                name: String @annotate(name: "com.test.anotherValidator.ValidName")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        val validPerson =
            person.annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.validator.ValidPerson"
            }
        assertThat((validPerson.type() as ClassName).simpleName()).isEqualTo("ValidPerson")
        assertThat(validPerson.members()).hasSize(2)
        assertThat(validPerson.members()["maxLimit"]).isEqualTo(listOf(CodeBlock.of("\$L", 10)))
        assertThat(validPerson.members()["types"])
            .isEqualTo(listOf(CodeBlock.of("{\$L}", "\"husband\", \"wife\"")))
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        val validName =
            fields[0].annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.anotherValidator.ValidName"
            }
        assertThat((validName.type() as ClassName).simpleName()).isEqualTo("ValidName")
    }

    @Test
    fun annotateOnTypesWithDefaultPackageAndType() {
        val schema =
            """
            type Person @annotate(name: "ValidPerson", type: "validator", inputs: {maxLimit: 10, types: ["husband", "wife"]}) {
                name: String @annotate(name: "com.test.anotherValidator.ValidName", type: "validator")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        val validPerson =
            person.annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.validator.ValidPerson"
            }
        assertThat((validPerson.type() as ClassName).simpleName()).isEqualTo("ValidPerson")
        assertThat(validPerson.members()).hasSize(2)
        assertThat(validPerson.members()["maxLimit"]).isEqualTo(listOf(CodeBlock.of("\$L", 10)))
        assertThat(validPerson.members()["types"])
            .isEqualTo(listOf(CodeBlock.of("{\$L}", "\"husband\", \"wife\"")))
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        assertThat(fields[0].annotations()).hasSize(1)
        assertThat(((fields[0].annotations()[0] as AnnotationSpec).type() as ClassName).simpleName()).isEqualTo("ValidName")
        assertThat(
            ((fields[0].annotations()[0] as AnnotationSpec).type() as ClassName).canonicalName(),
        ).isEqualTo("com.test.anotherValidator.ValidName")
    }

    @Test
    fun annotateOnTypesWithClassObjects() {
        val schema =
            """
            type Person @annotate(name: "ValidPerson", type: "validator", inputs: {groups: "BasicValidation.class"}) {
                name: String @annotate(name: "com.test.anotherValidator.ValidName")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeClassImports = mapOf("ValidPerson" to mapOf(Pair("BasicValidation", "com.test.validator.groups"))),
                    generateCustomAnnotations = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        val validPerson =
            person.annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.validator.ValidPerson"
            }
        assertThat((validPerson.type() as ClassName).simpleName()).isEqualTo("ValidPerson")
        assertThat(validPerson.members()).hasSize(1)
        assertThat(validPerson.members()["groups"])
            .isEqualTo(listOf(CodeBlock.of("\$L", "com.test.validator.groups.BasicValidation.class")))
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        val validName =
            fields[0].annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.anotherValidator.ValidName"
            }
        assertThat((validName.type() as ClassName).simpleName()).isEqualTo("ValidName")
    }

    @Test
    fun annotateOnTypesWithClassObjectsNoMapping() {
        val schema =
            """
            type Person @annotate(name: "ValidPerson", type: "validator", inputs: {groups: "BasicValidation.class"}) {
                name: String @annotate(name: "com.test.anotherValidator.ValidName")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    generateCustomAnnotations = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        val validPerson =
            person.annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.validator.ValidPerson"
            }
        assertThat((validPerson.type() as ClassName).simpleName()).isEqualTo("ValidPerson")
        assertThat(validPerson.members()).hasSize(1)
        assertThat(validPerson.members()["groups"])
            .isEqualTo(listOf(CodeBlock.of("\$S", "BasicValidation.class"))) // treat as string when no mapping is provided
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        val validName =
            fields[0].annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.anotherValidator.ValidName"
            }
        assertThat((validName.type() as ClassName).simpleName()).isEqualTo("ValidName")
    }

    @Test
    fun annotateOnTypesWithListOfClassObjects() {
        val schema =
            """
            type Person @annotate(name: "ValidPerson", type: "validator", inputs: {groups: ["BasicValidation.class","AdvanceValidation.class"]}) {
                name: String @annotate(name: "com.test.anotherValidator.ValidName")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeClassImports =
                        mapOf(
                            "ValidPerson" to
                                mapOf(
                                    Pair("BasicValidation", "com.test.validator.groups"),
                                    Pair("AdvanceValidation", "com.test.validator.groups"),
                                ),
                        ),
                    generateCustomAnnotations = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        val validPerson =
            person.annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.validator.ValidPerson"
            }
        assertThat((validPerson.type() as ClassName).simpleName()).isEqualTo("ValidPerson")
        assertThat(validPerson.members()).hasSize(1)
        assertThat(validPerson.members()["groups"]).isEqualTo(
            listOf(
                CodeBlock.of("{\$L}", "com.test.validator.groups.BasicValidation.class, com.test.validator.groups.AdvanceValidation.class"),
            ),
        )
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        val validName =
            fields[0].annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.anotherValidator.ValidName"
            }
        assertThat((validName.type() as ClassName).simpleName()).isEqualTo("ValidName")
    }

    @Test
    fun annotateOnTypesWithMultipleListsOfClassObjects() {
        val schema =
            """
            type Person @annotate(name: "ValidPerson", type: "validator", inputs: {groups: ["BasicValidation.class","AdvanceValidation.class"]}) {
                name: String @annotate(name: "com.test.anotherValidator.ValidName")
                type: String @annotate(name: "ValidDateOfBirth", type: "dateOfBirth", inputs: {levels: ["PreliminaryValidation.class","SecondaryValidation.class"]}) 
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator"), Pair("dateOfBirth", "com.test.validator.dob")),
                    includeClassImports =
                        mapOf(
                            "ValidPerson" to
                                mapOf(
                                    Pair("BasicValidation", "com.test.validator.groups"),
                                    Pair("AdvanceValidation", "com.test.validator.groups"),
                                ),
                            "ValidDateOfBirth" to
                                mapOf(
                                    Pair("PreliminaryValidation", "com.test.validator.dob.levels"),
                                    Pair("SecondaryValidation", "com.test.validator.dob.levels"),
                                ),
                        ),
                    generateCustomAnnotations = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        val validPerson =
            person.annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.validator.ValidPerson"
            }
        assertThat((validPerson.type() as ClassName).simpleName()).isEqualTo("ValidPerson")
        assertThat(validPerson.members()).hasSize(1)
        assertThat(validPerson.members()["groups"]).isEqualTo(
            listOf(
                CodeBlock.of("{\$L}", "com.test.validator.groups.BasicValidation.class, com.test.validator.groups.AdvanceValidation.class"),
            ),
        )
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(2)
        val validName =
            fields[0].annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.anotherValidator.ValidName"
            }
        assertThat((validName.type() as ClassName).simpleName()).isEqualTo("ValidName")

        val validDob =
            fields[1].annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.validator.dob.ValidDateOfBirth"
            }
        assertThat((validDob.type() as ClassName).simpleName()).isEqualTo("ValidDateOfBirth")
        assertThat(validDob.members()["levels"]).isEqualTo(
            listOf(
                CodeBlock.of(
                    "{\$L}",
                    "com.test.validator.dob.levels.PreliminaryValidation.class, com.test.validator.dob.levels.SecondaryValidation.class",
                ),
            ),
        )
    }

    @Test
    fun annotateOnTypesWithEnums() {
        val schema =
            """
            type Person @annotate(name: "ValidPerson", type: "validator", inputs: {sexType: MALE}) {
                name: String @annotate(name: "com.test.anotherValidator.ValidName")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("sexType" to "com.enums")),
                    generateCustomAnnotations = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        val validPerson =
            person.annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.validator.ValidPerson"
            }
        assertThat((validPerson.type() as ClassName).simpleName()).isEqualTo("ValidPerson")
        assertThat(validPerson.members()).hasSize(1)
        assertThat(validPerson.members()["sexType"])
            .isEqualTo(listOf(CodeBlock.of("\$L", "com.enums.MALE")))
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        val validName =
            fields[0].annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.anotherValidator.ValidName"
            }
        assertThat((validName.type() as ClassName).simpleName()).isEqualTo("ValidName")
    }

    @Test
    fun annotateOnTypesWithListOfEnums() {
        val schema =
            """
            type Person @annotate(name: "ValidPerson", type: "validator", inputs: {types: [HUSBAND, WIFE]}) {
                name: String @annotate(name: "com.test.anotherValidator.ValidName")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        val validPerson =
            person.annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.validator.ValidPerson"
            }
        assertThat((validPerson.type() as ClassName).simpleName()).isEqualTo("ValidPerson")
        assertThat(validPerson.members()).hasSize(1)
        assertThat(validPerson.members()["types"])
            .isEqualTo(listOf(CodeBlock.of("{\$L}", "com.enums.HUSBAND, com.enums.WIFE")))
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        assertThat(fields[0].annotations()).hasSize(1)
        assertThat(((fields[0].annotations()[0] as AnnotationSpec).type() as ClassName).simpleName()).isEqualTo("ValidName")
        assertThat(
            ((fields[0].annotations()[0] as AnnotationSpec).type() as ClassName).canonicalName(),
        ).isEqualTo("com.test.anotherValidator.ValidName")
    }

    @Test
    fun annotateOnTypesWithEmptyType() {
        val schema =
            """
            type Person @annotate(name: "ValidPerson", type: "validator", inputs: {types: [HUSBAND, WIFE]}) {
                name: String @annotate(name: "com.test.anotherValidator.ValidName", type: "")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        val validPerson =
            person.annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.validator.ValidPerson"
            }
        assertThat((validPerson.type() as ClassName).simpleName()).isEqualTo("ValidPerson")
        assertThat(validPerson.members()).hasSize(1)
        assertThat(validPerson.members()["types"])
            .isEqualTo(listOf(CodeBlock.of("{\$L}", "com.enums.HUSBAND, com.enums.WIFE")))
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        assertThat(fields[0].annotations()).hasSize(1)
        assertThat(((fields[0].annotations()[0] as AnnotationSpec).type() as ClassName).simpleName()).isEqualTo("ValidName")
        assertThat(
            ((fields[0].annotations()[0] as AnnotationSpec).type() as ClassName).canonicalName(),
        ).isEqualTo("com.test.anotherValidator.ValidName")
    }

    @Test
    fun annotateOnTypesWithMultipleAnnotations() {
        val schema =
            """
            type Person @annotate(name: "ValidPerson", type: "validator", inputs: {types: [HUSBAND, WIFE]}) {
                name: String @annotate(name: "com.test.anotherValidator.ValidName") @annotate(name: "com.test.nullValidator.NullValue")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        val validPerson =
            person.annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.validator.ValidPerson"
            }
        assertThat((validPerson.type() as ClassName).simpleName()).isEqualTo("ValidPerson")
        assertThat(validPerson.members()).hasSize(1)
        assertThat(validPerson.members()["types"])
            .isEqualTo(listOf(CodeBlock.of("{\$L}", "com.enums.HUSBAND, com.enums.WIFE")))
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        val validName =
            fields[0].annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.anotherValidator.ValidName"
            }
        assertThat((validName.type() as ClassName).simpleName()).isEqualTo("ValidName")
        val nullValue =
            fields[0].annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.nullValidator.NullValue"
            }
        assertThat((nullValue.type() as ClassName).simpleName()).isEqualTo("NullValue")
    }

    @Test
    fun annotateOnTypesWithoutName() {
        val schema =
            """
            type Person @annotate(name: "ValidPerson", type: "validator", inputs: {types: [HUSBAND, WIFE]}) {
                name: String @annotate
            }
            """.trimIndent()

        assertThrows<IllegalArgumentException> {
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = true,
                ),
            ).generate()
        }
    }

    @Test
    fun annotateOnTypesWithEmptyName() {
        val schema =
            """
            type Person @annotate(name: "ValidPerson", type: "validator", inputs: {types: [HUSBAND, WIFE]}) {
                name: String @annotate(name: "")
            }
            """.trimIndent()

        assertThrows<IllegalArgumentException> {
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = true,
                ),
            ).generate()
        }
    }

    @Test
    fun deprecateAnnotationWithNoReason() {
        val schema =
            """
            input Person @deprecated {
                name: String @deprecated
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = true,
                    addDeprecatedAnnotation = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        val personDeprecated =
            person.annotations().single {
                (it.type() as ClassName).canonicalName() == "java.lang.Deprecated"
            }
        assertThat((personDeprecated.type() as ClassName).simpleName()).isEqualTo("Deprecated")
        assertThat(person.javadoc().toString()).isEqualTo("Deprecated in the GraphQL schema.")

        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        val fieldDeprecated =
            fields[0].annotations().single {
                (it.type() as ClassName).canonicalName() == "java.lang.Deprecated"
            }
        assertThat((fieldDeprecated.type() as ClassName).simpleName()).isEqualTo("Deprecated")
        assertThat(fields[0].javadoc().toString()).isEqualTo("Deprecated in the GraphQL schema.")
    }

    @Test
    fun annotateOnTypesWithCustomAnnotationsDisabled() {
        val schema =
            """
            type Person @deprecated(reason: "This is going bye bye") @annotate(name: "ValidPerson", type: "validator", inputs: {types: [HUSBAND, WIFE]}) {
                name: String @annotate(name: "com.test.anotherValidator.ValidName") @annotate(name: "com.test.nullValidator.NullValue")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = false,
                    addDeprecatedAnnotation = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        val deprecated =
            person.annotations().single {
                (it.type() as ClassName).canonicalName() == "java.lang.Deprecated"
            }
        assertThat((deprecated.type() as ClassName).simpleName()).isEqualTo("Deprecated")
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        assertThat(fields[0].annotations()).hasSize(0)
    }

    @Test
    fun annotateOnTypesWithTargetsOnGet() {
        val schema =
            """
            type Person @deprecated(reason: "This is going bye bye") @annotate(name: "ValidPerson", type: "validator", inputs: {types: [HUSBAND, WIFE]}) {
                name: String @annotate(name: "com.test.anotherValidator.ValidName", target: "get") @annotate(name: "com.test.nullValidator.NullValue")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = true,
                    addDeprecatedAnnotation = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        assertThat(
            person.annotations().filterNot {
                (it.type() as ClassName).simpleName() == "Generated"
            },
        ).hasSize(2)
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        assertThat(fields[0].annotations()).hasSize(1)
        val methods = person.methodSpecs()
        assertThat((methods[0] as MethodSpec).name()).isEqualTo("getName")
        assertThat(methods[0].annotations()).hasSize(1)
        assertThat(((methods[0].annotations()[0] as AnnotationSpec).type() as ClassName).simpleName()).isEqualTo("ValidName")
    }

    @Test
    fun annotateOnTypesWithTargetsOnField() {
        val schema =
            """
            type Person @deprecated(reason: "This is going bye bye") @annotate(name: "ValidPerson", type: "validator", inputs: {types: [HUSBAND, WIFE]}) {
                name: String @annotate(name: "com.test.anotherValidator.ValidName", target: "field") @annotate(name: "com.test.nullValidator.NullValue")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = true,
                    addDeprecatedAnnotation = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        assertThat(
            person.annotations().filterNot {
                (it.type() as ClassName).simpleName() == "Generated"
            },
        ).hasSize(2)
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        val validName =
            fields[0].annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.anotherValidator.ValidName"
            }
        assertThat((validName.type() as ClassName).simpleName()).isEqualTo("ValidName")
        val nullValue =
            fields[0].annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.nullValidator.NullValue"
            }
        assertThat((nullValue.type() as ClassName).simpleName()).isEqualTo("NullValue")
        val methods = person.methodSpecs()
        assertThat((methods[0] as MethodSpec).name()).isEqualTo("getName")
        assertThat(methods[0].annotations()).hasSize(0)
    }

    @Test
    fun annotateOnTypesWithTargetsOnSet() {
        val schema =
            """
            type Person @deprecated(reason: "This is going bye bye") @annotate(name: "ValidPerson", type: "validator", inputs: {types: [HUSBAND, WIFE]}) {
                name: String @annotate(name: "com.test.anotherValidator.ValidName", target: "set") @annotate(name: "com.test.nullValidator.NullValue")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = true,
                    addDeprecatedAnnotation = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        assertThat(
            person.annotations().filterNot {
                (it.type() as ClassName).simpleName() == "Generated"
            },
        ).hasSize(2)
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        assertThat(fields[0].annotations()).hasSize(1)
        val methods = person.methodSpecs()
        assertThat((methods[0] as MethodSpec).name()).isEqualTo("getName")
        assertThat(methods[0].annotations()).hasSize(0)
        assertThat((methods[1] as MethodSpec).name()).isEqualTo("setName")
        assertThat(methods[1].annotations()).hasSize(1)
        assertThat(((methods[1].annotations()[0] as AnnotationSpec).type() as ClassName).simpleName()).isEqualTo("ValidName")
    }

    @Test
    fun annotateOnTypesWithTargetsOnSetParam() {
        val schema =
            """
            type Person @deprecated(reason: "This is going bye bye") @annotate(name: "ValidPerson", type: "validator", inputs: {types: [HUSBAND, WIFE]}) {
                name: String @annotate(name: "com.test.anotherValidator.ValidName", target: "setparam") @annotate(name: "com.test.nullValidator.NullValue")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = true,
                    addDeprecatedAnnotation = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        assertThat(
            person.annotations().filterNot {
                (it.type() as ClassName).simpleName() == "Generated"
            },
        ).hasSize(2)
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        assertThat(fields[0].annotations()).hasSize(1)
        val methods = person.methodSpecs()
        assertThat((methods[0] as MethodSpec).name()).isEqualTo("getName")
        assertThat(methods[0].annotations()).hasSize(0)
        assertThat((methods[1] as MethodSpec).name()).isEqualTo("setName")
        assertThat(methods[1].annotations()).hasSize(0)
        val parameters = (methods[1] as MethodSpec).parameters()
        assertThat(parameters).hasSize(1)
        assertThat(((parameters[0].annotations()[0] as AnnotationSpec).type() as ClassName).simpleName()).isEqualTo("ValidName")
    }

    @Test
    fun annotateOnTypesWithTargetsOnParam() {
        val schema =
            """
            type Person @deprecated(reason: "This is going bye bye") @annotate(name: "ValidPerson", type: "validator", inputs: {types: [HUSBAND, WIFE]}) {
                name: String @annotate(name: "com.test.anotherValidator.ValidName", target: "param") @annotate(name: "com.test.nullValidator.NullValue")
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = true,
                    addDeprecatedAnnotation = true,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        val person = dataTypes.single().typeSpec()
        assertThat(person.name()).isEqualTo("Person")
        assertThat(
            person.annotations().filterNot {
                (it.type() as ClassName).simpleName() == "Generated"
            },
        ).hasSize(2)
        val fields = person.fieldSpecs()
        assertThat(fields).hasSize(1)
        assertThat(fields[0].annotations()).hasSize(1)
        val methods = person.methodSpecs()
        assertThat((methods[0] as MethodSpec).name()).isEqualTo("getName")
        assertThat(methods[0].annotations()).hasSize(0)
        assertThat((methods[1] as MethodSpec).name()).isEqualTo("setName")
        assertThat(methods[1].annotations()).hasSize(0)
        assertThat((methods[3] as MethodSpec).name()).isEqualTo("<init>")
        assertThat(methods[3].annotations()).hasSize(0)
        val parameters = (methods[3] as MethodSpec).parameters()
        assertThat(parameters).hasSize(1)
        val validName =
            parameters[0].annotations().single {
                (it.type() as ClassName).canonicalName() == "com.test.anotherValidator.ValidName"
            }
        assertThat((validName.type() as ClassName).simpleName()).isEqualTo("ValidName")
    }

    @Test
    fun annotateOnTypesWithTargetsOnInvalidTarget() {
        val schema =
            """
            type Person @deprecated(reason: "This is going bye bye") @annotate(name: "ValidPerson", type: "validator", inputs: {types: [HUSBAND, WIFE]}) {
                name: String @annotate(name: "com.test.anotherValidator.ValidName", target: "invalid") @annotate(name: "com.test.nullValidator.NullValue")
            }
            """.trimIndent()

        assertThrows<IllegalArgumentException> {
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    includeImports = mapOf(Pair("validator", "com.test.validator")),
                    includeEnumImports = mapOf("ValidPerson" to mapOf("types" to "com.enums")),
                    generateCustomAnnotations = true,
                    addDeprecatedAnnotation = true,
                ),
            ).generate()
        }
    }

    @Test
    fun `Use schema type when type name clashes with commonScalars`() {
        val schema =
            """
            type Price {
                amount: Double
                currency: Currency
                date: Date
            }
            enum Currency {
                EUR
                GBP
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        assertThat(
            dataTypes[0]
                .typeSpec()
                .fieldSpecs()[1]
                .type()
                .toString(),
        ).contains(BASE_PACKAGE_NAME)
        assertThat(
            dataTypes[0]
                .typeSpec()
                .fieldSpecs()[2]
                .type()
                .toString(),
        ).isEqualTo("java.time.LocalDate")
    }

    @Test
    fun `The Upload scalar typeMapping works by default`() {
        val schema =
            """
            scalar Upload
            type Person {
                name: String
                age: Int
                uploadFile: Upload
            }
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(1)
        assertThat(
            dataTypes[0]
                .typeSpec()
                .fieldSpecs()[2]
                .type()
                .toString(),
        ).isEqualTo("org.springframework.web.multipart.MultipartFile")
    }

    @Test
    fun `The default Upload scalar can be overridden`() {
        val schema =
            """
            scalar Upload
            type Person {
                name: String
                age: Int
                uploadFile: Upload
            }
            """.trimIndent()

        val (dataTypes, _) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping =
                        mapOf(
                            "Upload" to "java.lang.Integer",
                        ),
                ),
            ).generate()

        // Check that the Person type is generated
        assertThat(dataTypes.size).isEqualTo(1)

        // Check that the third field of the Person type is an Integer
        assertThat(
            dataTypes[0]
                .typeSpec()
                .fieldSpecs()[2]
                .type()
                .toString(),
        ).isEqualTo("java.lang.Integer")
    }

    @Test
    fun `Can generate documentation`() {
        val schema =
            """
            type Query {
                getPersons(name: String!): [Person]
            }
            
            type Person @key(fields: "id") {
                id: ID!
                name: String
                age(unit: Unit): Int
            }
            
            enum Unit {
                seconds
                years
            }
            """.trimIndent()

        val codeGenResult: CodeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateDocs = true,
                ),
            ).generate()

        // Check that a docfile is generated
        assertThat(codeGenResult.docFiles.size).isEqualTo(2)
    }

    @Test
    fun `Supports typeMapping for union types`() {
        val schema =
            """
            type A {
                name: String
            }
            
            type B {
                count: Int
            }
            
            union C = A | B
            """.trimIndent()

        val (dataTypes) =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping =
                        mapOf(
                            "C" to "java.lang.String",
                        ),
                ),
            ).generate()

        assertThat(dataTypes.size).isEqualTo(2)

        assertThat(dataTypes[0].typeSpec().superinterfaces()[0].toString()).isEqualTo("java.lang.String")
        assertThat(dataTypes[1].typeSpec().superinterfaces()[0].toString()).isEqualTo("java.lang.String")
    }

    @Test
    fun `Supports typeMapping in union type generation`() {
        val schema =
            """
            type A {
                name: String
            }
            
            type B {
                count: Int
            }
            
            union C = A | B
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping =
                        mapOf(
                            "A" to "java.lang.String",
                        ),
                ),
            ).generate()

        assertThat(result.javaDataTypes.size).isEqualTo(1)

        assertThat(
            result.javaDataTypes[0]
                .typeSpec()
                .superinterfaces()[0]
                .toString(),
        ).isEqualTo("com.netflix.graphql.dgs.codegen.tests.generated.types.C")
        assertCompilesJava(result)
    }

    @Test
    fun `The default value for Locale should be overridden and wrapped`() {
        val schema =
            """
            scalar Locale @specifiedBy(url:"https://tools.ietf.org/html/bcp47")

            input NameInput {
                  locale: Locale = "en-US"
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping =
                        mapOf(
                            "Locale" to "java.util.Locale",
                        ),
                ),
            ).generate()

        val dataTypes = codeGenResult.javaDataTypes
        assertThat(
            dataTypes[0]
                .typeSpec()
                .fieldSpecs()[0]
                .initializer()
                .toString(),
        ).isEqualTo("java.util.Locale.forLanguageTag(\"en-US\")")
        assertCompilesJava(codeGenResult)
    }

    @Test
    fun `Codegen should fail with nice message given unsupported default value provided for Locale`() {
        val schema =
            """
            scalar Locale @specifiedBy(url:"https://tools.ietf.org/html/bcp47")

            input NameInput {
                  locale: Locale = 123
            }
            """.trimIndent()

        assertThatThrownBy {
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping =
                        mapOf(
                            "Locale" to "java.util.Locale",
                        ),
                ),
            ).generate()
        }.hasMessage("java.util.Locale cannot be created from IntValue{value=123}, expected String value")
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `The default value for URI should be overridden and wrapped`(trackInputFieldSet: Boolean) {
        val schema =
            """
            input Movie {
                rating: Int = 5
                uri: Uri = "https://someurl.com"
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping =
                        mapOf(
                            "Uri" to "java.net.URI",
                        ),
                    trackInputFieldSet = trackInputFieldSet,
                ),
            ).generate()

        val dataTypes = codeGenResult.javaDataTypes
        assertThat(dataTypes).hasSize(1)

        val data = dataTypes[0]
        assertThat(data.packageName()).isEqualTo(TYPES_PACKAGE_NAME)

        val type = data.typeSpec()
        assertThat(type.name()).isEqualTo("Movie")

        val fields = type.fieldSpecs()
        assertThat(fields).hasSize(2)

        val idField = fields.find { it.name() == "rating" }
        assertThat(idField).isNotNull
        if (trackInputFieldSet) {
            assertThat(idField!!.type().toString()).isEqualTo("java.util.Optional<java.lang.Integer>")
            assertThat(idField.initializer().toString()).isEqualTo("Optional.of(5)")
        } else {
            assertThat(idField!!.type().toString()).isEqualTo("java.lang.Integer")
            assertThat(idField.initializer().toString()).isEqualTo("5")
        }

        val uriField = fields.find { it.name() == "uri" }
        assertThat(uriField).isNotNull
        if (trackInputFieldSet) {
            assertThat(uriField!!.type().toString()).isEqualTo("java.util.Optional<java.net.URI>")
            assertThat(uriField.initializer().toString()).isEqualTo("Optional.of(java.net.URI.create(\"https://someurl.com\"))")
        } else {
            assertThat(uriField!!.type().toString()).isEqualTo("java.net.URI")
            assertThat(uriField.initializer().toString()).isEqualTo("java.net.URI.create(\"https://someurl.com\")")
        }

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun `Should generate default value when String-serializable type is mapped to String`() {
        val schema =
            """
            input Movie {
                uri: Uri = "https://someurl.com"
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping =
                        mapOf(
                            "Uri" to "java.lang.String",
                        ),
                ),
            ).generate()
        val dataTypes = codeGenResult.javaDataTypes

        assertThat(dataTypes).hasSize(1)

        val data = dataTypes[0]
        assertThat(data.packageName()).isEqualTo(TYPES_PACKAGE_NAME)

        val type = data.typeSpec()
        assertThat(type.name()).isEqualTo("Movie")

        val fields = type.fieldSpecs()
        assertThat(fields).hasSize(1)

        val uriField = fields[0]
        assertThat(uriField).isNotNull
        assertThat(uriField!!.type().toString()).isEqualTo("java.lang.String")
        assertThat(uriField.initializer().toString()).isEqualTo("\"https://someurl.com\"")

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun `Should throw error when default URI is not valid`() {
        val schema =
            """
            input Movie {
                uri: Uri = "https: //someurl.com"
            }
            """.trimIndent()

        val exception =
            assertThrows<IllegalStateException> {
                CodeGen(
                    CodeGenConfig(
                        schemas = setOf(schema),
                        packageName = BASE_PACKAGE_NAME,
                        typeMapping =
                            mapOf(
                                "Uri" to "java.net.URI",
                            ),
                    ),
                ).generate()
            }
        assertThat(exception.message).isEqualTo("java.net.URI cannot be created from invalid URI string: https: //someurl.com")
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `The default empty object value should result in constructor call`(trackInputFieldSet: Boolean) {
        val schema =
            """
            input Movie {
                director: Person = {}
            }
            
            input Person {
                name: String = "Damian"
                age: Int = 33
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    trackInputFieldSet = trackInputFieldSet,
                ),
            ).generate()
        val dataTypes = codeGenResult.javaDataTypes

        assertThat(dataTypes).hasSize(2)

        val data = dataTypes[0]
        assertThat(data.packageName()).isEqualTo(TYPES_PACKAGE_NAME)

        val type = data.typeSpec()
        assertThat(type.name()).isEqualTo("Movie")

        val fields = type.fieldSpecs()
        assertThat(fields).hasSize(1)

        val colorField = fields[0]
        assertThat(colorField.name()).isEqualTo("director")
        if (trackInputFieldSet) {
            assertThat(colorField.initializer().toString()).isEqualTo("""Optional.of(new $TYPES_PACKAGE_NAME.Person())""")
        } else {
            assertThat(colorField.initializer().toString()).isEqualTo("""new $TYPES_PACKAGE_NAME.Person()""")
        }

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun `The default object with properties should result in constructor call with args`() {
        val schema =
            """
            input Movie {
                director: Person = { name: "Harrison", car: { brand: "Ford" } }
            }

            input Person {
                name: String = "Damian"
                car: Car = { brand: "Tesla" }
            }

            input Car {
                brand: String = "VW"
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val dataTypes = codeGenResult.javaDataTypes

        assertThat(dataTypes).hasSize(3)

        val data = dataTypes[0]
        assertThat(data.packageName()).isEqualTo(TYPES_PACKAGE_NAME)

        val type = data.typeSpec()
        assertThat(type.name()).isEqualTo("Movie")

        val fields = type.fieldSpecs()
        assertThat(fields).hasSize(1)

        val colorField = fields[0]
        assertThat(colorField.name()).isEqualTo("director")
        assertThat(colorField.initializer().toString()).isEqualTo(
            "new com.netflix.graphql.dgs.codegen.tests.generated.types.Person()" +
                """{{setName("Harrison");setCar(new com.netflix.graphql.dgs.codegen.tests.generated.types.Car(){{setBrand("Ford");}})""" +
                ";}}",
        )
        assertCompilesJava(codeGenResult)
    }

    @Test
    fun `The default list value should support objects`() {
        val schema =
            """
            input Director {
                movies: [Movie!]! = [{ name: "Braveheart" }, { name: "Matrix", year: 1999 }]
            }

            input Movie {
                name: String = "Toy Story"
                year: Int = 1995
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val dataTypes = codeGenResult.javaDataTypes

        assertThat(dataTypes).hasSize(2)

        val data = dataTypes[0]
        assertThat(data.packageName()).isEqualTo(TYPES_PACKAGE_NAME)

        val type = data.typeSpec()
        assertThat(type.name()).isEqualTo("Director")

        val fields = type.fieldSpecs()
        assertThat(fields).hasSize(1)

        val colorField = fields[0]
        assertThat(colorField.name()).isEqualTo("movies")
        assertThat(colorField.initializer().toString()).isEqualTo(
            "java.util.Arrays.asList(" +
                "new com.netflix.graphql.dgs.codegen.tests.generated.types.Movie(){{setName(\"Braveheart\");}}, " +
                "new com.netflix.graphql.dgs.codegen.tests.generated.types.Movie(){{setName(\"Matrix\");setYear(1999);}}" +
                ")",
        )
        assertCompilesJava(codeGenResult)
    }

    @Test
    fun `The default object value should call constructor from typeMapping`() {
        val schema =
            """
            input Movie {
                director: Person = { name: "Harrison" }
            }

            input Person {
                name: String = "Damian"
                age: Int = 33
            }
            """.trimIndent()

        val dataTypes =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping = mapOf("Person" to "mypackage.Human"),
                ),
            ).generate().javaDataTypes

        assertThat(dataTypes).hasSize(1)

        val data = dataTypes[0]
        assertThat(data.packageName()).isEqualTo(TYPES_PACKAGE_NAME)

        val type = data.typeSpec()
        assertThat(type.name()).isEqualTo("Movie")

        val fields = type.fieldSpecs()
        assertThat(fields).hasSize(1)

        val colorField = fields[0]
        assertThat(colorField.name()).isEqualTo("director")
        assertThat(colorField.initializer().toString()).isEqualTo("new mypackage.Human(){{setName(\"Harrison\");}}")
    }

    @Test
    fun `Codegen should fail when default value specifies property does not exist in input type`() {
        val schema =
            """
            input Movie {
                director: Person = { firstname: "Harrison" }
            }
            
            input Person {
                name: String = "Damian"
            }
            """.trimIndent()

        val exception =
            assertThrows<IllegalStateException> {
                CodeGen(
                    CodeGenConfig(
                        schemas = setOf(schema),
                        packageName = BASE_PACKAGE_NAME,
                    ),
                ).generate()
            }
        assertThat(exception.message).isEqualTo("Property \"firstname\" does not exist in input type \"Person\"")
    }

    @Test
    fun `The default value for BigDecimal should be overridden and wrapped`() {
        val schema =
            """
            scalar Decimal

            type Query {
                orders(filter: OrderFilter): String
            }
            
            input OrderFilter{
                minOrderValue: Decimal! = "1.1"
                avgOrderValue: Decimal! = 1.12
                maxOrderValue: Decimal! = 3.14e19
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateClientApi = true,
                    typeMapping = mapOf("Decimal" to "java.math.BigDecimal"),
                ),
            ).generate()

        val dataTypes = codeGenResult.javaDataTypes
        assertThat(
            dataTypes[0]
                .typeSpec()
                .fieldSpecs()[0]
                .initializer()
                .toString(),
        ).isEqualTo("new java.math.BigDecimal(\"1.1\")")
        assertThat(
            dataTypes[0]
                .typeSpec()
                .fieldSpecs()[1]
                .initializer()
                .toString(),
        ).isEqualTo("new java.math.BigDecimal(1.12)")
        assertThat(
            dataTypes[0]
                .typeSpec()
                .fieldSpecs()[2]
                .initializer()
                .toString(),
        ).isEqualTo("new java.math.BigDecimal(3.14E+19)")
        assertCompilesJava(codeGenResult)
    }

    @Test
    fun `Codegen should fail with nice message given unsupported default value provided for BigDecimal`() {
        val schema =
            """
            scalar Decimal

            type Query {
                orders(filter: OrderFilter): String
            }
            
            input OrderFilter{
                orderValueBetween: Decimal! = true
            }
            """.trimIndent()

        assertThatThrownBy {
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateClientApi = true,
                    typeMapping = mapOf("Decimal" to "java.math.BigDecimal"),
                ),
            ).generate()
        }.hasMessage("java.math.BigDecimal cannot be created from BooleanValue{value=true}, expected String, Int or Float value")
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `The default empty object value for a scalar mapped to Map should result in an empty map`(trackInputFieldSet: Boolean) {
        val schema =
            """
            scalar JSON

            input Movie {
                metadata: JSON = {}
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping = mapOf("JSON" to "java.util.Map<String, Object>"),
                    trackInputFieldSet = trackInputFieldSet,
                ),
            ).generate()
        val dataTypes = codeGenResult.javaDataTypes

        assertThat(dataTypes).hasSize(1)

        val fields = dataTypes[0].typeSpec().fieldSpecs()
        assertThat(fields).hasSize(1)

        val metadataField = fields[0]
        assertThat(metadataField.name()).isEqualTo("metadata")
        if (trackInputFieldSet) {
            assertThat(metadataField.initializer().toString()).isEqualTo("Optional.of(java.util.Collections.emptyMap())")
        } else {
            assertThat(metadataField.initializer().toString()).isEqualTo("java.util.Collections.emptyMap()")
        }

        val movieClass = assertCompilesJava(codeGenResult).toClassLoader().loadClass("$TYPES_PACKAGE_NAME.Movie")
        val movie = movieClass.getConstructor().newInstance()
        val builtMovie = movieClass.getMethod("newBuilder").invoke(null).let { it.javaClass.getMethod("build").invoke(it) }
        assertThat(movieClass.getMethod("getMetadata").invoke(movie)).isEqualTo(emptyMap<String, Any>())
        assertThat(movieClass.getMethod("getMetadata").invoke(builtMovie)).isEqualTo(emptyMap<String, Any>())

        val overriddenMovie =
            movieClass.getMethod("newBuilder").invoke(null).let {
                it.javaClass.getMethod("metadata", Map::class.java).invoke(it, mapOf("title" to "Alien"))
                it.javaClass.getMethod("build").invoke(it)
            }
        assertThat(movieClass.getMethod("getMetadata").invoke(overriddenMovie)).isEqualTo(mapOf("title" to "Alien"))
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `The default object value for a scalar mapped to Map should result in a populated map`(trackInputFieldSet: Boolean) {
        val schema =
            """
            scalar JSON

            input Movie {
                metadata: JSON = {title: "Alien", year: 1979, rating: null, tags: ["sci-fi"], director: {name: "Ridley Scott"}}
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping = mapOf("JSON" to "java.util.Map<String, Object>"),
                    trackInputFieldSet = trackInputFieldSet,
                ),
            ).generate()
        val dataTypes = codeGenResult.javaDataTypes

        assertThat(dataTypes).hasSize(1)

        val fields = dataTypes[0].typeSpec().fieldSpecs()
        assertThat(fields).hasSize(1)

        val metadataField = fields[0]
        assertThat(metadataField.name()).isEqualTo("metadata")
        val mapInitializer =
            "new java.util.LinkedHashMap<java.lang.String, java.lang.Object>()" +
                """{{put("title", "Alien");put("year", 1979);put("rating", null);put("tags", java.util.Arrays.asList("sci-fi"));""" +
                """put("director", new java.util.LinkedHashMap<java.lang.String, java.lang.Object>(){{put("name", "Ridley Scott");}});}}"""
        if (trackInputFieldSet) {
            assertThat(metadataField.initializer().toString()).isEqualTo("Optional.of($mapInitializer)")
        } else {
            assertThat(metadataField.initializer().toString()).isEqualTo(mapInitializer)
        }

        val expectedMetadata =
            mapOf(
                "title" to "Alien",
                "year" to 1979,
                "rating" to null,
                "tags" to listOf("sci-fi"),
                "director" to mapOf("name" to "Ridley Scott"),
            )
        val movieClass = assertCompilesJava(codeGenResult).toClassLoader().loadClass("$TYPES_PACKAGE_NAME.Movie")
        val movie = movieClass.getConstructor().newInstance()
        val builtMovie = movieClass.getMethod("newBuilder").invoke(null).let { it.javaClass.getMethod("build").invoke(it) }
        assertThat(movieClass.getMethod("getMetadata").invoke(movie)).isEqualTo(expectedMetadata)
        assertThat(movieClass.getMethod("getMetadata").invoke(builtMovie)).isEqualTo(expectedMetadata)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `The default list value should support objects for a scalar mapped to Map`(trackInputFieldSet: Boolean) {
        val schema =
            """
            scalar JSON

            input Movie {
                metadata: [JSON] = [{}, {title: "Alien"}]
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping = mapOf("JSON" to "java.util.Map<String, Object>"),
                    trackInputFieldSet = trackInputFieldSet,
                ),
            ).generate()
        val dataTypes = codeGenResult.javaDataTypes

        assertThat(dataTypes).hasSize(1)

        val fields = dataTypes[0].typeSpec().fieldSpecs()
        assertThat(fields).hasSize(1)

        val metadataField = fields[0]
        assertThat(metadataField.name()).isEqualTo("metadata")
        val listInitializer =
            "java.util.Arrays.asList(java.util.Collections.emptyMap(), " +
                """new java.util.LinkedHashMap<java.lang.String, java.lang.Object>(){{put("title", "Alien");}})"""
        if (trackInputFieldSet) {
            assertThat(metadataField.initializer().toString()).isEqualTo("Optional.of($listInitializer)")
        } else {
            assertThat(metadataField.initializer().toString()).isEqualTo(listInitializer)
        }

        val movieClass = assertCompilesJava(codeGenResult).toClassLoader().loadClass("$TYPES_PACKAGE_NAME.Movie")
        val movie = movieClass.getConstructor().newInstance()
        val builtMovie = movieClass.getMethod("newBuilder").invoke(null).let { it.javaClass.getMethod("build").invoke(it) }
        assertThat(movieClass.getMethod("getMetadata").invoke(movie)).isEqualTo(listOf(emptyMap(), mapOf("title" to "Alien")))
        assertThat(movieClass.getMethod("getMetadata").invoke(builtMovie)).isEqualTo(listOf(emptyMap(), mapOf("title" to "Alien")))
    }

    @Test
    fun `Codegen should fail with nice message given object default value for a scalar not mapped to Map`() {
        val schema =
            """
            scalar JSON

            input Movie {
                metadata: JSON = {}
            }
            """.trimIndent()

        assertThatThrownBy {
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping = mapOf("JSON" to "com.fasterxml.jackson.databind.JsonNode"),
                ),
            ).generate()
        }.hasMessage(
            "com.fasterxml.jackson.databind.JsonNode cannot be created from ObjectValue{objectFields=[]}, " +
                "expected an input type or a Map",
        )
    }

    @Test
    fun `Codegen should generate class implementing interface provided in extended type`() {
        val schema =
            """
            interface A { name : String }

            type Example implements A {
                name: String
            }

            interface B { age :Int }

            extend type Example implements B{
                age :Int
            }

            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        assertThat(
            result.javaDataTypes[0]
                .typeSpec()
                .superinterfaces()[0]
                .toString(),
        ).isEqualTo(
            "com.netflix.graphql.dgs.codegen.tests.generated.types.com.netflix.graphql.dgs.codegen.tests.generated.types.A",
        )
        assertThat(
            result.javaDataTypes[0]
                .typeSpec()
                .superinterfaces()[1]
                .toString(),
        ).isEqualTo(
            "com.netflix.graphql.dgs.codegen.tests.generated.types.com.netflix.graphql.dgs.codegen.tests.generated.types.B",
        )
    }

    @Test
    fun `Codegen should pick up type mappings for schema from JAR files in dependencies`() {
        val typeMappingDependency = Paths.get("src/test/resources/dependencies/testDependency.jar").toAbsolutePath().toFile()
        val schema =
            """
            type Query {
                person: Person
            }
            scalar BigDecimal 
            
            type Person {
                firstname: String
                data: BigDecimal
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    schemaJarFilesFromDependencies = listOf(typeMappingDependency),
                ),
            ).generate()
        assertThat(
            result.javaDataTypes[0]
                .typeSpec()
                .fieldSpecs()[1]
                .type()
                .toString(),
        ).isEqualTo("java.math.BigDecimal")
    }

    @Test
    fun `Codegen should use user specified typemappings to override type mappings from typemappings in dependencies`() {
        val typeMappingDependency = Paths.get("src/test/resources/dependencies/testDependency.jar").toAbsolutePath().toFile()
        val schema =
            """
            type Query {
                person: Person
            }
            scalar BigDecimal 
            
            type Person {
                firstname: String
                data: BigDecimal
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    schemaJarFilesFromDependencies = listOf(typeMappingDependency),
                    typeMapping = mapOf("BigDecimal" to "java.lang.String"),
                ),
            ).generate()
        assertThat(
            result.javaDataTypes[0]
                .typeSpec()
                .fieldSpecs()[1]
                .type()
                .toString(),
        ).isEqualTo("java.lang.String")
    }

    @Test
    fun `Codegen should apply dependency type mappings after caller changes config`() {
        val typeMappingDependency =
            createSchemaJar(
                """
                type Query { invoice: Invoice }
                type Invoice { money: Money }
                type Money { amount: Int }
                """.trimIndent(),
                "Money=com.acme.Money",
            )
        val config =
            CodeGenConfig(
                schemaJarFilesFromDependencies = listOf(typeMappingDependency),
                packageName = BASE_PACKAGE_NAME,
            )
        val codeGen = CodeGen(config)

        assertThat(config.typeMapping).isEmpty()

        config.typeMapping = mapOf("Other" to "x.Other")

        val result = codeGen.generate()

        assertThat(config.typeMapping)
            .containsEntry("Money", "com.acme.Money")
            .containsEntry("Other", "x.Other")
        assertThat(result.javaDataTypes).noneMatch { it.typeSpec().name() == "Money" }
        assertThat(
            result.javaDataTypes
                .single { it.typeSpec().name() == "Invoice" }
                .typeSpec()
                .fieldSpecs()
                .single()
                .type()
                .toString(),
        ).isEqualTo("com.acme.Money")

        val repeatedResult = codeGen.generate()

        assertThat(config.typeMapping)
            .containsEntry("Money", "com.acme.Money")
            .containsEntry("Other", "x.Other")
        assertThat(repeatedResult.javaDataTypes.map { it.typeSpec().toString() })
            .isEqualTo(result.javaDataTypes.map { it.typeSpec().toString() })

        config.typeMapping = mapOf("Money" to "x.Money", "Other" to "x.Other")

        assertThat(invoiceMoneyType(codeGen.generate())).isEqualTo("x.Money")
        assertThat(config.typeMapping).containsEntry("Money", "x.Money")
    }

    @Test
    fun `Codegen should honor caller map mutations between generate calls without dependency mappings`() {
        val schema =
            """
            type Query { invoice: Invoice }
            type Invoice { money: Money }
            type Money { amount: Int }
            """.trimIndent()
        val callerMap = mutableMapOf<String, String>()
        val config = CodeGenConfig(schemas = setOf(schema), packageName = BASE_PACKAGE_NAME, typeMapping = callerMap)
        val codeGen = CodeGen(config)

        assertThat(invoiceMoneyType(codeGen.generate())).isEqualTo("$BASE_PACKAGE_NAME.types.Money")

        callerMap["Money"] = "com.acme.Money"

        assertThat(invoiceMoneyType(codeGen.generate())).isEqualTo("com.acme.Money")
        assertThat(config.typeMapping).isSameAs(callerMap)
    }

    @Test
    fun `Codegen should honor caller map mutations when dependency jar has no type mappings`() {
        val schemaJar =
            createSchemaJar(
                """
                type Query { invoice: Invoice }
                type Invoice { money: Money }
                type Money { amount: Int }
                """.trimIndent(),
            )
        val callerMap = mutableMapOf<String, String>()
        val config =
            CodeGenConfig(
                schemaJarFilesFromDependencies = listOf(schemaJar),
                packageName = BASE_PACKAGE_NAME,
                typeMapping = callerMap,
            )
        val codeGen = CodeGen(config)

        assertThat(invoiceMoneyType(codeGen.generate())).isEqualTo("$BASE_PACKAGE_NAME.types.Money")

        callerMap["Money"] = "com.acme.Money"

        assertThat(invoiceMoneyType(codeGen.generate())).isEqualTo("com.acme.Money")
        assertThat(config.typeMapping).isSameAs(callerMap)
    }

    private fun invoiceMoneyType(result: CodeGenResult): String =
        result.javaDataTypes
            .single { it.typeSpec().name() == "Invoice" }
            .typeSpec()
            .fieldSpecs()
            .single()
            .type()
            .toString()

    @Test
    fun `Codegen should preserve earlier dependency type mapping precedence`() {
        val firstDependency =
            createSchemaJar(
                """
                type Query { item: Item }
                type Item { amount: Int }
                """.trimIndent(),
                "Item=com.acme.FirstItem",
            )
        val secondDependency =
            createSchemaJar(
                """
                extend type Query { other: Other }
                type Other { amount: Int }
                """.trimIndent(),
                "Item=com.acme.SecondItem",
            )
        val config =
            CodeGenConfig(
                schemaJarFilesFromDependencies = listOf(firstDependency, secondDependency),
                packageName = BASE_PACKAGE_NAME,
            )

        CodeGen(config).generate()

        assertThat(config.typeMapping).containsEntry("Item", "com.acme.FirstItem")
    }

    @Test
    fun `Codegen should generate schema with unsigned int`() {
        val schema =
            """
            scalar UnsignedInt
            
            type Person {
                id: ID!
                name: String!
                age: UnsignedInt
                numberOfDependents: UnsignedInt
            }
            
            input PersonInput {
                numberOfDependents: UnsignedInt = 0
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    typeMapping = mapOf("UnsignedInt" to "java.lang.Long"),
                ),
            ).generate()
        val dataFetchers = codeGenResult.javaDataFetchers
        val dataTypes = codeGenResult.javaDataTypes
        assertThat(dataFetchers).isEmpty()
        assertThat(dataTypes.size).isEqualTo(2)
        assertCompilesJava(codeGenResult)
        val ageFieldSpec = dataTypes[0].typeSpec().fieldSpecs()[2]
        assertThat(ageFieldSpec.name()).isEqualTo("age")
        assertThat(ageFieldSpec.type().toString()).isEqualTo("java.lang.Long")
        assertThat(ageFieldSpec.initializer().toString()).isEmpty()
        val numberOfDependentsOnType = dataTypes[0].typeSpec().fieldSpecs()[3]
        assertThat(numberOfDependentsOnType.name()).isEqualTo("numberOfDependents")
        assertThat(numberOfDependentsOnType.type().toString()).isEqualTo("java.lang.Long")
        assertThat(numberOfDependentsOnType.initializer().toString()).isEmpty()
        val numberOfDependentsOnInput = dataTypes[1].typeSpec().fieldSpecs()[0]
        assertThat(numberOfDependentsOnInput.name()).isEqualTo("numberOfDependents")
        assertThat(numberOfDependentsOnInput.initializer().toString()).isEqualTo("0L")
    }

    @Test
    fun `Codegen should correctly handle default float values`() {
        val schema =
            """
            input ExampleInput {
                min: Float! = 0.0
                max: Float
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val dataFetchers = codeGenResult.javaDataFetchers
        val dataTypes = codeGenResult.javaDataTypes
        assertThat(dataFetchers).isEmpty()
        assertThat(dataTypes.size).isEqualTo(1)
        assertCompilesJava(codeGenResult)
        val minFieldSpec = dataTypes[0].typeSpec().fieldSpecs()[0]
        assertThat(minFieldSpec.type().toString()).isEqualTo("double")
        assertThat(minFieldSpec.initializer().toString()).isEqualTo("0.0")
        val maxFieldSpec = dataTypes[0].typeSpec().fieldSpecs()[1]
        assertThat(maxFieldSpec.type().toString()).isEqualTo("java.lang.Double")
        assertThat(maxFieldSpec.initializer().toString()).isEmpty()
    }

    @Test
    fun `Generated queries should contain variable reference methods`() {
        val schema =
            """
            type Query {
               findPeople(name: String, age: Int, aliases: [String!], filter: Filter!): [String]
            }

            input Filter {
                gender: Gender!
            }

            enum Gender { MALE, FEMALE }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = "com.netflix.test",
                    generateClientApi = true,
                ),
            ).generate()

        assertCompilesJava(result)
        assertThat(result.javaQueryTypes).hasSize(1)
        val constructors =
            result.javaQueryTypes[0]
                .typeSpec()
                .methodSpecs()
                .filter { it.isConstructor }
        assertThat(constructors).hasSize(3).withFailMessage {
            "There should be a no-arg constructor, a legacy constructor without variable references, and one with variable references"
        }

        val noArg = constructors.find { it.parameters().isEmpty() }
        assertThat(noArg).isNotNull.withFailMessage { "Missing no-arg constructor" }

        val legacy = constructors.find { it.parameters().isNotEmpty() && it.parameters().none { p -> p.name() == "variableReferences" } }
        assertThat(legacy).isNotNull.withFailMessage { "Missing legacy constructor without variableReferences" }

        val withVariableReferences =
            constructors.find {
                it.parameters().isNotEmpty() &&
                    it.parameters().any { p -> p.name() == "variableReferences" }
            }
        assertThat(withVariableReferences).isNotNull.withFailMessage { "Missing constructor with variableReferences" }

        val parameters = withVariableReferences!!.parameters()
        assertThat(parameters).extracting("name").contains("variableReferences", "variableDefinitions")
        assertThat(
            parameters
                .find {
                    it.name() == "variableReferences"
                }?.type()
                .toString(),
        ).isEqualTo("java.util.Map<java.lang.String, java.lang.String>")
        assertThat(
            parameters
                .find {
                    it.name() == "variableDefinitions"
                }?.type()
                .toString(),
        ).isEqualTo("java.util.List<graphql.language.VariableDefinition>")

        // Validate Builder methods
        assertThat(
            result.javaQueryTypes[0]
                .typeSpec()
                .typeSpecs()[0]
                .methodSpecs(),
        ).extracting("name")
            .contains("nameReference", "ageReference", "aliasesReference", "filterReference")
        assertThat(
            result.javaQueryTypes[0]
                .typeSpec()
                .typeSpecs()[0]
                .methodSpecs()
                .find { it.name() == "nameReference" }!!
                .parameters()[0]
                .name(),
        ).isEqualTo(
            "variableRef",
        )
    }

    @Test
    fun `Generated queries should not contain conflicting constructors when no input arguments exist`() {
        val schema =
            """
            type Query {
               findPeople: [String]
            }      
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = "com.netflix.test",
                    generateClientApi = true,
                ),
            ).generate()

        assertCompilesJava(result)
        assertThat(result.javaQueryTypes).hasSize(1)
        val constructors =
            result.javaQueryTypes[0]
                .typeSpec()
                .methodSpecs()
                .filter { it.isConstructor }
        assertThat(
            constructors,
        ).hasSize(2).withFailMessage { "There should be a no-arg constructor and a constructor without variable references" }
    }

    @Test
    fun generateInputTrackFieldSet() {
        val schema =
            """
            input SomeType {
                number: Int
                string: String
                requiredString: String!
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(schemas = setOf(schema), packageName = BASE_PACKAGE_NAME, trackInputFieldSet = true),
            ).generate()
        val (dataTypes) = codeGenResult
        assertThat(dataTypes).hasSize(1)

        val data = dataTypes[0]
        assertThat(data.packageName()).isEqualTo(TYPES_PACKAGE_NAME)

        val type = data.typeSpec()
        assertThat(type.name()).isEqualTo("SomeType")

        val fields = type.fieldSpecs()
        assertThat(fields).hasSize(3)

        val numberField = fields[0]
        assertThat(numberField.name()).isEqualTo("number")
        assertThat(numberField.type().toString()).isEqualTo("java.util.Optional<java.lang.Integer>")

        val stringField = fields[1]
        assertThat(stringField.name()).isEqualTo("string")
        assertThat(stringField.type().toString()).isEqualTo("java.util.Optional<java.lang.String>")

        val requiredStringField = fields[2]
        assertThat(requiredStringField.name()).isEqualTo("requiredString")
        assertThat(requiredStringField.type().toString()).isEqualTo("java.lang.String")

        val methods = type.methodSpecs()
        assertThat(
            methods
                .single {
                    it.name() == "getNumber"
                }.code()
                .toString()
                .trimIndent(),
        ).isEqualTo("return number == null ? null : number.orElse(null);")
        assertThat(
            methods
                .single { it.name() == "hasNumber" }
                .code()
                .toString()
                .trimIndent(),
        ).isEqualTo("return number != null;")
        assertThat(
            methods
                .single { it.name() == "setNumber" }
                .code()
                .toString()
                .trimIndent(),
        ).isEqualTo("this.number = Optional.ofNullable(number);")
        assertThat(methods.none { it.name() == "hasRequiredString" }).isTrue()
        assertThat(
            methods
                .single { it.name() == "getRequiredString" }
                .code()
                .toString()
                .trimIndent(),
        ).isEqualTo("return requiredString;")

        assertCompilesJava(codeGenResult)
    }

    @Test
    fun `The default value for Currency should be overridden and wrapped`() {
        val schema =
            """
            scalar Currency
            
            input MyInput {
                  currency: Currency! = "USD"
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateClientApi = true,
                    typeMapping = mapOf("Decimal" to "java.math.BigDecimal"),
                ),
            ).generate()

        val dataTypes = codeGenResult.javaDataTypes
        assertThat(
            dataTypes[0]
                .typeSpec()
                .fieldSpecs()[0]
                .initializer()
                .toString(),
        ).isEqualTo("java.util.Currency.getInstance(\"USD\")")
        assertCompilesJava(codeGenResult)
    }

    @Test
    fun `Codegen should fail with nice message given unsupported default value provided for Currency`() {
        val schema =
            """
             scalar Currency
            
            input MyInput {
                  currency: Currency! = 1
            }
            """.trimIndent()

        assertThatThrownBy {
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    generateClientApi = true,
                    typeMapping = mapOf("Currency" to "java.util.Currency"),
                ),
            ).generate()
        }.hasMessage("java.util.Currency cannot be created from IntValue{value=1}, expected String value")
    }

    @Test
    fun `addFieldSelectionMethodWithArguments should use sanitized name for arguments`() {
        val schema =
            """
            type Query {
                vulnerabilities(
                    package: Package
                ): VulnerabilityConnection!
            }
            
            type VulnerabilityConnection {
              nodes: [Vulnerability]
              totalCount: Int!
            }
            
            type Vulnerability {
                package: Package
                
                vulnerabilities(
                    package: String
                ): VulnerabilityConnection!
            }
                        
            type Package {
                packageName: String
            }
            """.trimIndent()
        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    generateClientApi = true,
                ),
            ).generate()
        assertThat(
            result.clientProjections
                .first {
                    it.typeSpec().name() == "VulnerabilityProjection"
                }.typeSpec()
                .methodSpecs()
                .filter {
                    it.parameters().firstOrNull()?.name() == "_package"
                }.size == 1,
        )
    }

    @Test
    fun `Should generate data class for lowercase type name`() {
        val schema =
            """
            type Query {
                people: [person]
            }
            
            type person {
                firstname: String
                lastname: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes.size).isEqualTo(1)
        val typeSpec = dataTypes[0].typeSpec()
        assertThat(typeSpec.name()).isEqualTo("person")
        assertThat(dataTypes[0].packageName()).isEqualTo(TYPES_PACKAGE_NAME)

        assertThat(typeSpec.fieldSpecs().size).isEqualTo(2)
        assertThat(typeSpec.fieldSpecs()).extracting("name").contains("firstname", "lastname")
        assertThat(typeSpec.methodSpecs()).flatExtracting("parameters").extracting("name").contains("firstname", "lastname")
        dataTypes[0].writeTo(System.out)
        assertCompilesJava(codeGenResult)
    }

    @Test
    fun `Should generate data class for type name starting with an underscore`() {
        val schema =
            """
            type Query {
                people: [_person]
            }
            
            type _person {
                firstname: String
                lastname: String
            }
            """.trimIndent()

        val codeGenResult =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                ),
            ).generate()
        val (dataTypes) = codeGenResult

        assertThat(dataTypes.size).isEqualTo(1)
        val typeSpec = dataTypes[0].typeSpec()
        assertThat(typeSpec.name()).isEqualTo("_person")
        assertThat(dataTypes[0].packageName()).isEqualTo(TYPES_PACKAGE_NAME)

        assertThat(typeSpec.fieldSpecs().size).isEqualTo(2)
        assertThat(typeSpec.fieldSpecs()).extracting("name").contains("firstname", "lastname")
        assertThat(typeSpec.methodSpecs()).flatExtracting("parameters").extracting("name").contains("firstname", "lastname")
        dataTypes[0].writeTo(System.out)
        assertCompilesJava(codeGenResult)
    }

    @Test
    fun `public no-arg constructor is generated when jspecify enabled and all fields are nullable`() {
        val schema =
            """
            type Foo {
                a: String
                b: Int
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    language = Language.JAVA,
                    generateJSpecifyAnnotations = true,
                    javaGenerateAllConstructor = true,
                ),
            ).generate()

        val fooType = result.javaDataTypes.single { it.typeSpec().name() == "Foo" }
        val constructors = fooType.typeSpec().methodSpecs().filter { it.isConstructor }

        assertThat(constructors).anySatisfy { ctor ->
            assertThat(ctor.modifiers()).contains(javax.lang.model.element.Modifier.PUBLIC)
            assertThat(ctor.parameters()).isEmpty()
        }

        assertCompilesJava(result)
    }

    @Test
    fun `required-fields constructor is generated when jspecify enabled and non-null fields exist`() {
        val schema =
            """
            type Foo {
                a: String!
                b: Int
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    language = Language.JAVA,
                    generateJSpecifyAnnotations = true,
                    javaGenerateAllConstructor = true,
                ),
            ).generate()

        val fooType = result.javaDataTypes.single { it.typeSpec().name() == "Foo" }
        val constructors = fooType.typeSpec().methodSpecs().filter { it.isConstructor }

        assertThat(constructors).anySatisfy { ctor ->
            assertThat(ctor.modifiers()).contains(javax.lang.model.element.Modifier.PUBLIC)
            assertThat(ctor.parameters()).hasSize(1)
            assertThat(ctor.parameters()[0].name()).isEqualTo("a")
        }

        assertThat(constructors).anySatisfy { ctor ->
            assertThat(ctor.modifiers()).contains(javax.lang.model.element.Modifier.PRIVATE)
            assertThat(ctor.parameters()).isEmpty()
        }

        assertCompilesJava(result)
    }

    @Test
    fun `required-fields constructor is not generated when all fields are required`() {
        val schema =
            """
            type Foo {
                a: String!
                b: Int!
            }
            """.trimIndent()

        val result =
            CodeGen(
                CodeGenConfig(
                    schemas = setOf(schema),
                    packageName = BASE_PACKAGE_NAME,
                    language = Language.JAVA,
                    generateJSpecifyAnnotations = true,
                    javaGenerateAllConstructor = true,
                ),
            ).generate()

        val fooType = result.javaDataTypes.single { it.typeSpec().name() == "Foo" }
        val constructors = fooType.typeSpec().methodSpecs().filter { it.isConstructor }

        assertThat(constructors).anySatisfy { ctor ->
            assertThat(ctor.modifiers()).contains(javax.lang.model.element.Modifier.PRIVATE)
            assertThat(ctor.parameters()).isEmpty()
        }

        val publicMultiArgCtors =
            constructors.filter { ctor ->
                ctor.modifiers().contains(javax.lang.model.element.Modifier.PUBLIC) && ctor.parameters().isNotEmpty()
            }

        assertThat(publicMultiArgCtors).hasSize(1)
        assertThat(publicMultiArgCtors.single().parameters()).hasSize(2)

        assertCompilesJava(result)
    }
}

private class ReaderTracker {
    var opened = 0
        private set
    var closed = 0
        private set

    fun open(file: File): Reader {
        opened++
        return object : FilterReader(file.reader()) {
            private var isClosed = false

            override fun close() {
                try {
                    super.close()
                } finally {
                    if (!isClosed) {
                        isClosed = true
                        closed++
                    }
                }
            }
        }
    }
}

private class TrackingJarFile(
    file: File,
    private val onClose: () -> Unit,
) : JarFile(file) {
    private var isClosed = false

    override fun close() {
        try {
            super.close()
        } finally {
            if (!isClosed) {
                isClosed = true
                onClose()
            }
        }
    }
}

private fun createSchemaJar(
    schema: String,
    typeMappings: String? = null,
): File {
    val schemaJar = Files.createTempFile("codegen-schema", ".jar").toFile()
    JarOutputStream(schemaJar.outputStream()).use { jar ->
        jar.putNextEntry(ZipEntry("META-INF/schema.graphqls"))
        jar.write(schema.toByteArray())
        jar.closeEntry()
        if (typeMappings != null) {
            jar.putNextEntry(ZipEntry("META-INF/dgs.codegen.typemappings"))
            jar.write(typeMappings.toByteArray())
            jar.closeEntry()
        }
    }
    return schemaJar
}
