package com.networknt.aws.lambda.validator;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.networknt.config.Config;
import com.networknt.jsonoverlay.Overlay;
import com.networknt.oas.model.MediaType;
import com.networknt.oas.model.Parameter;
import com.networknt.oas.model.RequestBody;
import com.networknt.oas.model.Schema;
import com.networknt.oas.model.impl.MediaTypeImpl;
import com.networknt.oas.model.impl.ParameterImpl;
import com.networknt.oas.model.impl.RequestBodyImpl;
import com.networknt.oas.model.impl.SchemaImpl;
import com.networknt.openapi.NormalisedPath;
import com.networknt.openapi.OpenApiOperation;
import com.networknt.openapi.ValidatorConfig;
import com.networknt.status.Status;
import com.networknt.utility.MapUtil;
import com.networknt.utility.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

import static com.networknt.aws.lambda.utility.HeaderKey.CONTENT_TYPE;
import static java.util.Objects.requireNonNull;

public class RequestValidator {
    static final Logger LOG = LoggerFactory.getLogger(RequestValidator.class);
    static final String VALIDATOR_REQUEST_BODY_UNEXPECTED = "ERR11013";
    static final String VALIDATOR_REQUEST_BODY_MISSING = "ERR11014";
    static final String VALIDATOR_REQUEST_PARAMETER_HEADER_MISSING = "ERR11017";
    static final String VALIDATOR_REQUEST_PARAMETER_QUERY_MISSING = "ERR11000";
    static final String VALIDATOR_REQUEST_PARAMETER_MISSING = "ERR11001";
    static final String CONTENT_TYPE_MISMATCH = "ERR10015";
    private static final Pattern MEDIA_TYPE = Pattern.compile("[a-z0-9!#$%&^_.+-]+/[a-z0-9!#$%&^_.+-]+");
    private static final int MAX_DEEP_OBJECT_DEPTH = 32;
    private static final String JSON_MEDIA_TYPE = "application/json";

    private final SchemaValidator schemaValidator;
    private final ValidatorConfig validatorConfig;

    /**
     * Construct a new request validator with the given Open API validator.
     *
     * @param schemaValidator The schema validator to use when validating request
     */
    public RequestValidator(final SchemaValidator schemaValidator, final ValidatorConfig validatorConfig) {
        this.schemaValidator = requireNonNull(schemaValidator, "A schema validator is required");
        this.validatorConfig = requireNonNull(validatorConfig, "A validator config is required");
    }

    /**
     * Validate the request against the given API operation
     * @param requestPath normalised path
     * @param requestEvent The APIGatewayProxyRequestEvent to validate
     * @param openApiOperation OpenAPI operation
     * @return A validation report containing validation errors
     */
    public Status validateRequest(final NormalisedPath requestPath, APIGatewayProxyRequestEvent requestEvent, OpenApiOperation openApiOperation) {
        requireNonNull(requestPath, "A request path is required");
        requireNonNull(requestEvent, "A request event is required");
        requireNonNull(openApiOperation, "An OpenAPI operation is required");

        Status status = validateRequestParameters(requestEvent, requestPath, openApiOperation);
        if (status != null || validatorConfig.isSkipBodyValidation()) return status;
        return validateRequestBody(requestEvent, openApiOperation);
    }

    private Status validateRequestBody(APIGatewayProxyRequestEvent event, OpenApiOperation operation) {
        RequestBody specBody = operation.getOperation().getRequestBody();
        boolean declared = specBody != null && Overlay.isPresent((RequestBodyImpl) specBody);
        String body = event.getBody();
        if (body == null || body.isEmpty()) {
            return declared && Boolean.TRUE.equals(specBody.getRequired())
                    ? new Status(VALIDATOR_REQUEST_BODY_MISSING, operation.getMethod(), operation.getPathString().original())
                    : null;
        }
        if (!declared) {
            return new Status(VALIDATOR_REQUEST_BODY_UNEXPECTED, operation.getMethod(), operation.getPathString().original());
        }

        String type = requestMediaType(event);
        MediaType media = findMediaType(specBody, type);
        if (media == null) {
            return new Status(415, "ERR11108", "CONTENT_TYPE_NOT_SUPPORTED",
                    "The request media type is not supported for this operation.");
        }
        if (!JSON_MEDIA_TYPE.equals(type)) return null;

        JsonNode value;
        try {
            if (Boolean.TRUE.equals(event.getIsBase64Encoded())) {
                byte[] bytes = Base64.getDecoder().decode(body);
                body = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            }
            value = Config.getInstance().getMapper().reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body);
        } catch (Exception e) {
            return new Status(CONTENT_TYPE_MISMATCH, JSON_MEDIA_TYPE);
        }
        if (value == null || value.isMissingNode()) {
            return new Status(CONTENT_TYPE_MISMATCH, JSON_MEDIA_TYPE);
        }
        JsonNode schema = SchemaValidator.validationSchema((SchemaImpl) media.getSchema());
        if (schema == null || schema.isMissingNode()) {
            JsonNode source = Overlay.getParsedJson((MediaTypeImpl) media);
            if (source != null && source.isObject() && !source.has("schema")) return null;
            LOG.error("Unable to load request body schema for {}", operation.getPathString().original());
            return new Status(SchemaValidator.VALIDATOR_SCHEMA_INVALID_JSON, "Unable to load request body schema");
        }
        return schemaValidator.validate(value, schema, false, validatorConfig.isHandleNullableField());
    }

    private static String requestMediaType(APIGatewayProxyRequestEvent event) {
        // API Gateway can supply either map or both. Reject ambiguous types across the two maps.
        Set<String> types = new HashSet<>();
        if (event.getHeaders() != null) {
            event.getHeaders().forEach((name, value) -> {
                if (CONTENT_TYPE.equalsIgnoreCase(name)) types.add(mediaTypeName(value));
            });
        }
        if (event.getMultiValueHeaders() != null) {
            event.getMultiValueHeaders().forEach((name, values) -> {
                if (!CONTENT_TYPE.equalsIgnoreCase(name)) return;
                if (values == null || values.isEmpty()) types.add("");
                else values.forEach(value -> types.add(mediaTypeName(value)));
            });
        }
        if (types.isEmpty()) return JSON_MEDIA_TYPE;
        return types.size() == 1 ? types.iterator().next() : "";
    }

    private static String mediaTypeName(String value) {
        if (value == null) return "";
        int end = value.indexOf(';');
        return (end < 0 ? value : value.substring(0, end)).trim().toLowerCase(Locale.ROOT);
    }

    private static MediaType findMediaType(RequestBody specBody, String type) {
        // Wildcards are allowed in the spec, never in the request Content-Type.
        if (!MEDIA_TYPE.matcher(type).matches()) return null;
        String range = type.substring(0, type.indexOf('/')) + "/*";
        for (String candidate : List.of(type, range, "*/*")) {
            MediaType exact = specBody.getContentMediaType(candidate);
            if (exact != null) return exact;
            for (String key : specBody.getContentMediaTypes().keySet()) {
                if (candidate.equals(mediaTypeName(key))) return specBody.getContentMediaType(key);
            }
        }
        return null;
    }

    private record ParameterKey(String location, String name) {
        static ParameterKey of(Parameter parameter) {
            String name = parameter.getName();
            if (ParameterType.is(parameter.getIn(), ParameterType.HEADER)) {
                name = name.toLowerCase(Locale.ROOT);
            }
            return new ParameterKey(parameter.getIn(), name);
        }
    }

    private Status validateRequestParameters(final APIGatewayProxyRequestEvent requestEvent, final NormalisedPath requestPath, final OpenApiOperation openApiOperation) {
        // An operation replaces the entire path-item parameter with the same name and location.
        Map<ParameterKey, Parameter> effective = new LinkedHashMap<>();
        for (Parameter parameter : openApiOperation.getPathObject().getParameters()) {
            effective.put(ParameterKey.of(parameter), parameter);
        }
        for (Parameter parameter : openApiOperation.getOperation().getParameters()) {
            effective.put(ParameterKey.of(parameter), parameter);
        }

        Status status = validatePathParameters(requestEvent, requestPath, openApiOperation, effective.values());
        if (status != null) return status;

        status = validateQueryParameters(requestEvent, openApiOperation, effective.values());
        if (status != null) return status;

        status = validateHeaderParameters(requestEvent, openApiOperation, effective.values());
        if (status != null) return status;

        return validateCookieParameters(requestEvent, effective.values());
    }

    private Status validatePathParameters(final APIGatewayProxyRequestEvent requestEvent, final NormalisedPath requestPath,
                                          final OpenApiOperation openApiOperation, final Collection<Parameter> parameters) {
        NormalisedPath template = openApiOperation.getPathString();
        for (Parameter parameter : parameters) {
            if (!ParameterType.is(parameter.getIn(), ParameterType.PATH)) continue;

            String name = parameter.getName();
            String value = getDeserializedValue(requestEvent, name, ParameterType.PATH);
            for (int i = 0; i < template.parts().size() && i < requestPath.parts().size(); i++) {
                if (!template.isParam(i) || !name.equals(template.paramName(i))) continue;

                // lambda-invoker forwards already-decoded Undertow values without a request context.
                String segment = requestPath.part(i);
                if (value == null) value = segment;
                // A distinct named value may already be decoded even on Gateway events.
                if (requestEvent.getRequestContext() != null && value.equals(segment)) {
                    value = decodePathSegment(segment);
                }
                break;
            }
            if (value != null) {
                Status status = validateParameterValue(value, parameter);
                if (status != null) return status;
            }
        }
        return null;
    }

    private static String decodePathSegment(String segment) {
        if (segment.indexOf('%') < 0) return segment;

        // Decode each run of escaped bytes strictly. Literal text (including '+') stays intact.
        var decoder = StandardCharsets.UTF_8.newDecoder();
        var bytes = ByteBuffer.allocate(segment.length() / 3);
        var decoded = new StringBuilder(segment.length());
        try {
            for (int i = 0; i < segment.length();) {
                if (segment.charAt(i) != '%') {
                    decoded.append(segment.charAt(i++));
                    continue;
                }
                bytes.clear();
                do {
                    if (segment.length() - i < 3) return segment;
                    bytes.put((byte) HexFormat.fromHexDigits(segment, i + 1, i + 3));
                    i += 3;
                } while (i < segment.length() && segment.charAt(i) == '%');
                decoded.append(decoder.decode(bytes.flip()));
            }
            return decoded.toString();
        } catch (IllegalArgumentException | CharacterCodingException e) {
            return segment;
        }
    }

    private Status validateQueryParameters(APIGatewayProxyRequestEvent event, OpenApiOperation operation,
                                           Collection<Parameter> parameters) {
        Map<String, List<String>> query = new LinkedHashMap<>();
        if (event.getQueryStringParameters() != null) {
            event.getQueryStringParameters().forEach((name, value) -> {
                if (value != null) query.put(name, List.of(value));
            });
        }
        // The single-value map can contain just the last occurrence of a repeated key.
        if (event.getMultiValueQueryStringParameters() != null) {
            event.getMultiValueQueryStringParameters().forEach((name, values) -> {
                if (values != null && !values.isEmpty()) query.put(name, values);
            });
        }
        for (Parameter parameter : parameters) {
            if (!ParameterType.is(parameter.getIn(), ParameterType.QUERY)) continue;
            Status status = validateQueryParameter(query, operation, parameter);
            if (status != null) return status;
        }
        return null;
    }

    private Status validateQueryParameter(Map<String, List<String>> query, OpenApiOperation operation, Parameter parameter) {
        String name = parameter.getName();
        String style = parameter.getStyle() == null ? "form" : parameter.getStyle();
        boolean explode = parameter.getExplode() == null ? "form".equals(style) : parameter.isExplode();
        ParameterShape shape = new ParameterShape(parameter.getSchema());
        List<String> values = query.getOrDefault(name, List.of());
        // A named value may be either a scalar or a serialized object. Do not force
        // an object interpretation when the specification permits both.
        if (shape.scalar && shape.object && !shape.array && !values.isEmpty()) {
            if (values.size() > 1) return invalidQuery(parameter);
            String text = singleValue(values, parameter);
            if (text != null) {
                Status status = validateParameterValue(text, parameter);
                if (status == null || explode || "deepObject".equals(style)) return status;
            }
        }
        if ("deepObject".equals(style) || (shape.object && explode && !shape.array)) {
            boolean deep = "deepObject".equals(style);
            if (deep && shape.array && query.containsKey(name + "[]")) {
                if (!values.isEmpty()) return invalidQuery(parameter);
                String prefix = name + "[";
                for (String key : query.keySet()) {
                    if (key.startsWith(prefix) && key.endsWith("]") && !key.equals(name + "[]")) {
                        return invalidQuery(parameter);
                    }
                }
                JsonNode array = readArray(query.get(name + "[]"), parameter, true, style);
                return array == null ? missingQuery(parameter, operation) : validateParameterValue(array, parameter);
            }
            // Exploded form objects have no name prefix. Only declared keys can be attributed to them.
            if (!deep && !shape.hasProperties()) return null;
            return validateExplodedObject(query, parameter, deep, operation, shape);
        }
        if (shape.array) {
            if (shape.scalar && values.size() == 1 && singleValue(values, parameter) != null
                    && validateParameterValue(values.get(0), parameter) == null) return null;
            JsonNode array = readArray(values, parameter, explode, style);
            return array == null ? missingQuery(parameter, operation) : validateParameterValue(array, parameter);
        }
        if (shape.object) {
            var object = Config.getInstance().getMapper().createObjectNode();
            for (String text : values) {
                if (text == null || (text.isEmpty() && !parameter.isAllowEmptyValue())) continue;
                String[] parts = splitQueryValue(text, style);
                if (parts.length % 2 != 0) return invalidQuery(parameter);
                for (int i = 0; i < parts.length; i += 2) {
                    if (object.has(parts[i])) return invalidQuery(parameter);
                    ParameterShape property = queryProperty(shape, parts[i], true);
                    JsonNode field = new TextNode(parts[i + 1]);
                    if (property.scalar && property.array && !matchesScalar(property, field, parameter)) {
                        object.putArray(parts[i]).add(field);
                    } else {
                        object.set(parts[i], field);
                    }
                }
            }
            return object.isEmpty() ? missingQuery(parameter, operation) : validateParameterValue(object, parameter);
        }

        if (shape.scalar && values.size() > 1) return invalidQuery(parameter);
        // With no declared type, check every occurrence rather than silently picking one.
        boolean present = false;
        for (String text : values) {
            if (text == null || (text.isEmpty() && !parameter.isAllowEmptyValue())) continue;
            present = true;
            Status status = validateParameterValue(text, parameter);
            if (status != null) return status;
        }
        return present ? null : missingQuery(parameter, operation);
    }

    // Collect serialization hints only. The full schema still decides whether the value is valid.
    private static final class ParameterShape {
        private final List<Schema> declarations = new ArrayList<>();
        private final Set<Schema> branches = Collections.newSetFromMap(new IdentityHashMap<>());
        private final List<JsonNode> matchingPatterns = new ArrayList<>();
        private boolean scalar;
        private boolean array;
        private boolean object;

        ParameterShape(Schema schema) {
            include(schema);
        }

        private void include(Schema schema) {
            if (schema == null) return;
            declarations.add(schema);
            includeBranch(schema);
        }

        private void includeBranch(Schema schema) {
            if (!branches.add(schema)) return;
            JsonNode source = Overlay.getParsedJson((SchemaImpl) schema);
            if (schema.getType() != null) {
                includeType(schema.getType());
            } else if (source != null && source.path("type").isArray()) {
                source.get("type").forEach(type -> includeType(type.asText()));
            } else {
                array |= source != null && source.has("items");
                object |= schema.hasProperties();
                scalar |= SchemaValidator.hasScalarType(source);
            }
            schema.getAllOfSchemas().forEach(this::includeBranch);
            schema.getAnyOfSchemas().forEach(this::includeBranch);
            schema.getOneOfSchemas().forEach(this::includeBranch);
        }

        private void includeType(String type) {
            switch (type) {
                case "array" -> array = true;
                case "object" -> object = true;
                case "integer", "number", "string", "boolean" -> scalar = true;
            }
        }

        ParameterShape items() {
            ParameterShape result = new ParameterShape(null);
            for (Schema branch : branches) {
                JsonNode source = Overlay.getParsedJson((SchemaImpl) branch);
                if (source != null && source.has("items")) result.include(branch.getItemsSchema());
            }
            return result;
        }

        boolean hasProperties() {
            return branches.stream().anyMatch(Schema::hasProperties);
        }

        void includePattern(JsonNode schema, Set<SchemaValidator.Shape> shapes) {
            matchingPatterns.add(schema);
            scalar |= shapes.contains(SchemaValidator.Shape.SCALAR);
            array |= shapes.contains(SchemaValidator.Shape.ARRAY);
            object |= shapes.contains(SchemaValidator.Shape.OBJECT);
        }
    }

    // The overlay does not model patternProperties. Explicit properties and all
    // matching patterns apply together. Only unmatched keys use additionalProperties.
    private ParameterShape queryProperty(ParameterShape parent, String name, boolean allowAdditional) {
        ParameterShape property = new ParameterShape(null);
        for (Schema branch : parent.branches) {
            boolean declared = branch.hasProperty(name);
            if (declared) property.include(branch.getProperty(name));
            if (!allowAdditional) continue;
            JsonNode source = Overlay.getParsedJson((SchemaImpl) branch);
            if (source == null) continue;
            boolean matched = false;
            for (var entry : source.path("patternProperties").properties()) {
                try {
                    if (Pattern.compile(entry.getKey()).matcher(name).find()) {
                        matched = true;
                        property.includePattern(entry.getValue(), schemaValidator.queryShapes(entry.getValue()));
                    }
                } catch (java.util.regex.PatternSyntaxException ignored) {
                    // Let schema validation report invalid expressions.
                }
            }
            if (!declared && !matched && source.path("additionalProperties").isObject()) {
                property.include(branch.getAdditionalPropertiesSchema());
            }
        }
        return property;
    }

    private static JsonNode readArray(List<String> values, Parameter parameter, boolean explode, String style) {
        var array = Config.getInstance().getMapper().createArrayNode();
        if (parameter.isAllowEmptyValue() && values.size() == 1 && "".equals(values.get(0))) return array;
        for (String item : values) {
            if (item == null || (item.isEmpty() && !parameter.isAllowEmptyValue())) continue;
            if (explode) {
                array.add(item);
            } else {
                for (String part : splitQueryValue(item, style)) array.add(part);
            }
        }
        return array.isEmpty() ? null : array;
    }

    private Status validateExplodedObject(Map<String, List<String>> query, Parameter parameter,
                                          boolean deep, OpenApiOperation operation, ParameterShape shape) {
        var object = Config.getInstance().getMapper().createObjectNode();
        List<IndexedArray> arrays = new ArrayList<>();
        record Field(String[] path, ParameterShape[] containers, int anonymous, String group, ParameterShape shape,
                     boolean brackets, List<String> values) {
            boolean isList() {
                return brackets || shape.array;
            }
        }
        List<Field> fields = new ArrayList<>();
        Map<String, Integer> rowCounts = new HashMap<>();

        String prefix = parameter.getName() + "[";
        for (var entry : query.entrySet()) {
            String key = entry.getKey();
            String[] names;
            boolean brackets = deep && key.endsWith("[]");
            if (deep) {
                if (!key.startsWith(prefix) || !key.endsWith("]")) continue;
                if (brackets) key = key.substring(0, key.length() - 2);
                if (!key.endsWith("]") || key.length() <= prefix.length()) return invalidQuery(parameter);
                names = key.substring(prefix.length(), key.length() - 1).split("\\]\\[", -1);
                if (names.length > MAX_DEEP_OBJECT_DEPTH) return invalidQuery(parameter);
            } else {
                names = new String[]{key};
            }
            ParameterShape property = shape;
            ParameterShape[] containers = new ParameterShape[names.length];
            int anonymous = -1;
            for (int i = 0; i < names.length; i++) {
                if (deep && property.array) containers[i] = property;
                if (deep && property.array && names[i].matches("[0-9]*")) {
                    if (!property.object && names[i].length() > 1 && names[i].startsWith("0")) return invalidQuery(parameter);
                    if (names[i].isEmpty()) {
                        if (anonymous >= 0) return invalidQuery(parameter);
                        anonymous = i;
                    }
                    // A repeated numeric leaf can be a list-valued map entry,
                    // even when the array alternative has scalar items.
                    if (property.object && i == names.length - 1 && !names[i].isEmpty()
                            && (brackets || entry.getValue().size() > 1)) {
                        ParameterShape value = queryProperty(property, names[i], true);
                        if (value.array) {
                            property = value;
                            continue;
                        }
                    }
                    property = property.items();
                } else {
                    if (property.array && !property.object) return invalidQuery(parameter);
                    property = queryProperty(property, names[i], deep);
                }
            }
            if (!deep && property.branches.isEmpty()) continue;

            String group = anonymous < 0 ? null : key.substring(0, key.indexOf("[]") + 2);
            List<String> values = entry.getValue();
            Field field = new Field(names, containers, anonymous, group, property, brackets, values);
            if (group != null && !field.isList()) rowCounts.merge(group, values.size(), Math::max);
            fields.add(field);
        }

        // Scalar siblings establish the row count independent of key order.
        // Keep a list together unless there is one value per anonymous row.
        for (Field input : fields) {
            String[] names = input.path();
            int anonymous = input.anonymous();
            List<String> values = input.values();
            ParameterShape property = input.shape();
            boolean zip = anonymous >= 0 && (!input.isList() || rowCounts.getOrDefault(input.group(), 1) == values.size());
            int rows = zip ? values.size() : 1;
            for (int row = 0; row < rows; row++) {
                List<String> items = values;
                if (anonymous >= 0) {
                    names[anonymous] = Integer.toString(row);
                    if (zip) items = values.subList(row, row + 1);
                }
                boolean list = input.brackets() || items.size() > 1;
                if (list && property.scalar && !property.array) return invalidQuery(parameter);
                String text = singleValue(items, parameter);
                JsonNode field = text == null ? null : new TextNode(text);
                if (list || (property.array && (!property.scalar || !matchesScalar(property, field, parameter)))) {
                    field = readArray(items, parameter, true, "form");
                }
                if (field == null) continue;
                if (!putField(object, names, input.containers(), field, arrays)) return invalidQuery(parameter);
            }
        }
        // Nested arrays must be completed before the arrays containing them.
        for (int i = arrays.size() - 1; i >= 0; i--) {
            IndexedArray array = arrays.get(i);
            array.parent().set(array.key(), containerValue(array.rows(), array.shape(), parameter));
        }
        if (object.isEmpty()) return missingQuery(parameter, operation);
        return validateParameterValue(deep && shape.array ? containerValue(object, shape, parameter) : object, parameter);
    }

    private boolean matchesScalar(ParameterShape property, JsonNode field, Parameter parameter) {
        if (field == null) return false;
        for (JsonNode pattern : property.matchingPatterns) {
            if (schemaValidator.validateQuery(field, pattern, parameter.getName()) != null) return false;
        }
        if (property.branches.isEmpty()) return !property.matchingPatterns.isEmpty();
        for (Schema branch : property.branches) {
            JsonNode schema = SchemaValidator.validationSchema((SchemaImpl) branch);
            if (SchemaValidator.hasScalarType(schema)
                    && schemaValidator.validateQuery(field, schema, parameter.getName()) == null) return true;
        }
        return false;
    }

    private static boolean putField(ObjectNode parent, String[] names, ParameterShape[] containers, JsonNode field,
                                    List<IndexedArray> arrays) {
        for (int i = 0; i < names.length - 1; i++) {
            JsonNode existing = parent.get(names[i]);
            if (existing == null) {
                ObjectNode child = parent.putObject(names[i]);
                if (containers[i + 1] != null) {
                    arrays.add(new IndexedArray(parent, names[i], child, containers[i + 1]));
                }
                parent = child;
            } else if (existing instanceof ObjectNode nested) {
                parent = nested;
            } else {
                return false;
            }
        }
        String leaf = names[names.length - 1];
        if (parent.has(leaf)) return false;
        parent.set(leaf, field);
        return true;
    }

    private record IndexedArray(ObjectNode parent, String key, ObjectNode rows, ParameterShape shape) {}

    // Decide after all keys have arrived. Named keys require a map. Numeric
    // keys can also be map entries when the array interpretation fails.
    private JsonNode containerValue(ObjectNode rows, ParameterShape shape, Parameter parameter) {
        if (!shape.object) return compactRows(rows);
        for (var entry : rows.properties()) {
            if (!entry.getKey().matches("0|[1-9][0-9]*")) return rows;
        }
        JsonNode array = compactRows(rows);
        for (JsonNode pattern : shape.matchingPatterns) {
            if (schemaValidator.validateQuery(array, pattern, parameter.getName()) != null) return rows;
        }
        if (!shape.matchingPatterns.isEmpty()) {
            for (Schema declaration : shape.declarations) {
                JsonNode schema = SchemaValidator.validationSchema((SchemaImpl) declaration);
                if (schema != null && schemaValidator.validateQuery(array, schema, parameter.getName()) != null) return rows;
            }
            return array;
        }
        for (Schema declaration : shape.declarations) {
            JsonNode schema = SchemaValidator.validationSchema((SchemaImpl) declaration);
            if (schema != null && schemaValidator.acceptsQueryArray(schema, array, parameter.getName())) return array;
        }
        return rows;
    }

    // Sort canonical decimal keys numerically without parsing or allocating
    // up to a user-supplied index. Missing or filtered rows leave no holes.
    private static JsonNode compactRows(ObjectNode rows) {
        var array = Config.getInstance().getMapper().createArrayNode();
        rows.properties().stream().map(Map.Entry::getKey)
                .sorted(Comparator.comparingInt(String::length).thenComparing(Comparator.naturalOrder()))
                .forEach(key -> array.add(rows.get(key)));
        return array;
    }

    private static Status invalidQuery(Parameter parameter) {
        return new Status(SchemaValidator.VALIDATOR_SCHEMA, "Invalid query serialization for " + parameter.getName());
    }

    private static Status missingQuery(Parameter parameter, OpenApiOperation operation) {
        return parameter.isRequired()
                ? new Status(VALIDATOR_REQUEST_PARAMETER_QUERY_MISSING, parameter.getName(), operation.getPathString().original())
                : null;
    }

    private static String singleValue(List<String> values, Parameter parameter) {
        if (values.isEmpty()) return null;
        String value = values.get(0);
        return value != null && (parameter.isAllowEmptyValue() || !value.isEmpty()) ? value : null;
    }

    private static String[] splitQueryValue(String value, String style) {
        // Gateway has already decoded query values.
        String delimiter = switch (style) {
            case "pipeDelimited" -> "\\|";
            case "spaceDelimited" -> " ";
            default -> ",";
        };
        return value.split(delimiter, -1);
    }

    private Status validateCookieParameters(APIGatewayProxyRequestEvent event, Collection<Parameter> parameters) {
        Map<String, List<String>> cookies = null;
        for (Parameter parameter : parameters) {
            if (!ParameterType.is(parameter.getIn(), ParameterType.COOKIE)) continue;
            // The Cookie header parser only decodes scalar cookies. Complex form cookies
            // can spread one value across several names and must not be treated as strings.
            ParameterShape shape = new ParameterShape(parameter.getSchema());
            if (shape.object || shape.array) continue;
            if (cookies == null) cookies = readCookies(event);
            List<String> values = cookies.get(parameter.getName());
            if (values == null) {
                if (parameter.isRequired()) {
                    return new Status(VALIDATOR_REQUEST_PARAMETER_MISSING, "cookie " + parameter.getName());
                }
                continue;
            }
            for (String value : values) {
                Status status = validateParameterValue(value, parameter);
                if (status != null) return status;
            }
        }
        return null;
    }

    private static Map<String, List<String>> readCookies(APIGatewayProxyRequestEvent event) {
        Set<String> headers = new LinkedHashSet<>();
        if (event.getHeaders() != null) {
            event.getHeaders().forEach((key, value) -> {
                if ("Cookie".equalsIgnoreCase(key)) headers.add(value);
            });
        }
        if (event.getMultiValueHeaders() != null) {
            event.getMultiValueHeaders().forEach((key, values) -> {
                if ("Cookie".equalsIgnoreCase(key) && values != null) headers.addAll(values);
            });
        }
        Map<String, List<String>> cookies = new LinkedHashMap<>();
        for (String header : headers) {
            if (header == null) continue;
            for (String pair : header.split(";")) {
                int separator = pair.indexOf('=');
                if (separator <= 0) continue;
                String name = pair.substring(0, separator).trim();
                String value = pair.substring(separator + 1).trim();
                if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
                    value = value.substring(1, value.length() - 1);
                }
                cookies.computeIfAbsent(name, key -> new ArrayList<>()).add(value);
            }
        }
        return cookies;
    }

    private Status validateHeaderParameters(final APIGatewayProxyRequestEvent requestEvent,
                                            final OpenApiOperation openApiOperation, final Collection<Parameter> parameters) {
        ValidationResult result = validateDeserializedValues(requestEvent, parameters, ParameterType.HEADER);
        if (result.getStatus() != null || result.getSkippedParameters().isEmpty()) {
            return result.getStatus();
        }

        return result.getSkippedParameters().stream()
                .map(p -> validateHeader(requestEvent, openApiOperation, p))
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
    }

    private Status validateHeader(final APIGatewayProxyRequestEvent requestEvent,
                                  final OpenApiOperation openApiOperation,
                                  final Parameter headerParameter) {
        final Optional<String> headerValue = Optional.ofNullable(requestEvent.getHeaders())
                .flatMap(headers -> MapUtil.getValueIgnoreCase(headers, headerParameter.getName()));
        if (headerValue.isPresent()) return validateParameterValue(headerValue.get(), headerParameter);
        boolean found = false;
        if (requestEvent.getMultiValueHeaders() != null) {
            for (var entry : requestEvent.getMultiValueHeaders().entrySet()) {
                if (!headerParameter.getName().equalsIgnoreCase(entry.getKey()) || entry.getValue() == null) continue;
                for (String value : entry.getValue()) {
                    if (value == null) continue;
                    found = true;
                    Status status = validateParameterValue(value, headerParameter);
                    if (status != null) return status;
                }
            }
        }
        if (!found && headerParameter.isRequired()) {
            return new Status(VALIDATOR_REQUEST_PARAMETER_HEADER_MISSING, headerParameter.getName(), openApiOperation.getPathString().original());
        }
        return null;
    }


    private Status validateParameterValue(final String value, final Parameter parameter) {
        return validateParameterValue(new TextNode(value), parameter);
    }

    private Status validateParameterValue(final JsonNode value, final Parameter parameter) {
        JsonNode schema = SchemaValidator.validationSchema((SchemaImpl) parameter.getSchema());
        if (schema == null || schema.isMissingNode()) {
            // A missing schema is permitted for content parameters, but a broken reference must fail.
            JsonNode source = Overlay.getParsedJson((ParameterImpl) parameter);
            if (source != null && source.isObject() && !source.has("schema")) return null;
            LOG.error("Unable to load schema for {} parameter {}", parameter.getIn(), parameter.getName());
            return new Status(SchemaValidator.VALIDATOR_SCHEMA_INVALID_JSON, "Unable to load parameter schema");
        }
        return ParameterType.is(parameter.getIn(), ParameterType.QUERY)
                ? schemaValidator.validateQuery(value, schema, parameter.getName())
                : schemaValidator.validate(value, schema, parameter.getName());
    }

    private ValidationResult validateDeserializedValues(final APIGatewayProxyRequestEvent requestEvent, final Collection<Parameter> parameters, final ParameterType type) {
        ValidationResult validationResult = new ValidationResult();

        parameters.stream()
                .filter(p -> ParameterType.is(p.getIn(), type))
                .forEach(p->{
                    String deserializedValue = getDeserializedValue(requestEvent, p.getName(), type);
                    if (null==deserializedValue) {
                        validationResult.addSkipped(p);
                    }else {
                        Status s = validateParameterValue(deserializedValue, p);
                        validationResult.addStatus(s);
                    }
                });

        return validationResult;
    }

    private String getDeserializedValue(final APIGatewayProxyRequestEvent requestEvent, final String name, final ParameterType type) {
        if (null != type && StringUtils.isNotBlank(name)) {
            switch(type){
                case PATH:
                    return requestEvent.getPathParameters() != null ? requestEvent.getPathParameters().get(name) : null;
                case HEADER:
                    return requestEvent.getHeaders() != null ? requestEvent.getHeaders().get(name) : null;
            }
        }
        return null;
    }


    static class ValidationResult {
        private final Set<Parameter> skippedParameters = new HashSet<>();;
        private final List<Status> statuses = new ArrayList<>();

        public void addSkipped(Parameter p) {
            skippedParameters.add(p);
        }

        public void addStatus(Status s) {
            if (null!=s) {
                statuses.add(s);
            }
        }

        public Set<Parameter> getSkippedParameters(){
            return Collections.unmodifiableSet(skippedParameters);
        }

        public Status getStatus() {
            return statuses.isEmpty()?null:statuses.get(0);
        }

        public List<Status> getAllStatuses(){
            return Collections.unmodifiableList(statuses);
        }
    }
}
