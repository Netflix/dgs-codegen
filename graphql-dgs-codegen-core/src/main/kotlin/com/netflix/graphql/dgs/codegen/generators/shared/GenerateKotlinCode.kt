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

package com.netflix.graphql.dgs.codegen.generators.shared

import com.netflix.graphql.dgs.codegen.CodeGenConfig
import com.netflix.graphql.dgs.codegen.generators.kotlin.KotlinTypeUtils
import com.squareup.kotlinpoet.*
import com.squareup.kotlinpoet.TypeName
import graphql.language.*

fun generateKotlinCode(
    value: Value<Value<*>>,
    type: TypeName,
    inputTypeDefinitions: Collection<InputObjectTypeDefinition>,
    config: CodeGenConfig,
    typeUtils: KotlinTypeUtils,
): CodeBlock =
    checkAndGetLocaleCodeBlock(value, type)
        ?: checkAndGetLongCodeBlock(value, type)
        ?: checkAndGetBigDecimalCodeBlock(value, type)
        ?: checkAndGetCurrencyCodeBlock(value, type)
        ?: checkAndGetMapCodeBlock(value, type, inputTypeDefinitions, config, typeUtils)
        ?: when (value) {
            is BooleanValue -> {
                CodeBlock.of("%L", value.isValue)
            }

            is IntValue -> {
                CodeBlock.of("%L", value.value)
            }

            is StringValue -> {
                CodeBlock.of("%S", value.value)
            }

            is FloatValue -> {
                CodeBlock.of("%L", value.value.toString())
            }

            is EnumValue -> {
                CodeBlock.of("%M", MemberName(type.className, value.name))
            }

            is ArrayValue -> {
                if (value.values.isEmpty()) {
                    CodeBlock.of("emptyList()")
                } else {
                    CodeBlock.of(
                        "listOf(%L)",
                        value.values.joinToString { v ->
                            generateKotlinCode(
                                v,
                                type.listElementType,
                                inputTypeDefinitions,
                                config,
                                typeUtils,
                            ).toString()
                        },
                    )
                }
            }

            is ObjectValue -> {
                val inputObjectDefinition =
                    inputTypeDefinitions.firstOrNull {
                        val expectedCanonicalClassName =
                            config.typeMapping[it.name] ?: "${config.packageNameTypes}.${it.name}"
                        expectedCanonicalClassName == type.className.canonicalName
                    } ?: error("$type cannot be created from $value, expected an input type or a Map")

                CodeBlock.of(
                    type.className.canonicalName + "(%L)",
                    value.objectFields.joinToString { objectProperty ->
                        val argumentType =
                            checkNotNull(inputObjectDefinition.inputValueDefinitions.find { it.name == objectProperty.name }) {
                                "Property \"${objectProperty.name}\" does not exist in input type \"${inputObjectDefinition.name}\""
                            }
                        "${objectProperty.name} = ${
                            generateKotlinCode(
                                objectProperty.value,
                                typeUtils.findReturnType(argumentType.type),
                                inputTypeDefinitions,
                                config,
                                typeUtils,
                            )
                        }"
                    },
                )
            }

            is NullValue -> {
                CodeBlock.of("null")
            }

            else -> {
                CodeBlock.of("%L", value)
            }
        }

private fun checkAndGetLocaleCodeBlock(
    value: Value<Value<*>>,
    type: TypeName,
): CodeBlock? =
    if (type.className.canonicalName == "java.util.Locale") {
        check(value is StringValue) {
            "$type cannot be created from $value, expected String value"
        }
        CodeBlock.of("%L", "Locale.forLanguageTag(\"${value.value}\")")
    } else {
        null
    }

private fun checkAndGetLongCodeBlock(
    value: Value<Value<*>>,
    type: TypeName,
): CodeBlock? =
    if (type.className.canonicalName == "kotlin.Long") {
        check(value is IntValue) { "$type cannot be created from $value, expected Int value" }
        CodeBlock.of("%LL", value.value)
    } else {
        null
    }

private fun checkAndGetBigDecimalCodeBlock(
    value: Value<Value<*>>,
    type: TypeName,
): CodeBlock? =
    if (type.className.canonicalName == "java.math.BigDecimal") {
        when (value) {
            is StringValue -> CodeBlock.of("%L", "java.math.BigDecimal(\"${value.value}\")")
            is IntValue -> CodeBlock.of("%L", "java.math.BigDecimal(${value.value})")
            is FloatValue -> CodeBlock.of("%L", "java.math.BigDecimal(${value.value})")
            else -> error("$type cannot be created from $value, expected String, Int or Float value")
        }
    } else {
        null
    }

private fun checkAndGetCurrencyCodeBlock(
    value: Value<Value<*>>,
    type: TypeName,
): CodeBlock? =
    if (type.className.canonicalName == "java.util.Currency") {
        when (value) {
            is StringValue -> CodeBlock.of("%L", "java.util.Currency.getInstance(\"${value.value}\")")
            else -> error("$type cannot be created from $value, expected String value")
        }
    } else {
        null
    }

private fun checkAndGetMapCodeBlock(
    value: Value<Value<*>>,
    type: TypeName,
    inputTypeDefinitions: Collection<InputObjectTypeDefinition>,
    config: CodeGenConfig,
    typeUtils: KotlinTypeUtils,
): CodeBlock? {
    if (value !is ObjectValue || !type.isMapLike) {
        return null
    }
    val isMutable = type.rawClassName?.canonicalName == MUTABLE_MAP.canonicalName
    if (value.objectFields.isEmpty()) {
        return CodeBlock.of(if (isMutable) "mutableMapOf()" else "emptyMap()")
    }
    val valueType = (type as? ParameterizedTypeName)?.typeArguments?.getOrNull(1) ?: ANY.copy(nullable = true)
    return CodeBlock.of(
        if (isMutable) "mutableMapOf(%L)" else "mapOf(%L)",
        value.objectFields
            .map {
                CodeBlock.of(
                    "%S to %L",
                    it.name,
                    generateKotlinCode(
                        it.value,
                        valueType,
                        inputTypeDefinitions,
                        config,
                        typeUtils,
                    ),
                )
            }.joinToCode(),
    )
}

private val TypeName.rawClassName: ClassName?
    get() =
        when (this) {
            is ClassName -> this
            is ParameterizedTypeName -> rawType
            else -> null
        }

private val TypeName.isMapLike: Boolean
    get() = rawClassName?.canonicalName in setOf(MAP.canonicalName, MUTABLE_MAP.canonicalName, ANY.canonicalName)

private val TypeName.listElementType: TypeName
    get() = if (this is ParameterizedTypeName && rawType.canonicalName == LIST.canonicalName) typeArguments[0] else this

private val TypeName.className: ClassName
    get() =
        when (this) {
            is ClassName -> this
            is ParameterizedTypeName -> typeArguments[0].className
            else -> TODO()
        }
