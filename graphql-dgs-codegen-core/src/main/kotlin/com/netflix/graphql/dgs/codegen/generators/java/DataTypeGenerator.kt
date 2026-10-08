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

package com.netflix.graphql.dgs.codegen.generators.java

import com.netflix.graphql.dgs.codegen.*
import com.netflix.graphql.dgs.codegen.generators.shared.SiteTarget
import com.netflix.graphql.dgs.codegen.generators.shared.applyDirectivesJava
import com.palantir.javapoet.ClassName
import com.palantir.javapoet.CodeBlock
import com.palantir.javapoet.FieldSpec
import com.palantir.javapoet.JavaFile
import com.palantir.javapoet.MethodSpec
import com.palantir.javapoet.ParameterSpec
import com.palantir.javapoet.ParameterizedTypeName
import com.palantir.javapoet.TypeSpec
import graphql.language.ArrayValue
import graphql.language.BooleanValue
import graphql.language.Description
import graphql.language.Directive
import graphql.language.Document
import graphql.language.EnumValue
import graphql.language.FloatValue
import graphql.language.InputObjectTypeDefinition
import graphql.language.InputObjectTypeExtensionDefinition
import graphql.language.IntValue
import graphql.language.InterfaceTypeDefinition
import graphql.language.NonNullType
import graphql.language.NullValue
import graphql.language.ObjectTypeDefinition
import graphql.language.ObjectTypeExtensionDefinition
import graphql.language.ObjectValue
import graphql.language.StringValue
import graphql.language.Type
import graphql.language.TypeName
import graphql.language.UnionTypeDefinition
import graphql.language.Value
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.Serializable
import java.math.BigDecimal
import java.net.URI
import java.util.Arrays
import java.util.Collections
import java.util.Currency
import java.util.Locale
import java.util.Objects
import java.util.Optional
import javax.lang.model.element.Modifier
import com.palantir.javapoet.TypeName as JavaTypeName

class DataTypeGenerator internal constructor(
    config: CodeGenConfig,
    schemaIndex: SchemaIndex,
) : BaseDataTypeGenerator(config.packageNameTypes, config, schemaIndex) {
    constructor(config: CodeGenConfig, document: Document) : this(config, SchemaIndex(document))

    companion object {
        private val logger: Logger = LoggerFactory.getLogger(DataTypeGenerator::class.java)
    }

    fun generate(
        definition: ObjectTypeDefinition,
        extensions: List<ObjectTypeExtensionDefinition>,
    ): CodeGenResult {
        if (definition.shouldSkip(config)) {
            return CodeGenResult.EMPTY
        }

        logger.info("Generating data type {}", definition.name)

        val name = definition.name
        val unionTypes =
            document
                .getDefinitionsOfType(UnionTypeDefinition::class.java)
                .asSequence()
                .filter { union ->
                    union.memberTypes
                        .asSequence()
                        .map { it as TypeName }
                        .any { it.name == name }
                }.map { it.name }
                .distinct()
                .toList()

        var implements =
            (definition.implements + extensions.flatMap { it.implements })
                .asSequence()
                .filterIsInstance<TypeName>()
                .map { typeUtils.findReturnType(it).toString() }
                .toList()

        var useInterfaceType = false
        var overrideGetter = false
        var interfaceCodeGenResult = CodeGenResult.EMPTY

        if (config.generateInterfaces) {
            useInterfaceType = true
            val fieldsFromSuperTypes =
                document
                    .getDefinitionsOfType(InterfaceTypeDefinition::class.java)
                    .asSequence()
                    .filter { ClassName.get(packageName, it.name).toString() in implements }
                    .flatMap { it.fieldDefinitions }
                    .map { it.name }

            overrideGetter = true
            val fieldDefinitions =
                definition.fieldDefinitions
                    .asSequence()
                    .filterSkipped()
                    .filter { it.name !in fieldsFromSuperTypes }
                    .map {
                        Field(it.name, typeUtils.findReturnType(it.type, useInterfaceType, true), it.type !is NonNullType)
                    }.plus(
                        extensions
                            .asSequence()
                            .flatMap { it.fieldDefinitions }
                            .filterSkipped()
                            .map {
                                Field(
                                    it.name,
                                    typeUtils.findReturnType(it.type, useInterfaceType, true),
                                    it.type !is NonNullType,
                                )
                            },
                    ).toList()

            val interfaceName = "I$name"
            implements = listOf(interfaceName) + implements
            val superInterfaces = definition.implements + extensions.flatMap { it.implements }
            interfaceCodeGenResult = generateInterface(interfaceName, superInterfaces, fieldDefinitions)
        }

        if (config.generateDataTypes) {
            val fieldDefinitions =
                definition.fieldDefinitions
                    .asSequence()
                    .filterSkipped()
                    .map {
                        Field(
                            it.name,
                            typeUtils.findReturnType(it.type, useInterfaceType, true),
                            it.type !is NonNullType,
                            overrideGetter = overrideGetter,
                            description = it.description,
                            directives = it.directives,
                        )
                    }.plus(
                        extensions.asSequence().flatMap { it.fieldDefinitions }.filterSkipped().map {
                            Field(
                                it.name,
                                typeUtils.findReturnType(it.type, useInterfaceType, true),
                                it.type !is NonNullType,
                                overrideGetter = overrideGetter,
                                description = it.description,
                                directives = it.directives,
                            )
                        },
                    ).toList()

            return generate(name, unionTypes + implements, fieldDefinitions, definition.description, definition.directives)
                .merge(interfaceCodeGenResult)
        }

        return interfaceCodeGenResult
    }
}

class InputTypeGenerator internal constructor(
    config: CodeGenConfig,
    schemaIndex: SchemaIndex,
) : BaseDataTypeGenerator(config.packageNameTypes, config, schemaIndex) {
    constructor(config: CodeGenConfig, document: Document) : this(config, SchemaIndex(document))

    companion object {
        private val logger: Logger = LoggerFactory.getLogger(InputTypeGenerator::class.java)
        private val BIG_DECIMAL: ClassName = ClassName.get(BigDecimal::class.java)
        private val CURRENCY: ClassName = ClassName.get(Currency::class.java)
        private val LOCALE: ClassName = ClassName.get(Locale::class.java)
        private val JAVA_URI: ClassName = ClassName.get(URI::class.java)
    }

    fun generate(
        definition: InputObjectTypeDefinition,
        extensions: List<InputObjectTypeExtensionDefinition>,
        inputTypeDefinitions: List<InputObjectTypeDefinition>,
    ): CodeGenResult {
        if (definition.shouldSkip(config)) {
            return CodeGenResult.EMPTY
        }

        logger.info("Generating input type {}", definition.name)

        val name = definition.name
        val fieldDefinitions =
            definition.inputValueDefinitions
                .asSequence()
                .map {
                    val type = typeUtils.findReturnType(it.type)
                    val defaultValue =
                        it.defaultValue?.let { defVal ->
                            generateCode(defVal, type, inputTypeDefinitions)
                        }
                    Field(
                        name = it.name,
                        type = type,
                        nullable = it.type !is NonNullType,
                        initialValue = defaultValue,
                        description = it.description,
                        directives = it.directives,
                        trackFieldSet = config.trackInputFieldSet && !type.isPrimitive && it.type !is NonNullType,
                    )
                }.plus(
                    extensions
                        .asSequence()
                        .flatMap {
                            it.inputValueDefinitions
                        }.map { Field(it.name, typeUtils.findReturnType(it.type), it.type !is NonNullType) },
                ).toList()
        return generate(name, emptyList(), fieldDefinitions, definition.description, definition.directives)
    }

    private fun generateCode(
        value: Value<out Value<*>>,
        type: JavaTypeName,
        inputTypeDefinitions: List<InputObjectTypeDefinition>,
    ): CodeBlock? =
        when (type) {
            BIG_DECIMAL -> bigDecimalCodeBlock(value, type)
            CURRENCY -> currencyCodeBlock(value, type)
            LOCALE -> localeCodeBlock(value, type)
            JAVA_URI -> uriCodeBlock(value, type)
            ClassName.LONG.box() -> longCodeBlock(value, type)
            else ->
                if (value is ObjectValue && type.isMapLike) {
                    mapCodeBlock(value, type, inputTypeDefinitions)
                } else {
                    defaultCodeBlock(value, type, inputTypeDefinitions)
                }
        }

    private fun defaultCodeBlock(
        value: Value<out Value<*>>,
        type: JavaTypeName,
        inputTypeDefinitions: List<InputObjectTypeDefinition>,
    ): CodeBlock? =
        when (value) {
            is BooleanValue -> {
                CodeBlock.of("\$L", value.isValue)
            }

            is IntValue -> {
                CodeBlock.of("\$L", value.value)
            }

            is StringValue -> {
                // Only generate string literal default values for String and Object types to prevent invalid Java initialization
                if (type is ClassName && (type == ClassName.get(String::class.java) || type == ClassName.OBJECT)) {
                    CodeBlock.of("\$S", value.value)
                } else {
                    null
                }
            }

            is FloatValue -> {
                CodeBlock.of("\$L", value.value)
            }

            is EnumValue -> {
                CodeBlock.of("\$T.\$N", type, value.name)
            }

            is ArrayValue -> {
                if (value.values.isEmpty()) {
                    CodeBlock.of("\$T.emptyList()", Collections::class.java)
                } else {
                    CodeBlock.of(
                        "\$T.asList(\$L)",
                        Arrays::class.java,
                        CodeBlock.join(
                            value.values.map { generateCode(it, type.listElementType, inputTypeDefinitions) },
                            ", ",
                        ),
                    )
                }
            }

            is ObjectValue -> {
                val inputObjectDefinition =
                    inputTypeDefinitions.firstOrNull {
                        val expectedCanonicalClassName =
                            config.typeMapping[it.name] ?: "${config.packageNameTypes}.${it.name}"
                        expectedCanonicalClassName == type.className.canonicalName()
                    } ?: error("$type cannot be created from $value, expected an input type or a Map")
                if (value.objectFields.isEmpty()) {
                    CodeBlock.of("new \$T()", type)
                } else {
                    CodeBlock.of(
                        "new \$T(){{\$L}}",
                        type,
                        CodeBlock.join(
                            value.objectFields.map { objectProperty ->
                                val argumentType =
                                    inputObjectDefinition.inputValueDefinitions.find { it.name == objectProperty.name }
                                        ?: error(
                                            """Property "${objectProperty.name}" does not exist in input type "${inputObjectDefinition.name}"""",
                                        )
                                val argumentValue =
                                    generateCode(
                                        objectProperty.value,
                                        typeUtils.findReturnType(argumentType.type),
                                        inputTypeDefinitions,
                                    )
                                CodeBlock.of(
                                    "set\$L(\$L);",
                                    objectProperty.name.replaceFirstChar { it.uppercaseChar() },
                                    argumentValue,
                                )
                            },
                            "",
                        ),
                    )
                }
            }

            is NullValue -> {
                CodeBlock.of("null")
            }

            else -> {
                CodeBlock.of("\$L", value)
            }
        }

    private fun mapCodeBlock(
        value: ObjectValue,
        type: JavaTypeName,
        inputTypeDefinitions: List<InputObjectTypeDefinition>,
    ): CodeBlock {
        if (value.objectFields.isEmpty()) {
            return CodeBlock.of("\$T.emptyMap()", Collections::class.java)
        }
        val typeArguments = (type as? ParameterizedTypeName)?.typeArguments()
        val keyType = typeArguments?.getOrNull(0) ?: ClassName.get(String::class.java)
        val valueType = typeArguments?.getOrNull(1) ?: ClassName.OBJECT
        return CodeBlock.of(
            "new \$T<\$T, \$T>(){{\$L}}",
            LinkedHashMap::class.java,
            keyType,
            valueType,
            CodeBlock.join(
                value.objectFields.map {
                    CodeBlock.of("put(\$S, \$L);", it.name, generateCode(it.value, valueType, inputTypeDefinitions))
                },
                "",
            ),
        )
    }

    private fun bigDecimalCodeBlock(
        value: Value<out Value<*>>,
        type: JavaTypeName,
    ): CodeBlock =
        when (value) {
            is StringValue -> CodeBlock.of("new \$T(\$S)", BIG_DECIMAL, value.value)
            is IntValue -> CodeBlock.of("new \$T(\$L)", BIG_DECIMAL, value.value)
            is FloatValue -> CodeBlock.of("new \$T(\$L)", BIG_DECIMAL, value.value)
            else -> error("$type cannot be created from $value, expected String, Int or Float value")
        }

    private fun currencyCodeBlock(
        value: Value<out Value<*>>,
        type: JavaTypeName,
    ): CodeBlock =
        when (value) {
            is StringValue -> CodeBlock.of("\$T.getInstance(\$S)", CURRENCY, value.value)
            else -> error("$type cannot be created from $value, expected String value")
        }

    private fun localeCodeBlock(
        value: Value<out Value<*>>,
        type: JavaTypeName,
    ): CodeBlock {
        check(value is StringValue) { "$type cannot be created from $value, expected String value" }
        return CodeBlock.of("\$T.forLanguageTag(\$S)", LOCALE, value.value)
    }

    private fun uriCodeBlock(
        value: Value<out Value<*>>,
        type: JavaTypeName,
    ): CodeBlock {
        check(value is StringValue) { "$type cannot be created from $value, expected String value" }
        // Validate URI string
        try {
            URI.create(value.value)
        } catch (_: IllegalArgumentException) {
            error("$type cannot be created from invalid URI string: ${value.value}")
        }
        return CodeBlock.of("\$T.create(\$S)", JAVA_URI, value.value)
    }

    private fun longCodeBlock(
        value: Value<out Value<*>>,
        type: JavaTypeName,
    ): CodeBlock {
        check(value is IntValue) { "$type cannot be created from $value, expected Int value" }
        return CodeBlock.of("\$LL", value.value)
    }

    private val JavaTypeName.isMapLike: Boolean
        get() = this == ClassName.OBJECT || (if (this is ParameterizedTypeName) rawType() else this) == ClassName.get(Map::class.java)

    private val JavaTypeName.listElementType: JavaTypeName
        get() =
            if (this is ParameterizedTypeName && rawType() == ClassName.get(List::class.java)) {
                typeArguments().first()
            } else {
                className
            }

    private val JavaTypeName.className: ClassName
        get() =
            when (this) {
                is ClassName -> this
                is ParameterizedTypeName -> typeArguments().first().className
                else -> throw UnsupportedOperationException("Unknown type: ${this.javaClass}")
            }
}

internal data class Field(
    val name: String,
    val type: JavaTypeName,
    val nullable: Boolean,
    val initialValue: CodeBlock? = null,
    val overrideGetter: Boolean = false,
    val description: Description? = null,
    val directives: List<Directive> = listOf(),
    val trackFieldSet: Boolean = false,
)

abstract class BaseDataTypeGenerator internal constructor(
    internal val packageName: String,
    internal val config: CodeGenConfig,
    schemaIndex: SchemaIndex,
) {
    constructor(packageName: String, config: CodeGenConfig, document: Document) : this(packageName, config, SchemaIndex(document))

    companion object {
        private val logger: Logger = LoggerFactory.getLogger(BaseDataTypeGenerator::class.java)
    }

    internal val document = schemaIndex.document
    internal val typeUtils = TypeUtils(packageName, config, schemaIndex)
    private val javaReservedKeywordSanitizer = JavaReservedKeywordSanitizer()
    private val javaDocEscaper = JavaDocEscaper()

    internal fun generate(
        name: String,
        interfaces: List<String>,
        fields: List<Field>,
        description: Description? = null,
        directives: List<Directive> = emptyList(),
    ): CodeGenResult {
        // Log warning if JSpecify is enabled and some fields use trackFieldSet
        if (config.generateJSpecifyAnnotations && fields.any { it.trackFieldSet }) {
            logger.warn(
                "Type '{}' has field tracking enabled (trackInputFieldSet=true). " +
                    "JSpecify annotations are skipped on these fields (which are wrapped in Optional<T>) but are still applied to public API methods.",
                name,
            )
        }

        val javaType =
            TypeSpec
                .classBuilder(name)
                .addOptionalGeneratedAnnotation(config)
                .addModifiers(Modifier.PUBLIC)

        if (config.implementSerializable) {
            javaType.addSuperinterface(Serializable::class.java)
        }

        if (config.generateJSpecifyAnnotations) {
            javaType.addAnnotation(jspecifyNullMarkedAnnotation())
        }

        if (description != null) {
            javaType.addJavadoc("\$L", javaDocEscaper.escape(description.content))
        }

        if (directives.isNotEmpty()) {
            val (annotations, comments) = applyDirectivesJava(directives, config)
            if (annotations.containsKey(SiteTarget.DEFAULT.name)) {
                javaType.addAnnotations(annotations[SiteTarget.DEFAULT.name])
            }
            if (!comments.isNullOrBlank()) {
                javaType.addJavadoc("\$L", javaDocEscaper.escape(comments))
            }
        }

        interfaces.forEach {
            addInterface(it, javaType)
        }

        if (interfaces.isNotEmpty()) {
            javaType.addAnnotation(disableJsonTypeInfoAnnotation())
        }

        fields.forEach {
            addField(it, javaType, true)
            addGetterAndSetter(it, javaType)
        }

        if (config.generateJSpecifyAnnotations) {
            val requiredFields = fields.filter { !it.nullable }
            addDefaultConstructor(javaType, requiredFields.isEmpty())

            if (config.javaGenerateAllConstructor) {
                if (fields.isNotEmpty() && fields.size < 256) {
                    addParameterizedConstructor(fields, javaType)
                }

                if (requiredFields.isNotEmpty() && requiredFields.size < fields.size && requiredFields.size < 256) {
                    addParameterizedConstructor(requiredFields, javaType)
                }
            }
        } else {
            addDefaultConstructor(javaType, true)

            if (config.javaGenerateAllConstructor && fields.isNotEmpty() && fields.size < 256) {
                addParameterizedConstructor(fields, javaType)
            }
        }

        addToString(fields, javaType)

        addEquals(javaType)
        addHashcode(javaType)
        addBuilder(name, fields, javaType)

        val javaFile = JavaFile.builder(packageName, javaType.build()).build()

        return CodeGenResult(javaDataTypes = listOf(javaFile))
    }

    internal fun generateInterface(
        name: String,
        superInterfaces: List<Type<*>>,
        fields: List<Field>,
    ): CodeGenResult {
        val javaType =
            TypeSpec
                .interfaceBuilder(name)
                .addOptionalGeneratedAnnotation(config)
                .addModifiers(Modifier.PUBLIC)

        if (config.generateJSpecifyAnnotations) {
            javaType.addAnnotation(jspecifyNullMarkedAnnotation())
        }

        superInterfaces.forEach {
            javaType.addSuperinterface(typeUtils.findJavaInterfaceName((it as TypeName).name, packageName))
        }

        fields.forEach {
            addAbstractGetter(it.type, it, javaType)
        }

        val javaFile = JavaFile.builder(packageName, javaType.build()).build()

        return CodeGenResult(javaInterfaces = listOf(javaFile))
    }

    private fun addHashcode(javaType: TypeSpec.Builder) {
        val builtType = javaType.build()
        if (builtType.fieldSpecs().isEmpty()) {
            return
        }
        val methodBuilder =
            MethodSpec
                .methodBuilder("hashCode")
                .addAnnotation(Override::class.java)
                .addModifiers(Modifier.PUBLIC)
                .returns(JavaTypeName.INT)

        methodBuilder.addStatement(
            "return \$T.hash(\$L)",
            Objects::class.java,
            builtType.fieldSpecs().joinToString(", ") { it.name() },
        )
        javaType.addMethod(methodBuilder.build())
    }

    private fun addEquals(javaType: TypeSpec.Builder) {
        val builtType = javaType.build()
        if (builtType.fieldSpecs().isEmpty()) {
            return
        }

        val methodBuilder =
            MethodSpec
                .methodBuilder("equals")
                .addAnnotation(Override::class.java)
                .addModifiers(Modifier.PUBLIC)
                .returns(JavaTypeName.BOOLEAN)
                .addParameter(ClassName.OBJECT, "o")

        methodBuilder.addStatement("if (this == o) return true")
        methodBuilder.addStatement("if (o == null || getClass() != o.getClass()) return false")
        methodBuilder.addStatement("\$L that = (\$L) o", builtType.name(), builtType.name())
        methodBuilder.addStatement(
            "return \$L",
            CodeBlock.join(
                builtType.fieldSpecs().map { field ->
                    if (field.type().isPrimitive) {
                        CodeBlock.of("\$L == that.\$L", field.name(), field.name())
                    } else {
                        CodeBlock.of("\$T.equals(\$L, that.\$L)", Objects::class.java, field.name(), field.name())
                    }
                },
                " &&\n",
            ),
        )
        javaType.addMethod(methodBuilder.build())
    }

    private fun addToString(
        fieldDefinitions: List<Field>,
        javaType: TypeSpec.Builder,
    ) {
        val builtType = javaType.build()
        val methodBuilder =
            MethodSpec
                .methodBuilder("toString")
                .addAnnotation(Override::class.java)
                .addModifiers(Modifier.PUBLIC)
                .returns(String::class.java)

        val toStringBody =
            CodeBlock
                .builder()
                .add("return \"\$L{", builtType.name())
        for ((idx, fieldDef) in fieldDefinitions.withIndex()) {
            if (fieldDef.directives.any { it.name == "sensitive" }) {
                toStringBody.add("\$L='*****'", fieldDef.name)
            } else {
                toStringBody.add("\$L='\" + \$L + \"'", fieldDef.name, javaReservedKeywordSanitizer.sanitize(fieldDef.name))
            }
            if (idx != fieldDefinitions.lastIndex) {
                toStringBody.add(", ")
            }
        }
        toStringBody.add("}\";")

        methodBuilder.addCode(toStringBody.build())
        javaType.addMethod(methodBuilder.build())
    }

    private fun addParameterizedConstructor(
        fieldDefinitions: List<Field>,
        javaType: TypeSpec.Builder,
    ) {
        val constructorBuilder = MethodSpec.constructorBuilder()
        for (fieldDefinition in fieldDefinitions) {
            val sanitizedName = javaReservedKeywordSanitizer.sanitize(fieldDefinition.name)
            val parameterBuilder = ParameterSpec.builder(fieldDefinition.type, sanitizedName)

            if (config.generateJSpecifyAnnotations && fieldDefinition.nullable) {
                parameterBuilder.addAnnotation(jspecifyNullableAnnotation())
            }

            if (fieldDefinition.directives.isNotEmpty()) {
                val (annotations, _) = applyDirectivesJava(fieldDefinition.directives, config)
                val parameterAnnotations = annotations[SiteTarget.PARAM.name]
                if (parameterAnnotations != null) {
                    parameterBuilder.addAnnotations(parameterAnnotations)
                }
            }
            constructorBuilder
                .addParameter(parameterBuilder.build())
                .addModifiers(Modifier.PUBLIC)
            if (fieldDefinition.trackFieldSet) {
                constructorBuilder.addStatement("this.\$N = Optional.ofNullable(\$N)", sanitizedName, sanitizedName)
            } else {
                constructorBuilder.addStatement("this.\$N = \$N", sanitizedName, sanitizedName)
            }
        }
        javaType.addMethod(constructorBuilder.build())
    }

    private fun addDefaultConstructor(
        javaType: TypeSpec.Builder,
        visible: Boolean,
    ) {
        val visbilityModifier =
            if (visible) {
                Modifier.PUBLIC
            } else {
                Modifier.PRIVATE
            }
        javaType.addMethod(MethodSpec.constructorBuilder().addModifiers(visbilityModifier).build())
    }

    private fun addInterface(
        type: String,
        javaType: TypeSpec.Builder,
    ) {
        val interfaceTypeMappedName: String? = config.typeMapping[type]
        val interfaceName: ClassName =
            if (interfaceTypeMappedName ==
                null
            ) {
                ClassName.get(packageName, type)
            } else {
                ClassName.bestGuess(interfaceTypeMappedName)
            }

        javaType.addSuperinterface(interfaceName)
    }

    private fun addField(
        fieldDefinition: Field,
        javaType: TypeSpec.Builder,
        annotateField: Boolean,
    ) {
        var fieldType = fieldDefinition.type
        if (fieldDefinition.trackFieldSet) {
            fieldType = ParameterizedTypeName.get(ClassName.get(Optional::class.java), fieldType)
        }

        val sanitizedName = javaReservedKeywordSanitizer.sanitize(fieldDefinition.name)
        val fieldBuilder =
            FieldSpec
                .builder(fieldType, sanitizedName)
                .addModifiers(Modifier.PRIVATE)

        if (config.generateJSpecifyAnnotations && annotateField && fieldDefinition.nullable) {
            fieldBuilder.addAnnotation(jspecifyNullableAnnotation())
        }

        if (fieldDefinition.initialValue != null) {
            if (fieldDefinition.trackFieldSet) {
                fieldBuilder.initializer("Optional.of(\$L)", fieldDefinition.initialValue)
            } else {
                fieldBuilder.initializer(fieldDefinition.initialValue)
            }
        }

        if (fieldDefinition.description != null) {
            fieldBuilder.addJavadoc("\$L", javaDocEscaper.escape(fieldDefinition.description.content))
        }

        if (fieldDefinition.directives.isNotEmpty()) {
            val (annotations, comments) = applyDirectivesJava(fieldDefinition.directives, config)
            if (!comments.isNullOrBlank()) {
                fieldBuilder.addJavadoc("\$L", javaDocEscaper.escape(comments))
            }
            for ((key, value) in annotations) {
                when (SiteTarget.valueOf(key)) {
                    SiteTarget.FIELD -> fieldBuilder.addAnnotations(value)
                    SiteTarget.GET, SiteTarget.SET, SiteTarget.SETPARAM, SiteTarget.PARAM -> continue
                    else -> fieldBuilder.addAnnotations(value)
                }
            }
        }

        javaType.addField(fieldBuilder.build())
    }

    private fun addGetterAndSetter(
        fieldDefinition: Field,
        javaType: TypeSpec.Builder,
    ) {
        val returnType = fieldDefinition.type
        val getterPrefix =
            if (returnType == JavaTypeName.BOOLEAN &&
                config.generateIsGetterForPrimitiveBooleanFields
            ) {
                "is"
            } else {
                "get"
            }
        val getterName =
            typeUtils.transformIfDefaultClassMethodExists(
                "${getterPrefix}${fieldDefinition.name[0].uppercase()}${fieldDefinition.name.substring(1)}",
                TypeUtils.GET_CLASS,
            )

        val getterMethodBuilder = MethodSpec.methodBuilder(getterName).addModifiers(Modifier.PUBLIC).returns(returnType)

        if (config.generateJSpecifyAnnotations && fieldDefinition.nullable) {
            getterMethodBuilder.addAnnotation(jspecifyNullableAnnotation())
        }

        val sanitizedName = javaReservedKeywordSanitizer.sanitize(fieldDefinition.name)
        if (fieldDefinition.trackFieldSet) {
            getterMethodBuilder.addStatement("return \$N == null ? null : \$N.orElse(null)", sanitizedName, sanitizedName)
        } else {
            getterMethodBuilder.addStatement("return \$N", sanitizedName)
        }
        if (fieldDefinition.overrideGetter) {
            getterMethodBuilder.addAnnotation(Override::class.java)
        }

        if (fieldDefinition.description != null) {
            getterMethodBuilder.addJavadoc("\$L", javaDocEscaper.escape(fieldDefinition.description.content))
        }

        val setterName =
            typeUtils.transformIfDefaultClassMethodExists(
                "set${fieldDefinition.name[0].uppercase()}${fieldDefinition.name.substring(1)}",
                TypeUtils.SET_CLASS,
            )
        val parameterBuilder = ParameterSpec.builder(returnType, javaReservedKeywordSanitizer.sanitize(fieldDefinition.name))

        if (config.generateJSpecifyAnnotations && fieldDefinition.nullable) {
            parameterBuilder.addAnnotation(jspecifyNullableAnnotation())
        }

        val setterMethodBuilder =
            MethodSpec
                .methodBuilder(setterName)
                .addModifiers(Modifier.PUBLIC)

        if (fieldDefinition.trackFieldSet) {
            if (fieldDefinition.nullable) {
                setterMethodBuilder.addStatement(
                    "this.\$N = Optional.ofNullable(\$N)",
                    sanitizedName,
                    sanitizedName,
                )
            } else {
                setterMethodBuilder.addStatement(
                    "this.\$N = Optional.of(\$N)",
                    sanitizedName,
                    sanitizedName,
                )
            }
        } else {
            setterMethodBuilder.addStatement(
                "this.\$N = \$N",
                sanitizedName,
                sanitizedName,
            )
        }

        if (fieldDefinition.directives.isNotEmpty()) {
            val (annotations, _) = applyDirectivesJava(fieldDefinition.directives, config)
            for ((key, value) in annotations) {
                when (SiteTarget.valueOf(key)) {
                    SiteTarget.GET -> getterMethodBuilder.addAnnotations(value)
                    SiteTarget.SET -> setterMethodBuilder.addAnnotations(value)
                    SiteTarget.SETPARAM -> parameterBuilder.addAnnotations(value)
                    else -> continue
                }
            }
        }
        setterMethodBuilder.addParameter(parameterBuilder.build())

        javaType.addMethod(getterMethodBuilder.build())
        javaType.addMethod(setterMethodBuilder.build())
        if (fieldDefinition.trackFieldSet) {
            val hasFieldMethodName =
                typeUtils.transformIfDefaultClassMethodExists(
                    "has${fieldDefinition.name[0].uppercase()}${fieldDefinition.name.substring(1)}",
                    TypeUtils.SET_CLASS,
                )
            val hasFieldMethodBuilder =
                MethodSpec
                    .methodBuilder(hasFieldMethodName)
                    .returns(JavaTypeName.BOOLEAN)
                    .addModifiers(Modifier.PUBLIC)
                    .addStatement(
                        "return \$N != null",
                        sanitizedName,
                    )
            javaType.addMethod(hasFieldMethodBuilder.build())
        }
    }

    private fun addAbstractGetter(
        returnType: JavaTypeName,
        fieldDefinition: Field,
        javaType: TypeSpec.Builder,
    ) {
        val getterPrefix = if (returnType == JavaTypeName.BOOLEAN && config.generateIsGetterForPrimitiveBooleanFields) "is" else "get"
        val getterName = "${getterPrefix}${fieldDefinition.name[0].uppercase()}${fieldDefinition.name.substring(1)}"
        val methodBuilder =
            MethodSpec
                .methodBuilder(getterName)
                .addModifiers(Modifier.PUBLIC, Modifier.ABSTRACT)
                .returns(returnType)

        if (config.generateJSpecifyAnnotations && fieldDefinition.nullable) {
            methodBuilder.addAnnotation(jspecifyNullableAnnotation())
        }

        javaType.addMethod(methodBuilder.build())
    }

    private fun addBuilder(
        name: String,
        fieldDefinitions: List<Field>,
        javaType: TypeSpec.Builder,
    ) {
        val className = ClassName.get(packageName, name)

        val buildMethod =
            MethodSpec
                .methodBuilder("build")
                .addModifiers(Modifier.PUBLIC)
                .returns(className)
                .addStatement("\$T result = new \$T()", className, className)

        val builderClassName = className.nestedClass("Builder")
        val newBuilderMethod =
            MethodSpec
                .methodBuilder("newBuilder")
                .returns(builderClassName)
                .addStatement("return new \$T()", builderClassName)
                .addModifiers(Modifier.PUBLIC, Modifier.STATIC)
                .build()

        javaType.addMethod(newBuilderMethod)

        val builderType =
            TypeSpec
                .classBuilder(builderClassName)
                .addOptionalGeneratedAnnotation(config)
                .addModifiers(Modifier.PUBLIC, Modifier.STATIC)

        for (fieldDefinition in fieldDefinitions) {
            val sanitizedName = javaReservedKeywordSanitizer.sanitize(fieldDefinition.name)
            buildMethod.addStatement("result.\$N = this.\$N", sanitizedName, sanitizedName)
        }

        buildMethod.addStatement("return result")
        builderType.addMethod(buildMethod.build())

        for (fieldDefinition in fieldDefinitions) {
            addField(fieldDefinition.copy(nullable = true), builderType, true)
            addBuilderMethod(fieldDefinition, builderType, builderClassName)
        }

        javaType.addType(builderType.build())
    }

    private fun addBuilderMethod(
        fieldDefinition: Field,
        builderType: TypeSpec.Builder,
        builderClassName: ClassName,
    ) {
        val sanitizedName = javaReservedKeywordSanitizer.sanitize(fieldDefinition.name)
        val methodBuilder =
            MethodSpec
                .methodBuilder(sanitizedName)
                .addModifiers(Modifier.PUBLIC)
                .returns(builderClassName)

        if (fieldDefinition.description != null) {
            methodBuilder.addJavadoc("\$L", javaDocEscaper.escape(fieldDefinition.description.content))
        }

        if (fieldDefinition.trackFieldSet) {
            methodBuilder.addStatement(
                "this.\$N = Optional.ofNullable(\$N)",
                sanitizedName,
                sanitizedName,
            )
        } else {
            methodBuilder.addStatement(
                "this.\$N = \$N",
                sanitizedName,
                sanitizedName,
            )
        }

        methodBuilder.addStatement("return this")

        val parameterBuilder = ParameterSpec.builder(fieldDefinition.type, sanitizedName)
        if (config.generateJSpecifyAnnotations && fieldDefinition.nullable) {
            parameterBuilder.addAnnotation(jspecifyNullableAnnotation())
        }

        methodBuilder.addParameter(parameterBuilder.build())

        builderType.addMethod(methodBuilder.build())
    }
}
