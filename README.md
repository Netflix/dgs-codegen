[![CI](https://github.com/Netflix/dgs-codegen/actions/workflows/ci.yml/badge.svg)](https://github.com/Netflix/dgs-codegen/actions/workflows/ci.yml)
[![GitHub release](https://img.shields.io/github/v/release/Netflix/dgs-codegen.svg)](https://GitHub.com/Netflix/dgs-framework/releases)
[![Apache 2.0](https://img.shields.io/github/license/nebula-plugins/gradle-netflixoss-project-plugin.svg)](http://www.apache.org/licenses/LICENSE-2.0)

# DGS Code Generation Plugin

The DGS Code Generation plugin generates code during your project’s build process based on your GraphQL schema file. The
plugin generates the following:

* Data types for types, input types, enums and interfaces.
* A DgsConstants class containing the names of types and fields
* A type safe query API that represents your queries
* Example data fetchers

# Getting Started

To get started with the DGS Framework the [getting started guide](https://netflix.github.io/dgs/getting-started/) is
great starting place. Documentation for DGS Code Generation can be
found [here](https://netflix.github.io/dgs/generating-code-from-schema/).

## Output directories

Use `outputDir` to configure the final directory for generated Java or Kotlin sources and `exampleOutputDir` for example data fetchers.
Both accept a `File` or a lazy `Provider<Directory>`.

```groovy
generateJava {
    outputDir = layout.buildDirectory.dir('custom-generated')
    exampleOutputDir = layout.buildDirectory.dir('custom-examples')
}
```

The plugin automatically adds `outputDir` to the main source set.
Without overrides, sources go to `build/generated/sources/dgs-codegen` and examples go to `build/generated/sources/dgs-codegen-generated-examples`.
These defaults follow `layout.buildDirectory`.

`generatedSourcesDir` is retained only for backward compatibility.
It configures a root directory, while `outputDir` and `exampleOutputDir` configure final directories.
To preserve the paths from `generatedSourcesDir = file('build/external').absolutePath`, use:

```groovy
generateJava {
    outputDir = layout.buildDirectory.dir('external/generated/sources/dgs-codegen')
    exampleOutputDir = layout.buildDirectory.dir('external/generated/sources/dgs-codegen-generated-examples')
}
```

Explicit output directories take precedence over `generatedSourcesDir`, including later changes to that root.

## Exporting type mappings from a shared-schema library

A shared-schema library can generate the `META-INF/dgs.codegen.typemappings` resource for downstream DGS Codegen consumers:

```groovy
generateJava {
    typeMapping = [BigDecimal: 'java.math.BigDecimal']
    generateTypeMappings = true
}
```

The file is generated under `build/generated/resources/dgs-codegen` and included in the main resources and library JAR.
By default, only the library's explicitly configured `typeMapping` entries are exported. Mappings inherited from `dgsCodegen` dependencies are excluded.
To select a different set of exported mappings without changing local code generation, set `exportedTypeMappings`:

```groovy
generateJava {
    generateTypeMappings = true
    exportedTypeMappings = [BigDecimal: 'java.math.BigDecimal', Money: 'com.example.Money']
}
```

`exportedTypeMappings` replaces the entire exported set, including when it is empty.
Consumers continue to read the resource from their `dgsCodegen` dependencies.
Generation is disabled by default, so existing manually maintained resources are supported. Remove a manually maintained mapping resource before enabling generation to avoid duplicate JAR entries.

## Generated documentation

The Gradle plugin can generate Markdown documentation by setting `generateDocs = true` in the `generateJava` task configuration.
Documentation goes to `build/generated/docs/dgs-codegen` by default.
`outputDir` and `exampleOutputDir` do not move documentation.
For backward compatibility, its path remains `<generatedSourcesDir>/generated/docs/dgs-codegen`.
If an existing build uses a custom `generatedSourcesDir` and generates documentation, keep that setting to preserve the documentation path when migrating source outputs.
When documentation generation is disabled, this directory is not created.

## Client field directives

Pass GraphQL AST directives through `GraphQLQueryRequestOptions.operationFieldDirectives`.
For an existing generated `query` and projection `root`, attach an `@idempotent` directive as follows:

```java
import com.netflix.graphql.dgs.client.codegen.GraphQLQueryRequest;
import com.netflix.graphql.dgs.client.codegen.GraphQLQueryRequest.GraphQLQueryRequestOptions;
import graphql.language.Argument;
import graphql.language.Directive;
import graphql.language.StringValue;
import java.util.List;

var idempotent = new Directive(
    "idempotent", List.of(new Argument("key", StringValue.of("abc-123"))));
var options = new GraphQLQueryRequestOptions();
options.setOperationFieldDirectives(List.of(idempotent));
var request = new GraphQLQueryRequest(query, root, options);
String graphql = request.serialize();
```

The directive appears on the top-level selection field for the query, mutation or subscription and must be declared `on FIELD` in the schema.
Each request copies the directive list at construction, so later changes to the options or the original list do not affect that request.
Use AST values such as `StringValue`, `IntValue` and `BooleanValue` to preserve argument types.

# Contributing, asking questions and reporting issues.

Please read our [contributor guide](CONTRIBUTING.md)!


