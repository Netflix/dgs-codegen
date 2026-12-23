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

import com.netflix.graphql.dgs.client.codegen.BaseSubProjectionNode
import com.netflix.graphql.dgs.client.codegen.GraphQLQuery
import com.netflix.graphql.dgs.codegen.CodeGenConfig
import com.netflix.graphql.dgs.codegen.CodeGenResult
import com.netflix.graphql.dgs.codegen.SchemaIndex
import com.netflix.graphql.dgs.codegen.filterIncludedInConfig
import com.netflix.graphql.dgs.codegen.filterSkipped
import com.netflix.graphql.dgs.codegen.findTypeDefinition
import com.netflix.graphql.dgs.codegen.generators.shared.CodeGeneratorUtils.capitalized
import com.netflix.graphql.dgs.codegen.generators.shared.SchemaExtensionsUtils.collectAllFieldDefinitions
import com.netflix.graphql.dgs.codegen.mergeCodeGenResults
import com.palantir.javapoet.ClassName
import com.palantir.javapoet.CodeBlock
import com.palantir.javapoet.FieldSpec
import com.palantir.javapoet.JavaFile
import com.palantir.javapoet.MethodSpec
import com.palantir.javapoet.ParameterSpec
import com.palantir.javapoet.ParameterizedTypeName
import com.palantir.javapoet.TypeSpec
import com.palantir.javapoet.TypeVariableName
import com.palantir.javapoet.WildcardTypeName
import graphql.introspection.Introspection.TypeNameMetaFieldDef
import graphql.language.Directive
import graphql.language.DirectivesContainer
import graphql.language.Document
import graphql.language.FieldDefinition
import graphql.language.InputValueDefinition
import graphql.language.InterfaceTypeDefinition
import graphql.language.ListType
import graphql.language.NonNullType
import graphql.language.ObjectTypeDefinition
import graphql.language.ScalarTypeDefinition
import graphql.language.StringValue
import graphql.language.Type
import graphql.language.TypeDefinition
import graphql.language.TypeName
import graphql.language.UnionTypeDefinition
import graphql.language.VariableDefinition
import java.lang.Deprecated
import java.util.Locale
import javax.lang.model.element.Modifier
import kotlin.Pair
import kotlin.String
import kotlin.let
import kotlin.to
import com.palantir.javapoet.TypeName as JavaTypeName

class ClientApiGenerator internal constructor(
    private val config: CodeGenConfig,
    private val schemaIndex: SchemaIndex,
) {
    constructor(config: CodeGenConfig, document: Document) : this(config, SchemaIndex(document))

    private enum class ProjectionKind { ROOT, PROJECTION, FRAGMENT, ENTITIES }

    private data class ProjectionSource(
        val kind: ProjectionKind,
        val type: String,
        val className: String,
    )

    private val claimedNames = mutableSetOf<String>()
    private val allClaimedNames = mutableSetOf<String>()
    private val builtSources = mutableSetOf<ProjectionSource>()
    private val deferredRoots = mutableListOf<Pair<TypeDefinition<*>, String>>()
    private val parentType = TypeVariableName.get("PARENT")
    private val rootType = TypeVariableName.get("ROOT")
    private val typeUtils = TypeUtils(getDatatypesPackageName(), config, schemaIndex)
    private val javaReservedKeywordSanitizer = JavaReservedKeywordSanitizer()
    private val javaDocEscaper = JavaDocEscaper()

    private fun projectionType(
        name: String,
        parent: JavaTypeName,
        root: JavaTypeName,
    ): ParameterizedTypeName = ParameterizedTypeName.get(ClassName.get(getPackageName(), name), parent, root)

    private fun selfType(name: String): ParameterizedTypeName = projectionType(name, parentType, rootType)

    fun generate(
        definition: ObjectTypeDefinition,
        methodNames: MutableSet<String>,
    ): CodeGenResult = generate(definition, methodNames, rootProjectionNames(listOf(definition))).merge(generateDeferredRoots())

    /**
     * Pass [rootProjectionNames] computed over every operation, or same-named fields returning different types collide.
     */
    internal fun generate(
        definition: ObjectTypeDefinition,
        methodNames: MutableSet<String>,
        rootProjectionNames: Map<Pair<String, String>, String>,
        queryClassNames: Map<Triple<String, String, String>, String> = queryClassNames(listOf(definition), methodNames),
    ): CodeGenResult {
        claimedNames.clear()
        val legacyNames = mutableSetOf<String>()
        return rootFields(definition)
            .map { field ->
                val javaFiles =
                    queryOperations(definition, field).map { operation ->
                        val legacyName = generateMethodName(field.name.capitalized(), operation.lowercase(), methodNames)
                        val className = queryClassNames[Triple(definition.name, operation, field.name)] ?: legacyName
                        createQueryClass(field, operation, className)
                    }

                val rootProjection =
                    field.type.findTypeDefinition(schemaIndex, true)?.let { typeDefinition ->
                        val className = rootProjectionNames.getValue(definition.name to field.name)
                        val legacyName = "${field.name.capitalized()}ProjectionRoot"
                        if (legacyNames.add(legacyName)) {
                            createRootProjection(typeDefinition, className)
                        } else {
                            deferredRoots.add(typeDefinition to className)
                            CodeGenResult.EMPTY
                        }
                    }
                        ?: CodeGenResult.EMPTY
                CodeGenResult(javaQueryTypes = javaFiles).merge(rootProjection)
            }.mergeCodeGenResults()
    }

    internal fun generateDeferredRoots(): CodeGenResult {
        claimedNames.clear()
        claimedNames.addAll(allClaimedNames)
        val result =
            deferredRoots
                .map { (type, name) -> createRootProjection(type, name) }
                .mergeCodeGenResults()
        deferredRoots.clear()
        return result
    }

    fun generateEntities(definitions: List<ObjectTypeDefinition>): CodeGenResult {
        if (config.skipEntityQueries) {
            return CodeGenResult.EMPTY
        }

        // generate for federation types, if present
        val federatedTypes = definitions.filter { it.hasDirective("key") }.distinctBy { it.name }
        if (federatedTypes.isNotEmpty()) {
            // create entities root projection
            return createEntitiesRootProjection(federatedTypes)
        }
        return CodeGenResult.EMPTY
    }

    private fun createQueryClass(
        it: FieldDefinition,
        operation: String,
        methodName: String,
    ): JavaFile {
        val setType = ClassName.get(Set::class.java)
        val stringType = ClassName.get(String::class.java)
        val setOfStringType = ParameterizedTypeName.get(setType, stringType)
        val listOfVariablesType =
            ParameterizedTypeName.get(
                ClassName.get(List::class.java),
                ClassName.get(VariableDefinition::class.java),
            )
        val mapOfStringsType = ParameterizedTypeName.get(ClassName.get(Map::class.java), stringType, stringType)

        val javaType =
            TypeSpec
                .classBuilder(methodName)
                .addOptionalGeneratedAnnotation(config)
                .addModifiers(Modifier.PUBLIC)
                .superclass(ClassName.get(GraphQLQuery::class.java))

        if (it.description != null) {
            javaType.addJavadoc("\$L", javaDocEscaper.escape(it.description.content))
        }

        val deprecatedClassDirective = getDeprecateDirective(it)
        if (deprecatedClassDirective != null) {
            javaType.addAnnotation(Deprecated::class.java)
            val deprecationReason = getDeprecatedReason(deprecatedClassDirective)
            if (deprecationReason != null) {
                javaType.addJavadoc("@deprecated \$L", javaDocEscaper.escape(deprecationReason))
            }
        }

        javaType.addMethod(
            MethodSpec
                .methodBuilder("getOperationName")
                .addModifiers(Modifier.PUBLIC)
                .returns(String::class.java)
                .addAnnotation(Override::class.java)
                .addStatement("return \$S", it.name)
                .build(),
        )

        val builderClass =
            TypeSpec
                .classBuilder("Builder")
                .addModifiers(Modifier.STATIC, Modifier.PUBLIC)
                .addOptionalGeneratedAnnotation(config)
                .addMethod(
                    MethodSpec
                        .methodBuilder("build")
                        .addModifiers(Modifier.PUBLIC)
                        .returns(ClassName.get("", methodName))
                        .addCode(
                            if (it.inputValueDefinitions.isNotEmpty()) {
                                """
                            |return new $methodName(${it.inputValueDefinitions.joinToString(
                                    ", ",
                                ) {
                                    javaReservedKeywordSanitizer.sanitize(
                                        it.name,
                                    )
                                }}, queryName, fieldsSet, variableReferences, variableDefinitions);
                            |         
                                """.trimMargin()
                            } else {
                                """
                            |return new $methodName(queryName);                                     
                                """.trimMargin()
                            },
                        ).build(),
                ).addField(
                    FieldSpec
                        .builder(
                            setOfStringType,
                            "fieldsSet",
                            Modifier.PRIVATE,
                        ).initializer("new \$T<>()", ClassName.get(HashSet::class.java))
                        .build(),
                ).addField(
                    FieldSpec
                        .builder(
                            mapOfStringsType,
                            "variableReferences",
                            Modifier.PRIVATE,
                            Modifier.FINAL,
                        ).initializer("new \$T<>()", ClassName.get(HashMap::class.java))
                        .build(),
                ).addField(
                    FieldSpec
                        .builder(
                            listOfVariablesType,
                            "variableDefinitions",
                            Modifier.PRIVATE,
                            Modifier.FINAL,
                        ).initializer("new \$T<>()", ClassName.get(ArrayList::class.java))
                        .build(),
                )

        val constructorBuilder =
            MethodSpec
                .constructorBuilder()
                .addModifiers(Modifier.PUBLIC)
        constructorBuilder.addStatement("super(\$S, queryName)", operation.lowercase())

        val legacyConstructorBuilder =
            MethodSpec
                .constructorBuilder()
                .addModifiers(Modifier.PUBLIC)
        legacyConstructorBuilder.addStatement("super(\$S, queryName)", operation.lowercase())

        it.inputValueDefinitions.forEach { inputValue ->
            val findReturnType = TypeUtils(getDatatypesPackageName(), config, schemaIndex).findReturnType(inputValue.type)
            val sanitizedInputName = javaReservedKeywordSanitizer.sanitize(inputValue.name)

            val deprecatedDirective = getDeprecateDirective(inputValue)
            val deprecationReason = deprecatedDirective?.let { it1 -> getDeprecatedReason(it1) }

            val methodBuilder =
                MethodSpec
                    .methodBuilder(sanitizedInputName)
                    .addParameter(findReturnType, sanitizedInputName)
                    .returns(ClassName.get("", "Builder"))
                    .addModifiers(Modifier.PUBLIC)
                    .addCode(
                        """
                    |this.$sanitizedInputName = $sanitizedInputName;
                    |this.fieldsSet.add("${inputValue.name}");
                    |return this;
                        """.trimMargin(),
                    )

            addDeprecationWarnings(deprecatedDirective, methodBuilder, inputValue, deprecationReason)
            builderClass
                .addMethod(methodBuilder.build())
                .addField(findReturnType, sanitizedInputName, Modifier.PRIVATE)

            val inputValueType = inputValue.type
            val typeForVariableDefinition = getVariableDefinitionType(inputValueType)
            val referenceMethodBuilder =
                MethodSpec
                    .methodBuilder(sanitizedInputName + "Reference")
                    .addParameter(stringType, "variableRef")
                    .returns(ClassName.get("", "Builder"))
                    .addModifiers(Modifier.PUBLIC)
                    .addCode(
                        """
                    |this.variableReferences.put("${inputValue.name}", variableRef);
                    |this.variableDefinitions.add(graphql.language.VariableDefinition.newVariableDefinition(variableRef, $typeForVariableDefinition).build());
                    |this.fieldsSet.add("${inputValue.name}");
                    |return this;
                        """.trimMargin(),
                    )

            addDeprecationWarnings(deprecatedDirective, referenceMethodBuilder, inputValue, deprecationReason)
            builderClass.addMethod(referenceMethodBuilder.build())

            constructorBuilder.addParameter(findReturnType, sanitizedInputName)
            legacyConstructorBuilder.addParameter(findReturnType, sanitizedInputName)

            if (findReturnType.isPrimitive) {
                val code =
                    """
                    |getInput().put("${inputValue.name}", $sanitizedInputName);
                    """.trimMargin()
                constructorBuilder.addCode(code)
                legacyConstructorBuilder.addCode(code)
            } else {
                val code =
                    """
                    |if ($sanitizedInputName != null || fieldsSet.contains("${inputValue.name}")) {
                    |    getInput().put("${inputValue.name}", $sanitizedInputName);
                    |}
                    """.trimMargin()
                constructorBuilder.addCode(code)
                legacyConstructorBuilder.addCode(code)
            }
        }

        if (it.inputValueDefinitions.isNotEmpty()) {
            constructorBuilder.addCode(
                """
                |
                |if(variableDefinitions != null) {
                |   getVariableDefinitions().addAll(variableDefinitions);
                |}
                |
                |if(variableReferences != null) {
                |   getVariableReferences().putAll(variableReferences);
                |}                      
                """.trimMargin(),
            )
        }

        val nameMethodBuilder =
            MethodSpec
                .methodBuilder("queryName")
                .addParameter(String::class.java, "queryName")
                .returns(ClassName.get("", "Builder"))
                .addModifiers(Modifier.PUBLIC)
                .addCode(
                    """
                |this.queryName = queryName;
                |return this;
                    """.trimMargin(),
                )

        builderClass
            .addField(FieldSpec.builder(String::class.java, "queryName", Modifier.PRIVATE).build())
            .addMethod(nameMethodBuilder.build())

        constructorBuilder.addParameter(String::class.java, "queryName")
        legacyConstructorBuilder.addParameter(String::class.java, "queryName")

        if (it.inputValueDefinitions.isNotEmpty()) {
            constructorBuilder.addParameter(setOfStringType, "fieldsSet")
            legacyConstructorBuilder.addParameter(setOfStringType, "fieldsSet")
            constructorBuilder.addParameter(mapOfStringsType, "variableReferences")
            constructorBuilder.addParameter(listOfVariablesType, "variableDefinitions")

            // We only need this backward compatible constructor if we added the new fields to the main constructor.
            javaType.addMethod(legacyConstructorBuilder.build())
        }

        javaType.addMethod(constructorBuilder.build())

        // No-arg constructor
        javaType.addMethod(
            MethodSpec
                .constructorBuilder()
                .addModifiers(Modifier.PUBLIC)
                .addStatement("super(\"${operation.lowercase()}\")")
                .build(),
        )

        javaType.addMethod(
            MethodSpec
                .methodBuilder("newRequest")
                .addModifiers(Modifier.STATIC, Modifier.PUBLIC)
                .returns(ClassName.get("", "Builder"))
                .addCode("return new Builder();\n")
                .build(),
        )
        javaType.addType(builderClass.build())
        return JavaFile.builder(getPackageName(), javaType.build()).build()
    }

    private fun getVariableDefinitionType(inputValueType: Type<*>): String =
        when (inputValueType) {
            is TypeName -> {
                "new graphql.language.TypeName(\"${inputValueType.name}\")"
            }

            is ListType -> {
                "new graphql.language.ListType(${getVariableDefinitionType(inputValueType.type)})"
            }

            is NonNullType -> {
                "new graphql.language.NonNullType(${getVariableDefinitionType(inputValueType.type)})"
            }

            else -> {
                "new graphql.language.TypeName(\"String\")"
            }
        }

    private fun addDeprecationWarnings(
        deprecatedDirective: Directive?,
        methodBuilder: MethodSpec.Builder,
        inputValue: InputValueDefinition,
        deprecationReason: String?,
    ) {
        if (deprecatedDirective != null) {
            methodBuilder.addAnnotation(Deprecated::class.java)
        }

        // Build Javadoc, separate multiple blocks by empty line
        val javaDoc = CodeBlock.builder()

        if (inputValue.description != null) {
            javaDoc.add("\$L", javaDocEscaper.escape(inputValue.description.content))
        }
        if (deprecationReason != null) {
            if (!javaDoc.isEmpty) {
                javaDoc.add("\n\n")
            }
            javaDoc.add("@deprecated \$L", javaDocEscaper.escape(deprecationReason))
        }

        if (!javaDoc.isEmpty) {
            methodBuilder.addJavadoc(javaDoc.build())
        }
    }

    /**
     * Generate method name. If there are same method names in type `Query`, `Mutation` and `Subscription`, add suffix.
     * For example, there are `shows` in `Query`, `Mutation` and `Subscription`, the generated files should be:
     * `ShowsGraphQLQuery`, `ShowsGraphQLMutation` and `ShowsGraphQLSubscription`
     */
    private fun generateMethodName(
        originalMethodName: String,
        typeName: String,
        methodNames: MutableSet<String>,
    ): String =
        if ("mutation" == typeName && methodNames.contains(originalMethodName)) {
            originalMethodName.plus("GraphQLMutation")
        } else if ("subscription" == typeName && methodNames.contains(originalMethodName)) {
            originalMethodName.plus("GraphQLSubscription")
        } else {
            methodNames.add(originalMethodName)
            originalMethodName.plus("GraphQLQuery")
        }

    private fun createProjectionClass(clazzName: String): TypeSpec.Builder {
        val baseProjectionClass = ClassName.get(BaseSubProjectionNode::class.java)
        val baseProjectionType =
            ParameterizedTypeName.get(
                baseProjectionClass,
                WildcardTypeName.subtypeOf(Any::class.java),
                WildcardTypeName.subtypeOf(Any::class.java),
            )
        val boundedParentType = parentType.withBounds(baseProjectionType)
        val boundedRootType = rootType.withBounds(baseProjectionType)

        return TypeSpec
            .classBuilder(clazzName)
            .addOptionalGeneratedAnnotation(config)
            .addTypeVariable(boundedParentType)
            .addTypeVariable(boundedRootType)
            .addModifiers(Modifier.PUBLIC)
            .superclass(ParameterizedTypeName.get(baseProjectionClass, parentType, rootType))
    }

    private fun createRootProjectionConstructor(typeName: String): MethodSpec =
        MethodSpec
            .constructorBuilder()
            .addModifiers(Modifier.PUBLIC)
            .addCode("""super(null, null, java.util.Optional.of("$typeName"));""")
            .build()

    private data class RootProjectionField(
        val operation: String,
        val definition: Int,
        val fieldName: String,
        val type: String,
    ) {
        val legacyName: String get() = "${fieldName.capitalized()}ProjectionRoot"
    }

    /**
     * In 8.7.0 the first field claiming a name won within each operation definition, then the last distinct source won on disk.
     * Reserve legacy names before allocating additive roots. Federation wrote its root after client operations, so
     * `EntitiesProjectionRoot` must stay with federation.
     */
    internal fun rootProjectionNames(
        operations: List<ObjectTypeDefinition>,
        federatedTypes: List<ObjectTypeDefinition> = emptyList(),
    ): Map<Pair<String, String>, String> {
        val fields =
            operations
                .flatMapIndexed { index, operation ->
                    rootFields(operation).mapNotNull { field ->
                        field.type.findTypeDefinition(schemaIndex, true)?.let {
                            RootProjectionField(operation.name, index, field.name, it.name)
                        }
                    }
                }
        val firstFields = fields.distinctBy { it.definition to it.legacyName }
        val legacyWinners =
            firstFields
                .map { it.legacyName to it.type }
                .distinct()
                .toMap()
                .toMutableMap()
        val reservedNames = fields.mapTo(mutableSetOf()) { it.legacyName.lowercase(Locale.ROOT) }
        if (!config.skipEntityQueries && federatedTypes.isNotEmpty()) {
            legacyWinners.remove("EntitiesProjectionRoot")
            reservedNames.add("EntitiesProjectionRoot".lowercase(Locale.ROOT))
        }

        val firstInDefinition = mutableSetOf<Pair<Int, String>>()
        return fields.associate { field ->
            val className =
                if (firstInDefinition.add(field.definition to field.legacyName) && legacyWinners[field.legacyName] == field.type) {
                    field.legacyName
                } else {
                    val operation =
                        schemaIndex.operationTypes[field.operation]
                            ?.firstOrNull()
                            ?.name
                            ?.lowercase(Locale.ROOT) ?: field.operation
                    val prefix = "${field.fieldName.capitalized()}GraphQL${operation.capitalized()}"
                    var candidate = "${prefix}ProjectionRoot"
                    var suffix = 2
                    while (!reservedNames.add(candidate.lowercase(Locale.ROOT))) {
                        candidate = "${prefix}${suffix++}ProjectionRoot"
                    }
                    candidate
                }
            (field.operation to field.fieldName) to className
        }
    }

    private fun queryOperations(
        definition: ObjectTypeDefinition,
        field: FieldDefinition,
    ): List<String> {
        val operations = schemaIndex.operationTypes[definition.name] ?: return listOf(definition.name)
        return operations
            .filter { operation -> field in listOf(field).filterIncludedInConfig(operation, config) }
            .map { it.name }
    }

    /**
     * Up to 8.9.0, fields whose names capitalize alike, such as `result` and `Result`, shared one query class and the last
     * field's class overwrote the others on disk. Keep that name for the last field and number the classes of earlier ones.
     * Pass [methodNames] as it stands before [generate] runs for these [operations].
     */
    internal fun queryClassNames(
        operations: List<ObjectTypeDefinition>,
        methodNames: Set<String> = emptySet(),
    ): Map<Triple<String, String, String>, String> {
        val seenMethodNames = methodNames.toMutableSet()
        val legacyNames =
            operations.flatMap { definition ->
                rootFields(definition).flatMap { field ->
                    queryOperations(definition, field).map { operation ->
                        Triple(definition.name, operation, field.name) to
                            generateMethodName(field.name.capitalized(), operation.lowercase(), seenMethodNames)
                    }
                }
            }
        val lastIndex = legacyNames.withIndex().associate { (index, entry) -> entry.second to index }
        val reservedNames = legacyNames.mapTo(mutableSetOf()) { it.second.lowercase(Locale.ROOT) }
        return legacyNames.withIndex().associate { (index, entry) ->
            val (key, legacyName) = entry
            val className =
                if (lastIndex.getValue(legacyName) == index) {
                    legacyName
                } else {
                    var suffix = 2
                    var candidate = "$legacyName$suffix"
                    while (!reservedNames.add(candidate.lowercase(Locale.ROOT))) {
                        candidate = "$legacyName${++suffix}"
                    }
                    candidate
                }
            key to className
        }
    }

    private fun rootFields(definition: ObjectTypeDefinition): List<FieldDefinition> =
        definition.fieldDefinitions
            .filterIncludedInConfig(definition.name, config, schemaIndex)
            .filterSkipped()

    private fun claimSource(
        name: String,
        source: ProjectionSource,
    ): Boolean? {
        if (!claimedNames.add(name)) return null
        allClaimedNames.add(name)
        return builtSources.add(source)
    }

    private fun walkProjectionDescendants(
        type: TypeDefinition<*>,
        root: TypeSpec,
        isRoot: Boolean,
    ): CodeGenResult {
        val fields =
            collectAllFieldDefinitions(type, schemaIndex)
                .filterSkipped()
                .mapNotNull { field ->
                    val child =
                        if (isRoot) {
                            field.type.findTypeDefinition(
                                schemaIndex,
                                excludeExtensions = true,
                                includeBaseTypes = field.inputValueDefinitions.isNotEmpty(),
                                includeScalarTypes = field.inputValueDefinitions.isNotEmpty(),
                            )
                        } else {
                            field.type.findTypeDefinition(schemaIndex, true)
                        }
                    child?.let { createSubProjection(it, root, it.name.capitalized()) }
                }.mergeCodeGenResults()
        val concrete =
            if (type is InterfaceTypeDefinition) {
                schemaIndex
                    .implementations(type.name)
                    .distinctBy { it.name }
                    .map { createFragment(it, root, "${it.name.capitalized()}Fragment") }
                    .mergeCodeGenResults()
            } else {
                CodeGenResult.EMPTY
            }
        val union =
            if (type is UnionTypeDefinition) {
                type.memberTypes
                    .mapNotNull { it.findTypeDefinition(schemaIndex, true) }
                    .map { createFragment(it as ObjectTypeDefinition, root, "${it.name.capitalized()}Fragment") }
                    .mergeCodeGenResults()
            } else {
                CodeGenResult.EMPTY
            }
        return fields.merge(concrete).merge(union)
    }

    private fun createRootProjection(
        type: TypeDefinition<*>,
        clazzName: String,
    ): CodeGenResult {
        val isNew = claimSource(clazzName, ProjectionSource(ProjectionKind.ROOT, type.name, clazzName)) ?: return CodeGenResult.EMPTY
        if (!isNew) return walkProjectionDescendants(type, TypeSpec.classBuilder(clazzName).build(), isRoot = true)

        val javaType =
            createProjectionClass(clazzName)
                .addMethod(createRootProjectionConstructor(type.name))

        val typeVariable = selfType(clazzName)
        javaType.addMethod(
            MethodSpec
                .methodBuilder(TypeNameMetaFieldDef.name)
                .returns(typeVariable)
                .addCode(
                    """
                        |getFields().put("${TypeNameMetaFieldDef.name}", null);
                        |return this;
                    """.trimMargin(),
                ).addModifiers(Modifier.PUBLIC)
                .build(),
        )

        val fieldDefinitions = collectAllFieldDefinitions(type, schemaIndex)

        fieldDefinitions
            .filterSkipped()
            .mapNotNull {
                val typeDefinition =
                    it.type.findTypeDefinition(
                        schemaIndex,
                        excludeExtensions = true,
                        includeBaseTypes = it.inputValueDefinitions.isNotEmpty(),
                        includeScalarTypes = it.inputValueDefinitions.isNotEmpty(),
                    )
                if (typeDefinition != null) it to typeDefinition else null
            }.forEach { (fieldDef, typeDef) ->
                val projectionName = "${typeDef.name.capitalized()}Projection"
                if (typeDef !is ScalarTypeDefinition) {
                    val projectionTypeVariable = projectionType(projectionName, selfType(clazzName), selfType(clazzName))
                    val noArgMethodBuilder =
                        MethodSpec
                            .methodBuilder(javaReservedKeywordSanitizer.sanitize(fieldDef.name))
                            .returns(projectionTypeVariable)
                            .addCode(
                                """
                            |$projectionName<$clazzName<PARENT, ROOT>, $clazzName<PARENT, ROOT>> projection = new $projectionName<>(this, this);    
                            |getFields().put("${fieldDef.name}", projection);
                            |return projection;
                                """.trimMargin(),
                            ).addModifiers(Modifier.PUBLIC)
                    javaType.addMethod(noArgMethodBuilder.build())
                }

                if (fieldDef.inputValueDefinitions.isNotEmpty()) {
                    addFieldSelectionMethodsWithArguments(fieldDef, projectionName, javaType, projectionRoot = "this")
                }
            }

        fieldDefinitions.filterSkipped().forEach {
            val objectTypeDefinition = it.type.findTypeDefinition(schemaIndex)
            if (objectTypeDefinition == null) {
                javaType.addMethod(
                    MethodSpec
                        .methodBuilder(javaReservedKeywordSanitizer.sanitize(it.name))
                        .returns(selfType(clazzName))
                        .addCode(
                            """
                            |getFields().put("${it.name}", null);
                            |return this;
                            """.trimMargin(),
                        ).addModifiers(Modifier.PUBLIC)
                        .build(),
                )
            }
        }

        createConcreteTypes(type, javaType.build(), javaType)
        createUnionTypes(type, javaType, javaType.build())

        val javaFile = JavaFile.builder(getPackageName(), javaType.build()).build()
        return CodeGenResult(
            clientProjections = listOf(javaFile),
        ).merge(walkProjectionDescendants(type, javaType.build(), isRoot = true))
    }

    private fun addFieldSelectionMethodsWithArguments(
        fieldDefinition: FieldDefinition,
        projectionName: String,
        javaType: TypeSpec.Builder,
        projectionRoot: String,
    ) {
        val clazzName = javaType.build().name()
        val rootTypeName = if (projectionRoot == "this") "$clazzName<PARENT, ROOT>" else "ROOT"
        val projectionRootType = if (projectionRoot == "this") selfType(clazzName) else rootType
        val returnTypeName =
            projectionType(
                projectionName,
                selfType(clazzName),
                projectionRootType,
            )
        for (withVariableReferences in listOf(false, true)) {
            val methodName = fieldDefinition.name + if (withVariableReferences) "WithVariableReferences" else ""
            val methodBuilder =
                MethodSpec
                    .methodBuilder(javaReservedKeywordSanitizer.sanitize(methodName))
                    .returns(returnTypeName)
                    .addModifiers(Modifier.PUBLIC)
            val argumentCode =
                fieldDefinition.inputValueDefinitions.joinToString("\n") { input ->
                    val sanitizedName = javaReservedKeywordSanitizer.sanitize(input.name)
                    val parameterName = sanitizedName + if (withVariableReferences) "Reference" else ""
                    val parameterType =
                        if (withVariableReferences) {
                            ClassName.get(String::class.java)
                        } else {
                            typeUtils.findReturnType(input.type)
                        }
                    methodBuilder.addParameter(ParameterSpec.builder(parameterType, parameterName).build())
                    val referenceInfo = if (withVariableReferences) "true, ${getVariableDefinitionType(input.type)}" else "false, null"
                    """
                    |InputArgument ${sanitizedName}Arg = new InputArgument("${input.name}", $parameterName, $referenceInfo);
                    |getInputArguments().get("${fieldDefinition.name}").add(${sanitizedName}Arg);
                    """.trimMargin()
                }
            methodBuilder.addCode(
                """
                |$projectionName<$clazzName<PARENT, ROOT>, $rootTypeName> projection = new $projectionName<>(this, $projectionRoot);
                |getFields().put("${fieldDefinition.name}", projection);
                |getInputArguments().computeIfAbsent("${fieldDefinition.name}", k -> new ${'$'}T<>());
                |$argumentCode
                |return projection;
                """.trimMargin(),
                ArrayList::class.java,
            )
            javaType.addMethod(methodBuilder.build())
        }
    }

    private fun createEntitiesRootProjection(federatedTypes: List<ObjectTypeDefinition>): CodeGenResult {
        val clazzName = "EntitiesProjectionRoot"
        val javaType =
            createProjectionClass(clazzName)
                .addMethod(createRootProjectionConstructor("_entities"))

        if (claimSource(clazzName, ProjectionSource(ProjectionKind.ENTITIES, "_entities", clazzName)) != true) return CodeGenResult.EMPTY

        val codeGenResult =
            federatedTypes
                .map { objTypeDef ->
                    val projectionName = "Entities${objTypeDef.name.capitalized()}KeyProjection"
                    val returnType = projectionType(projectionName, selfType(clazzName), selfType(clazzName))
                    javaType.addMethod(
                        MethodSpec
                            .methodBuilder("on${objTypeDef.name}")
                            .addModifiers(Modifier.PUBLIC)
                            .returns(returnType)
                            .addCode(
                                """
                        | Entities${objTypeDef.name.capitalized()}KeyProjection<$clazzName<PARENT, ROOT>, $clazzName<PARENT, ROOT>> fragment = new Entities${objTypeDef.name.capitalized()}KeyProjection(this, this);
                        | getFragments().add(fragment);
                        | return fragment;
                                """.trimMargin(),
                            ).build(),
                    )
                    createFragment(
                        objTypeDef,
                        javaType.build(),
                        "Entities${objTypeDef.name.capitalized()}Key",
                    )
                }.mergeCodeGenResults()

        val javaFile = JavaFile.builder(getPackageName(), javaType.build()).build()
        return CodeGenResult(clientProjections = listOf(javaFile)).merge(codeGenResult)
    }

    private fun createConcreteTypes(
        type: TypeDefinition<*>,
        root: TypeSpec,
        javaType: TypeSpec.Builder,
    ) {
        if (type is InterfaceTypeDefinition) {
            schemaIndex
                .implementations(type.name)
                .distinctBy { it.name }
                .forEach { addFragmentProjectionMethod(javaType, root, it) }
        }
    }

    private fun createUnionTypes(
        type: TypeDefinition<*>,
        javaType: TypeSpec.Builder,
        rootType: TypeSpec,
    ) {
        if (type is UnionTypeDefinition) {
            type.memberTypes
                .mapNotNull { it.findTypeDefinition(schemaIndex, true) }
                .forEach { addFragmentProjectionMethod(javaType, rootType, it) }
        }
    }

    private fun addFragmentProjectionMethod(
        javaType: TypeSpec.Builder,
        rootType: TypeSpec,
        it: TypeDefinition<*>,
    ) {
        val rootRef = if (javaType.build().name() == rootType.name()) "this" else "getRoot()"
        val rootTypeName = if (javaType.build().name() == rootType.name()) "${rootType.name()}<PARENT, ROOT>" else "ROOT"
        val parentRef = javaType.build().name()
        val projectionName = "${it.name.capitalized()}Fragment"
        val fullProjectionName = "${projectionName}Projection"
        val fragmentRootType = if (rootRef == "this") selfType(rootType.name()) else this.rootType
        val typeVariable =
            projectionType(
                fullProjectionName,
                selfType(parentRef),
                fragmentRootType,
            )
        javaType.addMethod(
            MethodSpec
                .methodBuilder("on${it.name}")
                .addModifiers(Modifier.PUBLIC)
                .returns(typeVariable)
                .addCode(
                    """
                    |$fullProjectionName<$parentRef<PARENT, ROOT>, $rootTypeName> fragment = new $fullProjectionName<>(this, $rootRef);
                    |getFragments().add(fragment);
                    |return fragment;
                    """.trimMargin(),
                ).build(),
        )
    }

    private fun createFragment(
        type: ObjectTypeDefinition,
        root: TypeSpec,
        prefix: String,
    ): CodeGenResult {
        val subProjection =
            createSubProjectionType(type, root, prefix, ProjectionKind.FRAGMENT)
                ?: return CodeGenResult.EMPTY
        val codeGenResult = subProjection.second
        val javaType = subProjection.first ?: return codeGenResult

        // We don't need the typename added for fragments in the entities' projection.
        // This affects deserialization when use directly with generated classes
        if (prefix != "Entities${type.name.capitalized()}Key") {
            javaType.addInitializerBlock(
                CodeBlock
                    .builder()
                    .addStatement("getFields().put(\$S, null)", TypeNameMetaFieldDef.name)
                    .build(),
            )
        }

        javaType.addMethod(
            MethodSpec
                .methodBuilder("toString")
                .returns(ClassName.get(String::class.java))
                .addAnnotation(Override::class.java)
                .addModifiers(Modifier.PUBLIC)
                .addCode(
                    """
                    |StringBuilder builder = new StringBuilder();
                    |builder.append("... on ${type.name} {");
                    |getFields().forEach((k, v) -> {
                    |    builder.append(" ").append(k);
                    |    if(v != null) {
                    |        builder.append(" ").append(v.toString());
                    |    }
                    |});
                    |builder.append("}");
                    | 
                    |return builder.toString();
                    """.trimMargin(),
                ).build(),
        )

        val javaFile = JavaFile.builder(getPackageName(), javaType.build()).build()
        return CodeGenResult(clientProjections = listOf(javaFile)).merge(codeGenResult)
    }

    private fun createSubProjection(
        type: TypeDefinition<*>,
        root: TypeSpec,
        prefix: String,
    ): CodeGenResult {
        val subProjection =
            createSubProjectionType(type, root, prefix, ProjectionKind.PROJECTION)
                ?: return CodeGenResult.EMPTY
        val codeGenResult = subProjection.second
        val javaType = subProjection.first ?: return codeGenResult

        val javaFile = JavaFile.builder(getPackageName(), javaType.build()).build()
        return CodeGenResult(clientProjections = listOf(javaFile)).merge(codeGenResult)
    }

    private fun createSubProjectionType(
        type: TypeDefinition<*>,
        root: TypeSpec,
        prefix: String,
        kind: ProjectionKind,
    ): Pair<TypeSpec.Builder?, CodeGenResult>? {
        val clazzName = "${prefix}Projection"
        val isNew = claimSource(clazzName, ProjectionSource(kind, type.name, clazzName)) ?: return null
        if (!isNew) return null to walkProjectionDescendants(type, root, isRoot = false)

        val javaType =
            createProjectionClass(clazzName)
                .addMethod(
                    MethodSpec
                        .constructorBuilder()
                        .addModifiers(Modifier.PUBLIC)
                        .addParameter(ParameterSpec.builder(ClassName.get("", "PARENT"), "parent").build())
                        .addParameter(ParameterSpec.builder(ClassName.get("", "ROOT"), "root").build())
                        .addCode("""super(parent, root, java.util.Optional.of("${type.name}"));""")
                        .build(),
                )

        // add a method for setting the __typename
        val typeVariable = selfType(clazzName)
        javaType.addMethod(
            MethodSpec
                .methodBuilder(TypeNameMetaFieldDef.name)
                .returns(typeVariable)
                .addCode(
                    """
                        |getFields().put("${TypeNameMetaFieldDef.name}", null);
                        |return this;
                    """.trimMargin(),
                ).addModifiers(Modifier.PUBLIC)
                .build(),
        )

        val fieldDefinitions = collectAllFieldDefinitions(type, schemaIndex)

        fieldDefinitions
            .filterSkipped()
            .mapNotNull {
                val typeDefinition = it.type.findTypeDefinition(schemaIndex, true)
                if (typeDefinition != null) it to typeDefinition else null
            }.forEach { (fieldDef, typeDef) ->
                val projectionName = "${typeDef.name.capitalized()}Projection"
                val methodName = javaReservedKeywordSanitizer.sanitize(fieldDef.name)
                val projectionTypeVariable = projectionType(projectionName, selfType(clazzName), rootType)
                javaType.addMethod(
                    MethodSpec
                        .methodBuilder(methodName)
                        .returns(projectionTypeVariable)
                        .addCode(
                            """
                                    | $projectionName<$clazzName<PARENT, ROOT>, ROOT> projection = new $projectionName<>(this, getRoot());
                                    | getFields().put("${fieldDef.name}", projection);
                                    | return projection;
                            """.trimMargin(),
                        ).addModifiers(Modifier.PUBLIC)
                        .build(),
                )

                if (fieldDef.inputValueDefinitions.isNotEmpty()) {
                    addFieldSelectionMethodsWithArguments(fieldDef, projectionName, javaType, projectionRoot = "getRoot()")
                }
            }

        fieldDefinitions
            .filterSkipped()
            .forEach {
                val objectTypeDefinition = it.type.findTypeDefinition(schemaIndex)
                if (objectTypeDefinition == null) {
                    javaType.addMethod(
                        MethodSpec
                            .methodBuilder(javaReservedKeywordSanitizer.sanitize(it.name))
                            .returns(selfType(clazzName))
                            .addCode(
                                """
                                |getFields().put("${it.name}", null);
                                |return this;
                                """.trimMargin(),
                            ).addModifiers(Modifier.PUBLIC)
                            .build(),
                    )

                    if (it.inputValueDefinitions.isNotEmpty()) {
                        val methodWithInputArgumentsBuilder =
                            MethodSpec
                                .methodBuilder(javaReservedKeywordSanitizer.sanitize(it.name))
                                .returns(selfType(clazzName))
                                .addCode(
                                    """
                                |getFields().put("${it.name}", null);
                                |getInputArguments().computeIfAbsent("${it.name}", k -> new ${'$'}T<>());
                                |${
                                        it.inputValueDefinitions.joinToString("\n") { input ->
                                            val sanitizedName = javaReservedKeywordSanitizer.sanitize(input.name)
                                            """
                                     |InputArgument ${sanitizedName}Arg = new InputArgument("${input.name}", $sanitizedName, false, null);
                                     |getInputArguments().get("${it.name}").add(${sanitizedName}Arg);
                                            """.trimMargin()
                                        }}
                                |return this;
                                    """.trimMargin(),
                                    ArrayList::class.java,
                                ).addModifiers(Modifier.PUBLIC)

                        it.inputValueDefinitions.forEach { input ->
                            val sanitizedName = javaReservedKeywordSanitizer.sanitize(input.name)
                            methodWithInputArgumentsBuilder.addParameter(
                                ParameterSpec.builder(typeUtils.findReturnType(input.type), sanitizedName).build(),
                            )
                        }

                        javaType.addMethod(methodWithInputArgumentsBuilder.build())
                    }
                }
            }

        createConcreteTypes(type, root, javaType)
        createUnionTypes(type, javaType, root)

        return javaType to walkProjectionDescendants(type, root, isRoot = false)
    }

    private fun getDeprecateDirective(node: DirectivesContainer<*>): Directive? {
        if (config.addDeprecatedAnnotation) {
            return node
                .getDirectives("deprecated")
                ?.firstOrNull() // Should we throw here, if there are multiple "@deprecated"?
        }
        return null
    }

    private fun getDeprecatedReason(directive: Directive): String? =
        directive
            .getArgument("reason")
            ?.let { it.value as? StringValue }
            ?.value

    private fun getPackageName(): String = config.packageNameClient

    private fun getDatatypesPackageName(): String = config.packageNameTypes
}
