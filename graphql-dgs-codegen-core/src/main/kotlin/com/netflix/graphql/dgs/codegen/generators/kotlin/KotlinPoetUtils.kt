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

package com.netflix.graphql.dgs.codegen.generators.kotlin

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.netflix.graphql.dgs.codegen.CodeGen
import com.netflix.graphql.dgs.codegen.CodeGenConfig
import com.netflix.graphql.dgs.codegen.JacksonVersion
import com.netflix.graphql.dgs.codegen.generators.shared.CodeGeneratorUtils.capitalized
import com.netflix.graphql.dgs.codegen.generators.shared.JAKARTA_GENERATED_ANNOTATION
import com.netflix.graphql.dgs.codegen.generators.shared.PackageParserUtil
import com.netflix.graphql.dgs.codegen.generators.shared.ParserConstants
import com.netflix.graphql.dgs.codegen.generators.shared.generatedDate
import com.netflix.graphql.dgs.codegen.generators.shared.parseMappedType
import com.squareup.kotlinpoet.*
import com.squareup.kotlinpoet.ParameterizedTypeName.Companion.parameterizedBy
import graphql.introspection.Introspection
import graphql.language.ArrayValue
import graphql.language.BooleanValue
import graphql.language.Description
import graphql.language.EnumValue
import graphql.language.FloatValue
import graphql.language.IntValue
import graphql.language.NullValue
import graphql.language.ObjectField
import graphql.language.ObjectValue
import graphql.language.StringValue
import graphql.language.Value
import java.lang.IllegalArgumentException

fun sanitizeKotlinIdentifier(name: String): String =
    if (name == "_") {
        "underscoreField_"
    } else {
        name
    }

/**
 * Kotlin names for GraphQL names declared together, such as the arguments of one field. A name that
 * [sanitizeKotlinIdentifier] replaces gets another trailing underscore for as long as the replacement
 * is the name of one of the others, so `_` and `underscoreField_` do not end up with the same name.
 * Names are compared capitalized, as the generated constants use them, so `_` doesn't take the
 * constant of an argument such as `UnderscoreField_` either.
 */
fun sanitizeKotlinIdentifiers(names: Collection<String>): Map<String, String> {
    val constantNames = names.mapTo(HashSet()) { it.capitalized() }
    return names.associateWith { name ->
        var kotlinName = sanitizeKotlinIdentifier(name)
        if (kotlinName != name) {
            while (kotlinName.capitalized() in constantNames) {
                kotlinName += "_"
            }
        }
        kotlinName
    }
}

/**
 * Generate a [JsonTypeInfo] annotation, which allows for Jackson
 * polymorphic type handling when deserializing from JSON.
 *
 * Example generated annotation:
 * ```
 * @JsonTypeInfo(
 *   use = JsonTypeInfo.Id.NAME,
 *   include = JsonTypeInfo.As.PROPERTY,
 *   property = "__typename")
 * ```
 */
fun jsonTypeInfoAnnotation(): AnnotationSpec =
    AnnotationSpec
        .builder(JsonTypeInfo::class)
        .addMember("use = %T.%L", JsonTypeInfo.Id::class, JsonTypeInfo.Id.NAME.name)
        .addMember("include = %T.%L", JsonTypeInfo.As::class, JsonTypeInfo.As.PROPERTY.name)
        .addMember("property = %S", Introspection.TypeNameMetaFieldDef.name)
        .build()

/**
 * Generate a [JsonTypeInfo] annotation, to explicitly disable
 * polymorphic type handling. This is mostly useful as a workaround
 * for cases where a user attempts to deserialize to a concrete type
 * from JSON that does not include the type id.
 *
 * **See also:** [Jackson issue](https://github.com/FasterXML/jackson-databind/issues/2968)
 *
 * Example generated annotation:
 * ```
 * @JsonTypeInfo(use = JsonTypeInfo.Id.NONE)
 * ```
 */
fun disableJsonTypeInfoAnnotation(): AnnotationSpec =
    AnnotationSpec
        .builder(JsonTypeInfo::class)
        .addMember("use = %T.%L", JsonTypeInfo.Id::class, JsonTypeInfo.Id.NONE.name)
        .build()

/**
 * Generate a [JsonSubTypes] annotation for the supplied class names.
 *
 * Example generated annotation:
 *
 * ```
 *  @JsonSubTypes(value = [
 *    JsonSubTypes.Type(value = Movie::class, name = "Movie"),
 *    JsonSubTypes.Type(value = Actor::class, name = "Actor")
 *  ])
 *  ```
 */
fun jsonSubTypesAnnotation(subTypes: Collection<ClassName>): AnnotationSpec {
    val subTypeAnnotations =
        subTypes.map { type ->
            AnnotationSpec
                .builder(JsonSubTypes.Type::class)
                .addMember("value = %T::class", type)
                .addMember("name = %S", type.simpleName)
                .build()
        }

    val formatString =
        subTypes.joinToString(
            separator = ",\n",
            prefix = "value = [\n⇥",
            postfix = "⇤\n]",
        ) { "%L" }

    return AnnotationSpec
        .builder(JsonSubTypes::class)
        .addMember(formatString, *subTypeAnnotations.toTypedArray())
        .build()
}

/** Configured Jackson versions based on compile dependencies, defaulting to Jackson 2 when none are set. */
private fun jacksonVersionsOrDefault(config: CodeGenConfig): Set<JacksonVersion> =
    config.jacksonVersions.ifEmpty { setOf(JacksonVersion.JACKSON_2) }

private fun jsonDeserializeClassName(version: JacksonVersion): ClassName =
    when (version) {
        JacksonVersion.JACKSON_2 -> ClassName("com.fasterxml.jackson.databind.annotation", "JsonDeserialize")
        JacksonVersion.JACKSON_3 -> ClassName("tools.jackson.databind.annotation", "JsonDeserialize")
    }

private fun jsonPOJOBuilderClassName(version: JacksonVersion): ClassName =
    when (version) {
        JacksonVersion.JACKSON_2 -> ClassName("com.fasterxml.jackson.databind.annotation", "JsonPOJOBuilder")
        JacksonVersion.JACKSON_3 -> ClassName("tools.jackson.databind.annotation", "JsonPOJOBuilder")
    }

/**
 * Generate `@JsonDeserialize` annotations for the builder class, one per configured Jackson version.
 * Jackson 2 lives in `com.fasterxml.jackson.databind.annotation`; Jackson 3 in `tools.jackson.databind.annotation`.
 *
 * Example generated annotation:
 * ```
 * @JsonDeserialize(builder = Movie.Builder::class)
 * ```
 */
fun jsonDeserializeAnnotations(
    config: CodeGenConfig,
    builderType: ClassName,
): List<AnnotationSpec> =
    jacksonVersionsOrDefault(config).map { version ->
        AnnotationSpec
            .builder(jsonDeserializeClassName(version))
            .addMember("builder = %T::class", builderType)
            .build()
    }

/**
 * Generate `@JsonPOJOBuilder` annotations for the builder class, one per configured Jackson version.
 * Jackson 2 lives in `com.fasterxml.jackson.databind.annotation`; Jackson 3 in `tools.jackson.databind.annotation`.
 *
 * Example generated annotation:
 * ```
 * @JsonPOJOBuilder
 * ```
 */
fun jsonBuilderAnnotations(config: CodeGenConfig): List<AnnotationSpec> =
    jacksonVersionsOrDefault(config).map { version ->
        AnnotationSpec.builder(jsonPOJOBuilderClassName(version)).build()
    }

/**
 * Generate a [JvmName] annotation for a kotlin property.
 *
 * Example generated annotation:
 * ```
 * @JvmName("getIsRequired")
 * ```
 */
fun jvmNameAnnotation(name: String): AnnotationSpec =
    AnnotationSpec
        .builder(JvmName::class)
        .useSiteTarget(AnnotationSpec.UseSiteTarget.GET)
        .addMember("%S", "get${name.capitalized()}")
        .build()

/**
 * Generate a [Suppress] annotation for a kotlin property.
 * See: https://youtrack.jetbrains.com/issue/KT-31420
 *
 * Example generated annotation:
 * ```
 * @Suppress("INAPPLICABLE_JVM_NAME")
 * ```
 */
fun suppressInapplicableJvmNameAnnotation(): AnnotationSpec =
    AnnotationSpec
        .builder(Suppress::class)
        .addMember("%S", "INAPPLICABLE_JVM_NAME")
        .build()

private fun generatedAnnotation(
    packageName: String,
    generateDate: Boolean,
    generatedAnnotationType: String?,
): AnnotationSpec {
    if (generatedAnnotationType == null) {
        return AnnotationSpec
            .builder(ClassName(packageName, "Generated"))
            .build()
    }

    val builder = AnnotationSpec.builder(ClassName.bestGuess(generatedAnnotationType))

    if (generatedAnnotationType == JAKARTA_GENERATED_ANNOTATION) {
        builder.addMember("value = [%S]", CodeGen::class.qualifiedName!!)
        if (generateDate) {
            builder.addMember("date = %S", generatedDate)
        }
    }

    return builder.build()
}

/**
 * Generate a [JsonProperty] annotation for the supplied
 * field name.
 *
 * Example generated annotation:
 * ```
 * @JsonProperty("fieldName")
 * ```
 */
fun jsonPropertyAnnotation(name: String): AnnotationSpec =
    AnnotationSpec
        .builder(JsonProperty::class)
        .addMember("%S", name)
        .build()

fun deprecatedAnnotation(reason: String): AnnotationSpec {
    // TODO support for level
    val replace = reason.substringAfter(ParserConstants.REPLACE_WITH_STR, "")
    val builder: AnnotationSpec.Builder =
        AnnotationSpec
            .builder(Deprecated::class)
            .addMember(
                "${ParserConstants.MESSAGE}${ParserConstants.ASSIGNMENT_OPERATOR}%S",
                reason.substringBefore(ParserConstants.REPLACE_WITH_STR),
            )
    if (replace.isNotEmpty()) {
        builder.addMember(
            CodeBlock.of(
                "${ParserConstants.REPLACE_WITH}${ParserConstants.ASSIGNMENT_OPERATOR}%M(%S)",
                MemberName("kotlin", ParserConstants.REPLACE_WITH_CLASS),
                reason.substringAfter(ParserConstants.REPLACE_WITH_STR),
            ),
        )
    }
    return builder.build()
}

/**
 * Generate a [JsonIgnoreProperties] annotation for the supplied
 * property name.
 *
 * Example generated annotation:
 * ```
 * @JsonIgnoreProperties("__typename")
 * ```
 */
fun jsonIgnorePropertiesAnnotation(name: String): AnnotationSpec =
    AnnotationSpec
        .builder(JsonIgnoreProperties::class)
        .addMember("%S", name)
        .build()

fun Description.sanitizeKdoc(): String = this.content.lineSequence().joinToString("\n")

internal fun parseMappedKotlinType(mappedType: String): TypeName =
    parseMappedType(
        mappedType = mappedType,
        toTypeName = String::toKtTypeName,
        parameterize = { (it.first as ClassName).parameterizedBy(it.second) },
        onCloseBracketCallBack = { current, typeString ->
            if (typeString.trim() == "?") {
                val last = current.second.removeLast()
                current.second.add(last.copy(nullable = true))
            } else {
                current.second.add(typeString.toKtTypeName(true))
            }
        },
    )

fun String.toKtTypeName(isGenericParam: Boolean = false): TypeName {
    val normalizedClassName = this.trim()

    return when {
        normalizedClassName == "*" && isGenericParam -> STAR
        normalizedClassName.endsWith("?") -> ktTypeClassBestGuess(normalizedClassName.dropLast(1)).copy(nullable = true)
        else -> ktTypeClassBestGuess(normalizedClassName)
    }
}

private fun ktTypeClassBestGuess(name: String): ClassName =
    when (name) {
        STRING.simpleName -> STRING
        INT.simpleName -> INT
        LONG.simpleName -> LONG
        CHAR.simpleName -> CHAR
        FLOAT.simpleName -> FLOAT
        DOUBLE.simpleName -> DOUBLE
        CHAR_SEQUENCE.simpleName -> CHAR_SEQUENCE
        BOOLEAN.simpleName -> BOOLEAN
        ANY.simpleName -> ANY
        SHORT.simpleName -> SHORT
        NUMBER.simpleName -> NUMBER
        LIST.simpleName -> LIST
        SET.simpleName -> SET
        MAP.simpleName -> MAP
        "BigDecimal" -> ClassName("java.math", "BigDecimal")
        MUTABLE_LIST.simpleName -> MUTABLE_LIST
        MUTABLE_SET.simpleName -> MUTABLE_SET
        MUTABLE_MAP.simpleName -> MUTABLE_MAP
        BYTE_ARRAY.simpleName -> BYTE_ARRAY
        CHAR_ARRAY.simpleName -> CHAR_ARRAY
        SHORT_ARRAY.simpleName -> SHORT_ARRAY
        INT_ARRAY.simpleName -> INT_ARRAY
        LONG_ARRAY.simpleName -> LONG_ARRAY
        FLOAT_ARRAY.simpleName -> FLOAT_ARRAY
        DOUBLE_ARRAY.simpleName -> DOUBLE_ARRAY
        else -> ClassName.bestGuess(name)
    }

/**
 * Creates custom annotation from arguments
 * name -> Name of the class to be annotated. It will contain className with oor without the package name (Mandatory)
 * type -> The type of operation intended with this annotation. This value is also used to look up if there is any default packages associated with this annotation in the config
 * inputs -> These are the input parameters needed for the annotation. If empty no inputs will be present for the annotation
 * target -> The site target where the annotation should be applied. If no site target is present annotation will not contain any site targets
 */
fun customAnnotation(
    annotationArgumentMap: MutableMap<String, Value<Value<*>>>,
    config: CodeGenConfig,
): AnnotationSpec {
    if (annotationArgumentMap.isEmpty() ||
        !annotationArgumentMap.containsKey(ParserConstants.NAME) ||
        annotationArgumentMap[ParserConstants.NAME] is NullValue ||
        (annotationArgumentMap[ParserConstants.NAME] as StringValue).value.isEmpty()
    ) {
        throw IllegalArgumentException("Invalid annotate directive")
    }
    val (packageName, simpleName) =
        PackageParserUtil.getAnnotationPackage(
            config,
            (annotationArgumentMap[ParserConstants.NAME] as StringValue).value,
            if (annotationArgumentMap.containsKey(ParserConstants.TYPE) &&
                annotationArgumentMap[ParserConstants.TYPE] !is NullValue
            ) {
                (annotationArgumentMap[ParserConstants.TYPE] as StringValue).value
            } else {
                null
            },
        )
    val className = ClassName(packageName = packageName, simpleNames = listOf(simpleName))
    val annotation: AnnotationSpec.Builder = AnnotationSpec.builder(className)
    if (annotationArgumentMap.containsKey(ParserConstants.SITE_TARGET)) {
        annotation.useSiteTarget(
            AnnotationSpec.UseSiteTarget.valueOf((annotationArgumentMap[ParserConstants.SITE_TARGET] as StringValue).value.uppercase()),
        )
    }
    if (annotationArgumentMap.containsKey(ParserConstants.INPUTS)) {
        val codeBlocks: List<CodeBlock> =
            parseInputs(
                config,
                annotationArgumentMap[ParserConstants.INPUTS] as ObjectValue,
                (annotationArgumentMap[ParserConstants.NAME] as StringValue).value,
            )
        codeBlocks.forEach { codeBlock ->
            annotation.addMember(codeBlock)
        }
    }
    return annotation.build()
}

/**
 * Generates the code block containing the parameters of an annotation in the format key = value
 */
private fun generateCode(
    config: CodeGenConfig,
    value: Value<Value<*>>,
    annotationName: String,
    prefix: String = "",
    type: String = "",
): CodeBlock =
    when (value) {
        is BooleanValue -> {
            CodeBlock.of("$prefix%L", (value as BooleanValue).isValue)
        }

        is IntValue -> {
            CodeBlock.of("$prefix%L", (value as IntValue).value)
        }

        is StringValue -> {
            // If string value ends with .class and classImports mapping is provided, treat as Kotlin KClass
            val string = (value as StringValue).value
            if (string.endsWith(ParserConstants.CLASS_STRING)) {
                val className = string.dropLast(ParserConstants.CLASS_LENGTH)
                // Use annotationName and className in the PackagerParserUtil to get Class Package name.
                val classPackage = PackageParserUtil.getClassPackage(config, annotationName, className)
                if (classPackage.isNotEmpty()) {
                    CodeBlock.of("$prefix%T::class", ClassName(classPackage, className))
                } else {
                    CodeBlock.of("$prefix%S", string)
                }
            } else {
                CodeBlock.of("$prefix%S", string)
            }
        }

        is FloatValue -> {
            CodeBlock.of("$prefix%L", (value as FloatValue).value)
        }

        // In an enum value the prefix/type (key in the parameters map for the enum) is used to get the package name from the config
        is EnumValue -> {
            CodeBlock.of(
                "$prefix%M",
                MemberName(
                    // Use annotationName in the PackagerParserUtil to get Enum Package name.
                    if (prefix.isNotEmpty()) {
                        PackageParserUtil.getEnumPackage(
                            config,
                            annotationName,
                            prefix.substringBefore(ParserConstants.ASSIGNMENT_OPERATOR),
                        )
                    } else {
                        PackageParserUtil.getEnumPackage(config, annotationName, type.substringBefore(ParserConstants.ASSIGNMENT_OPERATOR))
                    },
                    (value as EnumValue).name,
                ),
            )
        }

        is ArrayValue -> {
            if ((value as ArrayValue).values.isEmpty()) {
                CodeBlock.of("[]")
            } else {
                CodeBlock.of(
                    "$prefix[%L]",
                    (value as ArrayValue).values.joinToString { v ->
                        generateCode(
                            config = config,
                            value = v,
                            annotationName = annotationName,
                            type = if (v is EnumValue) prefix else "",
                        ).toString()
                    },
                )
            }
        }

        else -> {
            CodeBlock.of("$prefix%L", value)
        }
    }

/**
 * Parses the inputs argument in the directive to get the input parameters of the annotation
 */
private fun parseInputs(
    config: CodeGenConfig,
    inputs: ObjectValue,
    annotationName: String,
): List<CodeBlock> {
    val objectFields: List<ObjectField> = inputs.objectFields
    return objectFields.fold(mutableListOf()) { codeBlocks, objectField ->
        codeBlocks.add(
            generateCode(
                config,
                objectField.value,
                annotationName,
                objectField.name + ParserConstants.ASSIGNMENT_OPERATOR,
            ),
        )
        codeBlocks
    }
}

fun FunSpec.Builder.addControlFlow(
    controlFlow: String,
    vararg args: Any,
    builder: FunSpec.Builder.() -> Unit,
): FunSpec.Builder {
    this.beginControlFlow(controlFlow, *args)
    builder.invoke(this)
    this.endControlFlow()
    return this
}

fun TypeSpec.Builder.addEnumConstants(enumSpecs: Iterable<TypeSpec>): TypeSpec.Builder =
    apply {
        enumSpecs.map { addEnumConstant(it.name!!, it) }
    }

fun TypeSpec.Builder.addOptionalGeneratedAnnotation(config: CodeGenConfig): TypeSpec.Builder =
    apply {
        if (config.addGeneratedAnnotation) {
            addAnnotation(
                generatedAnnotation(
                    config.packageName,
                    !config.disableDatesInGeneratedAnnotation,
                    config.generatedAnnotationType,
                ),
            )
        }
    }
