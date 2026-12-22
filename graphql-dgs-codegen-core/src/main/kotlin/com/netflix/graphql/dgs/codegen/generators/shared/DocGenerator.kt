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
import com.netflix.graphql.dgs.codegen.CodeGenResult
import com.netflix.graphql.dgs.codegen.SchemaIndex
import com.netflix.graphql.dgs.codegen.findTypeDefinition
import graphql.language.*
import graphql.parser.Parser
import graphql.schema.idl.TypeUtil
import kotlinx.serialization.json.*
import java.math.BigDecimal
import java.math.BigInteger

class DocGenerator internal constructor(
    config: CodeGenConfig,
    private val schemaIndex: SchemaIndex,
) {
    constructor(config: CodeGenConfig, document: Document) : this(config, SchemaIndex(document))

    private val document = schemaIndex.document
    private val gqlParser = Parser()

    fun generate(definition: Definition<*>): CodeGenResult {
        if (definition !is ObjectTypeDefinition) {
            return CodeGenResult.EMPTY
        }

        val docFiles: MutableList<DocFileSpec> = mutableListOf()

        if (OperationDefinition.Operation.QUERY in schemaIndex.operationTypes[definition.name].orEmpty()) {
            definition.fieldDefinitions.forEach {
                val markdownText = getFieldDefinitionMarkdown(it, definition)
                docFiles += DocFileSpec.get("${definition.name}.${it.name}", markdownText)
            }
        }

        if (definition.directivesByName["key"] != null) {
            val entitiesMarkdown: String? = getEntitiesMarkdown(definition)
            if (entitiesMarkdown != null) {
                docFiles += DocFileSpec.get("Entities.${definition.name}", entitiesMarkdown)
            }
        }

        return CodeGenResult(docFiles = docFiles)
    }

    private fun getFieldDefinitionMarkdown(
        field: FieldDefinition,
        definition: ObjectTypeDefinition,
    ): String =
        """
            |# ${definition.name}.${field.name}: ${AstPrinter.printAst(field.type)}
            ${if (field.inputValueDefinitions.size > 0) {
            """     
            |## Arguments
            || Name | Description | Required | Type |
            || :--- | :---------- | :------: | :--: |
            ${field.inputValueDefinitions.map {
                """
                || ${it.name} | ${it.description?.getContent()?.replace(
                    "|",
                    "\\|",
                ) ?: ""} | ${if (it.type is NonNullType) "✅" else "Optional"} | ${AstPrinter.printAst(it.type)} |
                """.trimIndent()
            }.joinToString("\n")}
            """
        } else {
            ""
        }}
            |## Example
            |```graphql
            |${getExampleQuery(field)?.split("\n")?.joinToString("\n|")}
            |```
        """.trimMargin()

    private fun getEntitiesMarkdown(definition: Definition<*>): String? {
        if (definition is ObjectTypeDefinition) {
            return """
                |# ${definition.name} - Federated Entities Query
                |### Query
                |```graphql
                |${getExampleEntitiesQuery(definition)?.split("\n")?.joinToString("\n|")}
                |```
                |
                |### Variables
                |```json
                |${getExampleEntitiesQueryVariables(definition)?.split("\n")?.joinToString("\n|")}
                |```
                """.trimMargin()
        }

        return null
    }

    private fun getExampleQuery(definition: FieldDefinition): String? {
        val selectionSet: List<String> = getSelectionSet(definition.type.findTypeDefinition(schemaIndex))
        val gql: String =
            """
            {
                ${definition.name}${if (definition.inputValueDefinitions.size > 0) {
                "(${definition.inputValueDefinitions.map{
                    "${it.name}: ${getMockGQLValueAsAST(
                        it.type,
                    )}"
                }.joinToString(", ")})"
            } else {
                ""
            }} ${if (selectionSet.size > 0) "{${selectionSet.joinToString("\n")}}" else ""}
            }
            """.trimIndent()
        return AstPrinter.printAst(gqlParser.parseDocument(gql))
    }

    private fun getExampleEntitiesQuery(definition: ObjectTypeDefinition): String? {
        val gql: String =
            """
            query(${'$'}representations: [_Any!]!) {
                entities(representations: ${'$'}representations) { 
                    ... on ${definition.name} {
                        ${definition.fieldDefinitions.map {
                val selectionSet: List<String> = getSelectionSet(it.type.findTypeDefinition(schemaIndex))
                """
                            ${it.name}${if (it.inputValueDefinitions.size > 0) {
                    "(${it.inputValueDefinitions.map{
                        "${it.name}: ${getMockGQLValueAsAST(
                            it.type,
                        )}"
                    }.joinToString(", ")})"
                } else {
                    ""
                }} ${if (selectionSet.size > 0) "{${selectionSet.joinToString("\n")}}" else ""}
                        """
            }.joinToString("\n")}
                    }
                }
            }
            """.trimIndent()
        return AstPrinter.printAst(gqlParser.parseDocument(gql))
    }

    private fun getExampleEntitiesQueryVariables(definition: ObjectTypeDefinition): String? {
        val representations: MutableList<JsonElement> = mutableListOf()

        val fieldsArgument: Argument =
            definition.getDirectives("key")?.get(0)?.getArgument("fields")
                ?: return null

        if (fieldsArgument.value is StringValue) {
            val strValue: StringValue = fieldsArgument.value as StringValue
            val keyFieldsDoc: Document = gqlParser.parseDocument("query { ${strValue.value} }")

            keyFieldsDoc.definitions.filterIsInstance<OperationDefinition>().forEach { operationDefinition ->
                operationDefinition.selectionSet.selections.filterIsInstance<Field>().forEach {
                    val rootElement: JsonObject = getEntitiesSelectionSet(it, definition)
                    representations.add(rootElement)
                }
            }

            val json: Map<String, JsonElement> = mapOf("representations" to JsonArray(representations))
            return JsonObject(json).toString()
        }

        return null
    }

    private fun getEntitiesSelectionSet(
        field: Field,
        definition: Node<*>?,
    ): JsonObject {
        // Handle sub-selections recursively
        if (field.selectionSet != null) {
            val map =
                mapOf(
                    field.name to
                        JsonArray(
                            field.selectionSet.selections.filterIsInstance<Field>().map {
                                val nextDef: Node<*>? =
                                    if (definition is ObjectTypeDefinition) {
                                        definition.fieldDefinitions.first {
                                            it.name.equals(field.name)
                                        } as Node<*>
                                    } else {
                                        definition
                                    }
                                getEntitiesSelectionSet(it, nextDef)
                            },
                        ),
                )
            return JsonObject(map)
        }

        val fieldValue: Map<String, JsonElement>?

        if (definition is ObjectTypeDefinition) {
            val gqlValue: Value<*> = getMockGQLValue(definition.fieldDefinitions.first { it.name.equals(field.name) }?.type)
            val mockedValue: JsonElement = toJsonPrimitive(gqlValue)
            fieldValue =
                mapOf(
                    field.name to mockedValue,
                    "__typename" to JsonPrimitive(definition.name),
                )
        } else {
            fieldValue = mapOf(field.name to JsonPrimitive("foo"))
        }

        return JsonObject(fieldValue)
    }

    private fun getMockGQLValueAsAST(type: Type<*>?): String = AstPrinter.printAst(getMockGQLValue(type))

    private fun getMockGQLValue(type: Type<*>?): Value<*> = getMockGQLValue(type, emptySet()) ?: NullValue.of()

    private fun getMockGQLValue(
        type: Type<*>?,
        inputPath: Set<String>,
    ): Value<*>? {
        if (TypeUtil.isWrapped(type)) {
            return getMockGQLValue(TypeUtil.unwrapAll(type), inputPath)
        }

        if (type is TypeName) {
            return when (type.name) {
                "ID" -> {
                    StringValue("random12345")
                }

                "String" -> {
                    StringValue("randomString")
                }

                "Boolean" -> {
                    BooleanValue(true)
                }

                "Int" -> {
                    IntValue(BigInteger.valueOf(123456789))
                }

                "Float" -> {
                    FloatValue(BigDecimal.valueOf(12345.6789))
                }

                else -> {
                    getSchemaTypeMockValue(type, inputPath)
                }
            }
        }

        return NullValue.of()
    }

    private fun getSchemaTypeMockValue(
        type: TypeName,
        inputPath: Set<String>,
    ): Value<*>? {
        val typeDef: Definition<*>? =
            document.definitions?.firstOrNull {
                when (it) {
                    is EnumTypeDefinition -> it.name.equals(type.name)
                    is InputObjectTypeDefinition -> it.name.equals(type.name)
                    else -> false
                }
            }

        if (typeDef == null) {
            return NullValue.of()
        }

        if (typeDef is EnumTypeDefinition) {
            return EnumValue(typeDef.enumValueDefinitions.random().name)
        } else if (typeDef is InputObjectTypeDefinition) {
            if (type.name in inputPath) return null
            val path = inputPath + type.name
            val fields =
                typeDef.inputValueDefinitions.map { field ->
                    // Propagate a cycle through required fields until a list or nullable field can end it.
                    val fieldType = field.type
                    val value =
                        getMockGQLValue(fieldType, path) ?: when {
                            fieldType is ListType || (fieldType is NonNullType && fieldType.type is ListType) -> ArrayValue(emptyList())
                            fieldType !is NonNullType -> NullValue.of()
                            else -> return null
                        }
                    ObjectField(field.name, value)
                }
            return ObjectValue(fields)
        }

        return NullValue.of()
    }

    private fun getSelectionSet(typeDef: TypeDefinition<*>?): List<String> {
        if (typeDef is ObjectTypeDefinition) {
            return typeDef.fieldDefinitions.map {
                if (it.inputValueDefinitions.size >
                    0
                ) {
                    "${it.name}(${it.inputValueDefinitions.map{ "${it.name}: ${getMockGQLValueAsAST(it.type)}"}.joinToString(", ")})"
                } else {
                    it.name
                }
            }
        } else {
            return listOf()
        }
    }

    private fun toJsonPrimitive(input: Any?): JsonElement {
        if (input is NullValue) {
            return JsonNull
        } else if (input is FloatValue) {
            return JsonPrimitive(input.value)
        } else if (input is StringValue) {
            return JsonPrimitive(input.value)
        } else if (input is IntValue) {
            return JsonPrimitive(input.value)
        } else if (input is BooleanValue) {
            return JsonPrimitive(input.isValue)
        } else if (input is EnumValue) {
            return JsonPrimitive(input.name)
        } else if (input is ArrayValue) {
            val elements: List<JsonElement> = input.values.map { toJsonPrimitive(it) }
            return JsonArray(elements)
        } else if (input is ObjectValue) {
            return JsonObject(input.objectFields.map { it.name to toJsonPrimitive(it.value) }.toMap())
        }

        return JsonNull
    }
}
