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

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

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

    private final JsonNode jsonNode;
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
            restoreSchema(jsonNode.path("schemas"), source.path(COMPONENTS_FIELD).path("schemas"));
        }
        if (openApi30 && jsonNode != null) {
            jsonNode.path("schemas").forEach(SchemaValidator::normalizeBounds);
        }
        this.pathType = PathType.JSON_POINTER;
    }

    static JsonNode bodySchema(SchemaImpl model) {
        return model == null ? null : restoreSchema(Overlay.toJson(model), Overlay.getParsedJson(model));
    }

    // Work on a private serialization so edits to the model win over the original document.
    // Empty schema nodes are lost during serialization, as is the unmodeled const keyword.
    private static JsonNode restoreSchema(JsonNode current, JsonNode source) {
        if (source == null || source.isMissingNode()) return current;
        if (current == null || current.isMissingNode()) return source.deepCopy();
        if (current instanceof ObjectNode object && source.isObject()) {
            for (var field : object.properties()) {
                JsonNode child = field.getValue();
                JsonNode restored = restoreSchema(child, source.get(field.getKey()));
                if (restored != child) object.set(field.getKey(), restored);
            }
            if (source.has("const") && !object.has("const")) {
                object.set("const", source.get("const").deepCopy());
            }
        } else if (current instanceof ArrayNode array && source.isArray()) {
            for (int i = 0; i < array.size(); i++) {
                JsonNode child = array.get(i);
                JsonNode restored = restoreSchema(child, source.get(i));
                if (restored != child) array.set(i, restored);
            }
        }
        return current;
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
        return doValidate(value, schema, typeLoose, nullableKeywordEnabled, pathType, null);
    }

    public Status validate(final JsonNode value, final JsonNode schema, String at) {
        NodePath instanceLocation = new NodePath(pathType);
        if (at != null) {
            instanceLocation = instanceLocation.append(at);
        }
        return doValidate(value, schema, true, false, pathType, instanceLocation);
    }

    public Status validate(final JsonNode value, final JsonNode schema, NodePath instanceLocation) {
        PathType validationPathType = instanceLocation == null ? pathType : instanceLocation.getPathType();
        return doValidate(value, schema, true, false, validationPathType, instanceLocation);
    }

    // OpenAPI 3.0 uses boolean modifiers. Draft 2020-12 expects the limit itself.
    // Visit only schema positions, never literal objects in enum, const, default or examples.
    private static void normalizeBounds(JsonNode schema) {
        if (!(schema instanceof ObjectNode object)) return;
        normalizeBound(object, "minimum", "exclusiveMinimum");
        normalizeBound(object, "maximum", "exclusiveMaximum");
        for (var field : object.properties()) {
            JsonNode child = field.getValue();
            switch (field.getKey()) {
                case "properties", "allOf", "anyOf", "oneOf" -> child.forEach(SchemaValidator::normalizeBounds);
                case "items", "additionalProperties", "not" -> normalizeBounds(child);
            }
        }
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

    private Status doValidate(final JsonNode value, final JsonNode schema, boolean typeLoose,
                              boolean nullableKeywordEnabled, PathType validationPathType,
                              NodePath instanceLocation) {
        requireNonNull(schema, "A schema is required");

        List<Error> processingReport = null;
        try {
            JsonNode validationSchema = schema.deepCopy();
            if (openApi30) normalizeBounds(validationSchema);
            if(jsonNode != null) {
                ((ObjectNode)validationSchema).set(COMPONENTS_FIELD, jsonNode.deepCopy());
            }
            Schema jsonSchema = getRegistry(typeLoose, nullableKeywordEnabled, validationPathType).getSchema(validationSchema);
            processingReport = jsonSchema.validate(value);
        } catch (Exception e) {
            LOG.error("Unable to validate the value against the OpenAPI schema", e);
            return new Status(VALIDATOR_SCHEMA_INVALID_JSON, e.getMessage());
        }

        if(processingReport != null && !processingReport.isEmpty()) {
            Error error = processingReport.get(0);
            return new Status(VALIDATOR_SCHEMA, formatError(error, instanceLocation));
        }

        return null;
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
