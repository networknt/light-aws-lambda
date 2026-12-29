/*
 * Copyright (c) 2016 Network New Technologies Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.networknt.aws.lambda.validator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.networknt.jsonoverlay.Overlay;
import com.networknt.oas.model.OpenApi3;
import com.networknt.oas.model.impl.OpenApi3Impl;
import com.networknt.oas.model.impl.SchemaImpl;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SchemaRegistryConfig;
import com.networknt.schema.dialect.Dialect;
import com.networknt.schema.dialect.Dialects;
import com.networknt.schema.keyword.NonValidationKeyword;
import com.networknt.schema.path.NodePath;
import com.networknt.schema.path.PathType;
import com.networknt.status.Status;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import static java.util.Objects.requireNonNull;

/**
 * Validate a value against the schema defined in an OpenAPI specification.
 * <p>
 * Supports validation of properties and request/response bodies, and supports schema references.
 *
 * @author Steve Hu
 */
public class SchemaValidator {
    private static final Logger LOG = LoggerFactory.getLogger(SchemaValidator.class);
    private static final String COMPONENTS_FIELD = "components";
    static final String VALIDATOR_SCHEMA_INVALID_JSON = "ERR11003";
    static final String VALIDATOR_SCHEMA = "ERR11004";

    private enum Input { BODY, PARAMETER, QUERY }

    private final JsonNode jsonNode;
    private final JsonNode parameterComponents;
    private final JsonNode queryComponents;
    private final boolean openApi30;
    private final PathType pathType;
    private final Map<ValidationProfile, SchemaRegistry> registries = new ConcurrentHashMap<>();

    /**
     * Build a new validator with no API specification.
     * <p>
     * This will not perform any validation of $ref references that reference local schemas.
     *
     */
    public SchemaValidator() {
        this(null);
    }

    /**
     * Build a new validator for the given API specification.
     * Components are snapshotted at construction. Later changes to the API overlay are not observed;
     * construct a new validator after changing the specification.
     *
     * @param api The API to build the validator for. If provided, is used to retrieve schemas in components
     *            for use in references.
     */
    public SchemaValidator(final OpenApi3 api) {
        OpenApi3Impl model = (OpenApi3Impl) api;
        String version = api == null ? null : api.getOpenApi();
        this.openApi30 = api == null || "3.0".equals(version) || (version != null && version.startsWith("3.0."));
        JsonNode components = model == null ? null : Overlay.toJson(model).get(COMPONENTS_FIELD);
        this.jsonNode = components == null ? null : components.deepCopy();
        JsonNode source = model == null ? null : Overlay.getParsedJson(model);
        if (jsonNode != null && source != null) {
            restoreSchemaMap(jsonNode.path("schemas"), source.path(COMPONENTS_FIELD).path("schemas"));
        }
        if (jsonNode != null) {
            jsonNode.path("schemas").forEach(schema -> normalizeSchema(schema, Input.BODY));
        }
        if (jsonNode != null && jsonNode.path("schemas").findValue("const") != null) {
            parameterComponents = jsonNode.deepCopy();
            parameterComponents.path("schemas").forEach(schema -> normalizeSchema(schema, Input.PARAMETER));
        } else {
            parameterComponents = jsonNode;
        }
        queryComponents = parameterComponents == null ? null : parameterComponents.deepCopy();
        if (queryComponents != null) {
            queryComponents.path("schemas").forEach(schema -> normalizeSchema(schema, Input.QUERY));
        }
        this.pathType = PathType.JSON_POINTER;
    }

    static JsonNode validationSchema(SchemaImpl model) {
        return model == null ? null : restoreSchema(Overlay.toJson(model), Overlay.getParsedJson(model));
    }

    // Component and property names are not keywords. Restore only entries still in the model.
    private static void restoreSchemaMap(JsonNode current, JsonNode source) {
        if (current instanceof ObjectNode schemas && source != null && source.isObject()) {
            for (var field : schemas.properties()) {
                JsonNode child = field.getValue();
                JsonNode restored = restoreSchema(child, source.get(field.getKey()));
                if (restored != child) schemas.set(field.getKey(), restored);
            }
        }
    }

    // Work on the private serialization. If a schema disappears entirely, the parsed
    // document is the only representation left (including for an empty schema).
    private static JsonNode restoreSchema(JsonNode current, JsonNode source) {
        if (source == null || source.isMissingNode()) return current;
        if (current == null || current.isMissingNode()) return source.deepCopy();
        if (!(current instanceof ObjectNode schema) || !source.isObject()) return current;

        for (var field : source.properties()) {
            String key = field.getKey();
            JsonNode original = field.getValue();
            JsonNode child = schema.get(key);
            if (child == null || child.isMissingNode()) {
                // Keep edits to modeled fields. Forward unmodeled keywords to the
                // schema library, which warns about keywords it cannot interpret.
                if (droppedByOverlay(key, original)) schema.set(key, original.deepCopy());
                continue;
            }
            switch (key) {
                case "properties" -> restoreSchemaMap(child, original);
                case "items", "additionalProperties", "not" -> restoreSchema(child, original);
                case "allOf", "anyOf", "oneOf" -> {
                    if (child instanceof ArrayNode array && original.isArray()) {
                        for (int i = 0; i < array.size(); i++) {
                            JsonNode item = array.get(i);
                            JsonNode restored = restoreSchema(item, original.get(i));
                            if (restored != item) array.set(i, restored);
                        }
                    }
                }
            }
        }
        return schema;
    }

    private static boolean droppedByOverlay(String key, JsonNode value) {
        return switch (key) {
            case "exclusiveMinimum", "exclusiveMaximum" -> value.isNumber();
            case "type" -> value.isArray();
            case "items", "additionalProperties", "not", "unevaluatedProperties" -> value.isObject();
            case "$ref", "title", "multipleOf", "minimum", "maximum", "minLength", "maxLength",
                    "pattern", "minItems", "maxItems", "uniqueItems", "minProperties", "maxProperties",
                    "required", "enum", "properties", "allOf", "anyOf", "oneOf", "description", "format",
                    "default", "nullable", "discriminator", "readOnly", "writeOnly", "xml", "externalDocs",
                    "example", "deprecated" -> false;
            default -> !key.startsWith("x-");
        };
    }

    /**
     * Validate the given value against the given property schema.
     *
     * @param value The value to validate
     * @param schema The property schema to validate the value against
     * @param typeLoose Whether string values may be coerced while checking their type
     * @param nullableKeywordEnabled Whether the OpenAPI nullable keyword is enabled
     *
     * @return A status containing error code and description
     */
    public Status validate(final JsonNode value, final JsonNode schema, boolean typeLoose,
                           boolean nullableKeywordEnabled) {
        return doValidate(value, schema, typeLoose ? Input.PARAMETER : Input.BODY,
                nullableKeywordEnabled, pathType, null);
    }

    public Status validate(final JsonNode value, final JsonNode schema, String at) {
        return validateParameter(value, schema, at, Input.PARAMETER);
    }

    Status validateQuery(JsonNode value, JsonNode schema, String at) {
        return validateParameter(value, schema, at, Input.QUERY);
    }

    private Status validateParameter(JsonNode value, JsonNode schema, String at, Input input) {
        return prepareParameter(schema, at, input == Input.QUERY).apply(value);
    }

    // The caller owns this check for one parameter in one request. Keep the
    // compiled schema and error location together, never the submitted values.
    Function<JsonNode, Status> prepareParameter(JsonNode schema, String at, boolean serializedCollections) {
        NodePath location = new NodePath(pathType);
        if (at != null) location = location.append(at);
        return prepare(schema, serializedCollections ? Input.QUERY : Input.PARAMETER, false, pathType, location);
    }

    public Status validate(final JsonNode value, final JsonNode schema, NodePath instanceLocation) {
        PathType validationPathType = instanceLocation == null ? pathType : instanceLocation.getPathType();
        return doValidate(value, schema, Input.PARAMETER, false, validationPathType, instanceLocation);
    }

    // Visit only schemas. In property maps and literal values these names are data.
    private void normalizeSchema(JsonNode schema, Input input) {
        if (!(schema instanceof ObjectNode object)) return;
        // Embedded schemas use the validator's dialect and resolve local refs against the API.
        object.remove("id");
        object.remove("$id");
        object.remove("$schema");
        if (openApi30) {
            if (object.has("$ref")) {
                // A 3.0 Reference Object ignores siblings, including any restored from source.
                object.retain("$ref");
                return;
            }
            normalizeBound(object, "minimum", "exclusiveMinimum");
            normalizeBound(object, "maximum", "exclusiveMaximum");
        }
        if (input != Input.BODY) normalizeParameterConst(object);
        for (var field : object.properties()) {
            JsonNode child = field.getValue();
            switch (field.getKey()) {
                case "properties", "patternProperties", "dependentSchemas", "$defs", "definitions",
                        "allOf", "anyOf", "oneOf", "prefixItems" -> child.forEach(item -> normalizeSchema(item, input));
                case "items", "additionalProperties", "not", "propertyNames", "contains", "if", "then", "else",
                        "unevaluatedProperties", "unevaluatedItems" -> normalizeSchema(child, input);
            }
        }
        if (input == Input.QUERY) requireSerializedArray(object);
    }

    // Loose typing can match text or maps to an array without validating its
    // items. Guard only competing alternatives, leaving shared components alone.
    private void requireSerializedArray(ObjectNode schema) {
        // In loose mode minItems and maxItems count a map as a single item.
        // Apply these bounds only outside the object alternative.
        if (schema.has("minItems") || schema.has("maxItems")) {
            Set<Shape> shapes = queryShapes(schema);
            if (shapes.contains(Shape.ARRAY) && shapes.contains(Shape.OBJECT)) {
                var alternatives = schema.withArray("allOf").addObject().putArray("anyOf");
                alternatives.addObject().put("type", "object");
                ObjectNode bounds = alternatives.addObject();
                for (String key : List.of("minItems", "maxItems")) {
                    if (schema.has(key)) bounds.set(key, schema.remove(key));
                }
            }
        }
        for (String keyword : List.of("anyOf", "oneOf")) {
            if (!(schema.get(keyword) instanceof ArrayNode choices)) continue;
            List<Set<Shape>> branches = new ArrayList<>();
            Set<Shape> all = EnumSet.noneOf(Shape.class);
            for (JsonNode choice : choices) {
                Set<Shape> shapes = queryShapes(choice);
                branches.add(shapes);
                all.addAll(shapes);
            }
            if (!all.contains(Shape.ARRAY) || all.size() == 1) continue;
            for (int i = 0; i < choices.size(); i++) {
                Set<Shape> shapes = branches.get(i);
                if (!shapes.contains(Shape.ARRAY) || shapes.containsAll(all)) continue;
                ObjectNode guarded = schema.objectNode();
                guarded.putArray("allOf").add(choices.get(i));
                var excluded = guarded.putObject("not").putArray("type");
                if (all.contains(Shape.SCALAR) && !shapes.contains(Shape.SCALAR)) excluded.add("string");
                if (all.contains(Shape.OBJECT) && !shapes.contains(Shape.OBJECT)) excluded.add("object");
                choices.set(i, guarded);
            }
        }
        JsonNode type = schema.path("type");
        if (type.isArray() && hasScalarType(schema)) {
            List<String> alternatives = new ArrayList<>();
            type.forEach(item -> alternatives.add(item.asText()));
            if (!alternatives.remove("array") || alternatives.contains("string")) return;
            var choices = schema.withArray("allOf").addObject().putArray("anyOf");
            choices.addObject().putObject("not").put("type", "string");
            alternatives.forEach(name -> choices.addObject().put("type", name));
        }
    }

    enum Shape { SCALAR, ARRAY, OBJECT }

    enum QueryKey { ITEM, PROPERTY, DECLARED_ONLY }

    // Project one path segment for deserialization. Conditions on a declared
    // property and its patterns apply together. Parent variants are alternatives:
    // oneOf exclusivity can only be decided on the complete object.
    JsonNode queryChild(JsonNode schema, String name, QueryKey key) {
        return queryChild(schema, name, key, new HashSet<>());
    }

    private JsonNode queryChild(JsonNode schema, String name, QueryKey key,
                                Set<String> visiting) {
        if (!(schema instanceof ObjectNode object)) return null;
        List<JsonNode> constraints = new ArrayList<>();
        String ref = schema.path("$ref").asText("");
        if (jsonNode != null && ref.startsWith("#/components/schemas/") && visiting.add(ref)) {
            JsonNode target = jsonNode.at(ref.substring("#/components".length()));
            JsonNode child = queryChild(target, name, key, visiting);
            visiting.remove(ref);
            if (openApi30) return child;
            if (child != null) constraints.add(child);
        }
        if (key == QueryKey.ITEM) {
            if (schema.has("items")) constraints.add(schema.get("items"));
        } else {
            JsonNode declared = schema.path("properties").get(name);
            if (declared != null) constraints.add(declared);
            if (key == QueryKey.PROPERTY) {
                boolean matched = false;
                for (var entry : schema.path("patternProperties").properties()) {
                    try {
                        if (Pattern.compile(entry.getKey()).matcher(name).find()) {
                            matched = true;
                            constraints.add(entry.getValue());
                        }
                    } catch (PatternSyntaxException ignored) {
                        // Full validation reports malformed schema expressions.
                    }
                }
                if (!matched && declared == null && schema.has("additionalProperties")) {
                    constraints.add(schema.get("additionalProperties"));
                }
            }
        }
        for (String keyword : List.of("allOf", "anyOf", "oneOf")) {
            if (!schema.has(keyword)) continue;
            List<JsonNode> children = new ArrayList<>();
            for (JsonNode branch : schema.path(keyword)) {
                JsonNode child = queryChild(branch, name, key, visiting);
                if (child != null) children.add(child);
            }
            if (!children.isEmpty()) {
                constraints.add(combine(object, "allOf".equals(keyword) ? "allOf" : "anyOf", children));
            }
        }
        return combine(object, "allOf", constraints);
    }

    private static JsonNode combine(ObjectNode parent, String keyword, List<JsonNode> schemas) {
        if (schemas.isEmpty()) return null;
        Set<JsonNode> unique = new LinkedHashSet<>();
        for (JsonNode schema : schemas) {
            // An open field projected from another parent supplies no decoding hint.
            // Keep open choices inside a field's own anyOf or oneOf intact.
            if ((schema.isBoolean() && schema.asBoolean()) || (schema.isObject() && schema.isEmpty())) continue;
            if (schema.size() == 1 && schema.path(keyword).isArray()) {
                schema.get(keyword).forEach(unique::add);
            } else {
                unique.add(schema);
            }
        }
        if (unique.isEmpty()) return schemas.get(0);
        if (unique.size() == 1) return unique.iterator().next();
        ObjectNode result = parent.objectNode();
        result.putArray(keyword).addAll(unique);
        return result;
    }

    // An open alternative permits text but does not identify it as the
    // intended representation. Require a matching scalar choice first.
    boolean matchesScalarChoice(JsonNode schema, Predicate<JsonNode> matches) {
        for (String keyword : List.of("anyOf", "oneOf")) {
            if (!schema.has(keyword)) continue;
            boolean scalar = false;
            boolean matched = false;
            for (JsonNode child : schema.path(keyword)) {
                if (!queryShapes(child).contains(Shape.SCALAR)) continue;
                scalar = true;
                if (matchesScalarChoice(child, matches) && matches.test(child)) {
                    matched = true;
                    break;
                }
            }
            if (scalar && !matched) return false;
        }
        for (JsonNode child : schema.path("allOf")) {
            if (!matchesScalarChoice(child, matches)) return false;
        }
        return true;
    }

    Set<Shape> queryShapes(JsonNode schema) {
        Set<Shape> shapes = EnumSet.noneOf(Shape.class);
        collectShapes(schema, shapes, new HashSet<>());
        if (shapes.contains(Shape.ARRAY) && shapes.contains(Shape.OBJECT)
                && requiresArray(schema, new HashSet<>())) return EnumSet.of(Shape.ARRAY);
        return shapes;
    }

    // An allOf constraint still requires an array when sibling schemas
    // are open or supply unrelated object keywords.
    private boolean requiresArray(JsonNode schema, Set<String> visited) {
        if (hasType(schema, "array") && !hasType(schema, "object")) return true;
        String ref = schema.path("$ref").asText("");
        if (jsonNode != null && ref.startsWith("#/components/schemas/") && visited.add(ref)
                && requiresArray(jsonNode.at(ref.substring("#/components".length())), visited)) return true;
        for (JsonNode child : schema.path("allOf")) {
            if (requiresArray(child, visited)) return true;
        }
        return false;
    }

    private void collectShapes(JsonNode schema, Set<Shape> shapes, Set<String> visited) {
        if (hasScalarType(schema)) shapes.add(Shape.SCALAR);
        if (hasType(schema, "array") || (!schema.has("type") && schema.has("items"))) shapes.add(Shape.ARRAY);
        // An unconstrained alternative also accepts maps. Do not let loose
        // array matching count the same map twice in a oneOf.
        boolean unconstrained = (schema.isObject() && schema.isEmpty()) || (schema.isBoolean() && schema.asBoolean());
        if (unconstrained || hasType(schema, "object") || (!schema.has("type") && (schema.has("properties")
                || schema.has("required") || schema.has("patternProperties") || schema.has("additionalProperties")))) {
            shapes.add(Shape.OBJECT);
        }
        String ref = schema.path("$ref").asText("");
        if (jsonNode != null && ref.startsWith("#/components/schemas/") && visited.add(ref)) {
            collectShapes(jsonNode.at(ref.substring("#/components".length())), shapes, visited);
        }
        for (String keyword : List.of("allOf", "anyOf", "oneOf")) {
            for (JsonNode child : schema.path(keyword)) collectShapes(child, shapes, visited);
        }
    }

    private static boolean hasType(JsonNode schema, String name) {
        JsonNode type = schema.path("type");
        if (!type.isArray()) return name.equals(type.asText(""));
        for (JsonNode item : type) if (name.equals(item.asText(""))) return true;
        return false;
    }

    static boolean hasScalarType(JsonNode schema) {
        if (schema == null) return false;
        if (schema.has("type")) {
            return hasType(schema, "string") || hasType(schema, "integer")
                    || hasType(schema, "number") || hasType(schema, "boolean");
        }
        if (isScalar(schema.path("const"))) return true;
        for (JsonNode value : schema.path("enum")) if (isScalar(value)) return true;
        return false;
    }

    private static boolean isScalar(JsonNode value) {
        return value.isTextual() || value.isNumber() || value.isBoolean();
    }

    // Parameter values arrive as text. The library coerces enum comparisons in loose
    // mode but compares const strictly. Keep any existing enum as a separate constraint.
    private static void normalizeParameterConst(ObjectNode schema) {
        JsonNode value = schema.get("const");
        if (value == null || !(value.isNumber() || value.isBoolean())) return;
        ObjectNode constraint = schema.has("enum") ? schema.withArray("allOf").addObject() : schema;
        constraint.putArray("enum").add(value);
        schema.remove("const");
    }

    private static void normalizeBound(ObjectNode schema, String bound, String exclusive) {
        JsonNode flag = schema.get(exclusive);
        if (flag == null || !flag.isBoolean()) return;
        if (!flag.asBoolean()) {
            schema.remove(exclusive);
        } else if (schema.path(bound).isNumber()) {
            JsonNode limit = schema.get(bound);
            schema.remove(bound);
            schema.set(exclusive, limit);
        }
    }

    private Status doValidate(final JsonNode value, final JsonNode schema, Input input,
                              boolean nullableKeywordEnabled, PathType validationPathType,
                              NodePath instanceLocation) {
        return prepare(schema, input, nullableKeywordEnabled, validationPathType, instanceLocation).apply(value);
    }

    private Function<JsonNode, Status> prepare(JsonNode schema, Input input, boolean nullableKeywordEnabled,
                                               PathType validationPathType, NodePath instanceLocation) {
        requireNonNull(schema, "A schema is required");
        try {
            JsonNode validationSchema = schema.deepCopy();
            // Request parameters opt into loose types. JSON bodies use strict types.
            normalizeSchema(validationSchema, input);
            JsonNode components = switch (input) {
                case BODY -> jsonNode;
                case PARAMETER -> parameterComponents;
                case QUERY -> queryComponents;
            };
            if (components != null) {
                ((ObjectNode)validationSchema).set(COMPONENTS_FIELD, components.deepCopy());
            }
            Schema jsonSchema = getRegistry(input != Input.BODY, nullableKeywordEnabled, validationPathType)
                    .getSchema(validationSchema);
            return value -> {
                try {
                    List<Error> errors = jsonSchema.validate(value);
                    return errors == null || errors.isEmpty() ? null
                            : new Status(VALIDATOR_SCHEMA, formatError(errors.get(0), instanceLocation));
                } catch (Exception e) {
                    return validationFailure(e);
                }
            };
        } catch (Exception e) {
            Status failure = validationFailure(e);
            return value -> failure;
        }
    }

    private static Status validationFailure(Exception e) {
        LOG.error("Unable to validate the value against the OpenAPI schema", e);
        return new Status(VALIDATOR_SCHEMA_INVALID_JSON, "Schema validation failed");
    }

    private SchemaRegistry getRegistry(boolean typeLoose, boolean nullableKeywordEnabled,
                                       PathType validationPathType) {
        ValidationProfile profile = new ValidationProfile(typeLoose, nullableKeywordEnabled, validationPathType);
        return registries.computeIfAbsent(profile, this::createRegistry);
    }

    private SchemaRegistry createRegistry(ValidationProfile profile) {
        SchemaRegistryConfig registryConfig = SchemaRegistryConfig.builder()
                .typeLoose(profile.typeLoose)
                .pathType(profile.pathType)
                .build();
        Dialect dialect = Dialects.getDraft202012();
        if (profile.nullableKeywordEnabled) {
            dialect = Dialect.builder(dialect)
                    .keyword(new NonValidationKeyword("nullable"))
                    .build();
        }
        return SchemaRegistry.withDefaultDialect(dialect,
                builder -> builder.schemaRegistryConfig(registryConfig));
    }

    private String formatError(Error error, NodePath instanceLocation) {
        if (instanceLocation == null || error.getInstanceLocation() == null) {
            return error.toString();
        }
        NodePath combinedLocation = instanceLocation;
        NodePath errorLocation = error.getInstanceLocation();
        for (int i = 0; i < errorLocation.getNameCount(); i++) {
            Object element = errorLocation.getElement(i);
            combinedLocation = element instanceof Number
                    ? combinedLocation.append(((Number) element).intValue())
                    : combinedLocation.append(String.valueOf(element));
        }
        return combinedLocation + ": " + error.getMessage();
    }

    private static final class ValidationProfile {
        private final boolean typeLoose;
        private final boolean nullableKeywordEnabled;
        private final PathType pathType;

        private ValidationProfile(boolean typeLoose, boolean nullableKeywordEnabled, PathType pathType) {
            this.typeLoose = typeLoose;
            this.nullableKeywordEnabled = nullableKeywordEnabled;
            this.pathType = requireNonNull(pathType, "A validation path type is required");
        }

        @Override
        public boolean equals(Object object) {
            if (this == object) return true;
            if (!(object instanceof ValidationProfile)) return false;
            ValidationProfile that = (ValidationProfile) object;
            return typeLoose == that.typeLoose
                    && nullableKeywordEnabled == that.nullableKeywordEnabled
                    && pathType == that.pathType;
        }

        @Override
        public int hashCode() {
            return Objects.hash(typeLoose, nullableKeywordEnabled, pathType);
        }
    }
}
