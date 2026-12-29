package com.networknt.aws.lambda.validator;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.MissingNode;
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
import com.networknt.utility.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;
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
    private static final int MAX_DEEP_OBJECT_DEPTH = 10;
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

        ContentType type = requestMediaType(event);
        MediaType media = findMediaType(specBody, type);
        if (media == null) {
            return new Status(415, "ERR11108", "CONTENT_TYPE_NOT_SUPPORTED",
                    "The request media type is not supported for this operation.");
        }
        if (!JSON_MEDIA_TYPE.equals(type.name)) return null;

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

    private static ContentType requestMediaType(APIGatewayProxyRequestEvent event) {
        // API Gateway can supply either map or both. Reject ambiguous types across the two maps.
        Set<ContentType> types = new HashSet<>();
        if (event.getHeaders() != null) {
            event.getHeaders().forEach((name, value) -> {
                if (CONTENT_TYPE.equalsIgnoreCase(name)) types.add(ContentType.parse(value));
            });
        }
        if (event.getMultiValueHeaders() != null) {
            event.getMultiValueHeaders().forEach((name, values) -> {
                if (!CONTENT_TYPE.equalsIgnoreCase(name)) return;
                if (values == null || values.isEmpty()) types.add(null);
                else values.forEach(value -> types.add(ContentType.parse(value)));
            });
        }
        if (types.isEmpty()) return new ContentType(JSON_MEDIA_TYPE, Map.of(), null, Set.of());
        if (types.contains(null)) return null;
        ContentType first = types.iterator().next();
        if (types.size() == 1) return first;

        // Header copies can disagree on charset. In that case neither charset gets preference.
        Set<String> invalid = new HashSet<>();
        for (ContentType type : types) {
            if (!first.name.equals(type.name) || !first.parameters.equals(type.parameters)) return null;
            invalid.addAll(type.invalid);
        }
        return new ContentType(first.name, first.parameters, null, invalid);
    }

    private static String mediaTypeName(String value) {
        if (value == null) return "";
        int end = value.indexOf(';');
        return (end < 0 ? value : value.substring(0, end)).trim().toLowerCase(Locale.ROOT);
    }

    private record ContentType(String name, Map<String, String> parameters, String charset, Set<String> invalid) {
        private static final String TOKEN = "[a-zA-Z0-9!#$%&'*+.^_`|~-]++";
        // A quoted parameter can contain semicolons and escaped quotes.
        private static final Pattern PARAMETER = Pattern.compile(
                ";[ \\t]*+(" + TOKEN + ")[ \\t]*+=[ \\t]*+(?:(" + TOKEN
                        + ")|\"((?:[^\"\\\\\\r\\n]++|\\\\[^\\r\\n])*+)\")[ \\t]*+");

        static ContentType parse(String value) {
            String name = mediaTypeName(value);
            if (name.isEmpty()) return null;
            int offset = value.indexOf(';');
            if (offset < 0 || (!JSON_MEDIA_TYPE.equals(name) && !name.endsWith("/*"))) {
                return new ContentType(name, Map.of(), null, Set.of());
            }
            var matcher = PARAMETER.matcher(value);
            Map<String, String> parameters = new HashMap<>();
            Set<String> invalid = new HashSet<>();
            while (offset < value.length()) {
                if (!matcher.region(offset, value.length()).lookingAt()
                        || (matcher.end() < value.length() && value.charAt(matcher.end()) != ';')) {
                    // Empty parameters are legal. Keep track of malformed names so that
                    // unrelated syntax cannot prevent validation against a known schema.
                    int next = value.indexOf(';', offset + 1);
                    if (next < 0) next = value.length();
                    String part = value.substring(offset + 1, next);
                    int equals = part.indexOf('=');
                    String key = (equals < 0 ? part : part.substring(0, equals)).trim();
                    if (!key.isEmpty()) invalid.add(key.toLowerCase(Locale.ROOT));
                    offset = next;
                    continue;
                }
                String key = matcher.group(1).toLowerCase(Locale.ROOT);
                String parameter = matcher.group(2);
                if (parameter == null) parameter = matcher.group(3).replaceAll("\\\\(.)", "$1");
                if (parameters.putIfAbsent(key, parameter) != null) invalid.add(key);
                offset = matcher.end();
            }
            invalid.forEach(parameters::remove);
            String charset = parameters.remove("charset");
            if (charset != null) charset = charset.toLowerCase(Locale.ROOT);
            invalid.remove("charset");
            return new ContentType(name, parameters, charset, invalid);
        }

        // Prefer complete matches, then rank partial matches by supplied parameters.
        int specificityFor(ContentType request) {
            int matched = 0;
            for (var entry : parameters.entrySet()) {
                String supplied = request.parameters.get(entry.getKey());
                if (supplied == null) continue;
                if (!supplied.equals(entry.getValue())) return -1;
                matched++;
            }
            return matched == parameters.size() ? request.parameters.size() + 1 + matched : matched;
        }

        int charsetPreference(String requested) {
            if (charset == null) return 1;
            return charset.equals(requested) ? 2 : 0;
        }

        int spellingPreference(String key) {
            if (key.equals(name)) return 2;
            return key.startsWith(name) ? 1 : 0;
        }
    }

    private static MediaType findMediaType(RequestBody specBody, ContentType type) {
        // Wildcards are allowed in the spec, never in the request Content-Type.
        if (type == null || !MEDIA_TYPE.matcher(type.name).matches()) return null;
        String range = type.name.substring(0, type.name.indexOf('/')) + "/*";
        for (String candidate : List.of(type.name, range, "*/*")) {
            String best = null;
            ContentType bestType = null;
            int specificity = -1;
            boolean ambiguous = false;
            for (String key : specBody.getContentMediaTypes().keySet()) {
                if (!candidate.equals(mediaTypeName(key))) continue;
                // Non-JSON requests only check whether the media type is declared.
                if (!JSON_MEDIA_TYPE.equals(type.name)) return specBody.getContentMediaType(key);
                ContentType declared = ContentType.parse(key);
                if (declared == null) continue;
                int score = declared.specificityFor(type);
                if (score < 0) continue;
                // A duplicate or malformed version cannot silently fall back to plain JSON.
                if (!Collections.disjoint(type.invalid, declared.parameters.keySet())) return null;
                if (score < specificity) continue;
                if (score == specificity) {
                    if (!declared.parameters.equals(bestType.parameters)) {
                        ambiguous = true;
                        continue;
                    }
                    // Only equivalent variants use charset, then the exact media key,
                    // then declaration order. Neither can resolve a version conflict.
                    int preference = declared.charsetPreference(type.charset);
                    int previous = bestType.charsetPreference(type.charset);
                    if (preference < previous) continue;
                    if (preference == previous
                            && declared.spellingPreference(key) <= bestType.spellingPreference(best)) continue;
                } else {
                    ambiguous = false;
                }
                best = key;
                bestType = declared;
                specificity = score;
            }
            if (ambiguous) return null;
            if (best != null) return specBody.getContentMediaType(best);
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

    // Shape probes only need a yes/no result. The final parameter check supplies the error location.
    private final class PropertyChecks {
        private final Map<JsonNode, Function<JsonNode, Status>> prepared = new HashMap<>();

        boolean matches(JsonNode schema, JsonNode value) {
            return prepared.computeIfAbsent(schema, key -> schemaValidator.prepareParameter(key, null, true))
                    .apply(value) == null;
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

        PropertyChecks properties = new PropertyChecks();
        Status status = validatePathParameters(requestEvent, requestPath, openApiOperation, effective.values(), properties);
        if (status != null) return status;

        status = validateQueryParameters(requestEvent, openApiOperation, effective.values(), properties);
        if (status != null) return status;

        status = validateHeaderParameters(requestEvent, openApiOperation, effective.values(), properties);
        if (status != null) return status;

        return validateCookieParameters(requestEvent, effective.values());
    }

    private Status validatePathParameters(final APIGatewayProxyRequestEvent requestEvent, final NormalisedPath requestPath,
                                          final OpenApiOperation openApiOperation, final Collection<Parameter> parameters, PropertyChecks properties) {
        NormalisedPath template = openApiOperation.getPathString();
        for (Parameter parameter : parameters) {
            if (!ParameterType.is(parameter.getIn(), ParameterType.PATH)) continue;

            String name = parameter.getName();
            boolean encoded = false;
            String value = requestEvent.getPathParameters() != null && StringUtils.isNotBlank(name)
                    ? requestEvent.getPathParameters().get(name) : null;
            boolean invokerValue = value != null && requestEvent.getRequestContext() == null;
            for (int i = 0; i < template.parts().size() && i < requestPath.parts().size(); i++) {
                if (!template.isParam(i) || !name.equals(template.paramName(i))) continue;

                // Ordinary invoker path values are already decoded by Undertow.
                String segment = requestPath.part(i);
                if (value == null) value = segment;
                // Prefer the raw segment when the named value is its decoded form.
                // Escaped delimiters must remain data until after splitting the path value.
                if (requestEvent.getRequestContext() != null
                        && (value.equals(segment) || value.equals(decodePathSegment(segment)))) {
                    value = segment;
                    encoded = true;
                }
                break;
            }
            if (value != null) {
                ParameterCheck check = new ParameterCheck(parameter, properties);
                ParameterShape shape = new ParameterShape(parameter.getSchema());
                String style = parameter.getStyle();
                Status status;
                if (style == null || "simple".equals(style)) {
                    status = validateSimple(List.of(value), check, shape, encoded);
                } else if ("label".equals(style) || "matrix".equals(style)) {
                    // The invoker preserves matrix syntax from the raw URI, including escaped delimiters.
                    boolean rawMatrix = requestEvent.getRequestContext() == null
                            && "matrix".equals(style) && value.startsWith(";");
                    status = validateStyledPath(value, check, shape, encoded || rawMatrix, invokerValue);
                } else {
                    status = check.validate(encoded ? decodePathSegment(value) : value);
                }
                if (status != null) return status;
            }
        }
        return null;
    }

    private Status validateStyledPath(String value, ParameterCheck check, ParameterShape shape,
                                      boolean encoded, boolean bareMatrix) {
        Parameter parameter = check.parameter;
        boolean matrix = "matrix".equals(parameter.getStyle());
        boolean explode = parameter.isExplode();
        String payload;
        if (matrix) {
            String name = ";" + parameter.getName();
            if (bareMatrix && !value.startsWith(";")) {
                // Undertow removes the matrix syntax. Older invokers expose only the first named value.
                payload = value;
            } else if (value.equals(name)) {
                payload = "";
            } else if (value.startsWith(name + "=")) {
                payload = value.substring(name.length() + 1);
            } else if (explode && shape.object && value.startsWith(";")) {
                return validateMatrixObject(value, check, shape, null, encoded);
            } else {
                return invalidSimple(parameter, null);
            }
            if (!explode && payload.contains(";")) return invalidSimple(parameter, null);
        } else {
            if (!value.startsWith(".")) return invalidSimple(parameter, null);
            payload = value.substring(1);
        }

        // Only exploded collections may consume additional matrix segments.
        boolean multipleSegments = matrix && payload.contains(";");
        if (!shape.array && !shape.object) {
            if (multipleSegments) return invalidSimple(parameter, null);
            return check.validate(encoded ? decodePathSegment(payload) : payload);
        }

        // A dot can belong to a scalar such as a version number, even for exploded labels.
        if (shape.scalar && !multipleSegments) {
            Status scalar = check.validate(encoded ? decodePathSegment(payload) : payload);
            if (scalar == null || !SchemaValidator.VALIDATOR_SCHEMA.equals(scalar.getCode())) return scalar;
        }

        if (matrix && explode) {
            Status error = null;
            if (shape.array) {
                List<String> items = new ArrayList<>();
                if (!payload.isEmpty()) {
                    String[] parts = payload.split(";", -1);
                    items.add(parts[0]);
                    String assignment = parameter.getName() + "=";
                    for (int i = 1; i < parts.length; i++) {
                        if (!parts[i].startsWith(assignment)) {
                            if (shape.object) return validateMatrixObject(value, check, shape, null, encoded);
                            return invalidSimple(parameter, null);
                        }
                        items.add(parts[i].substring(assignment.length()));
                    }
                }
                error = validatePathItems(items, check, encoded);
                if (error == null || !SchemaValidator.VALIDATOR_SCHEMA.equals(error.getCode())) return error;
            }
            return shape.object ? validateMatrixObject(value, check, shape, error, encoded) : error;
        }

        Status status = validateStyledParts(payload, explode ? "\\." : ",", check, shape, encoded);
        // Older OpenAPI style tables also use dots for compact labels. Prefer the comma
        // interpretation so a decimal or a string containing dots stays a single item.
        if (!matrix && !explode && payload.contains(".") && !payload.contains(",")
                && status != null && SchemaValidator.VALIDATOR_SCHEMA.equals(status.getCode())) {
            return validateStyledParts(payload, "\\.", check, shape, encoded);
        }
        return status;
    }

    private Status validateStyledParts(String payload, String delimiter, ParameterCheck check,
                                       ParameterShape shape, boolean encoded) {
        List<String> parts = payload.isEmpty() ? List.of() : Arrays.asList(payload.split(delimiter, -1));
        Status error = null;
        if (shape.array) {
            error = validatePathItems(parts, check, encoded);
            if (error == null || !shape.object || !SchemaValidator.VALIDATOR_SCHEMA.equals(error.getCode())) return error;
        }
        return validateSimpleObject(parts, check, new QueryField(check, shape), error, encoded);
    }

    private Status validatePathItems(List<String> parts, ParameterCheck check, boolean encoded) {
        var array = Config.getInstance().getMapper().createArrayNode();
        for (String item : parts) array.add(encoded ? decodePathSegment(item) : item);
        return check.validate(array);
    }

    private Status validateMatrixObject(String value, ParameterCheck check, ParameterShape shape,
                                        Status error, boolean encoded) {
        if (!value.startsWith(";")) return invalidSimple(check.parameter, error);
        return validateSimpleObject(Arrays.asList(value.substring(1).split(";", -1)), check,
                new QueryField(check, shape), error, encoded);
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
                                           Collection<Parameter> parameters, PropertyChecks properties) {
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
            Status status = validateQueryParameter(query, operation, parameter, properties);
            if (status != null) return status;
        }
        return null;
    }

    private Status validateQueryParameter(Map<String, List<String>> query, OpenApiOperation operation, Parameter parameter, PropertyChecks properties) {
        ParameterCheck check = new ParameterCheck(parameter, properties);
        String name = parameter.getName();
        String style = parameter.getStyle() == null ? "form" : parameter.getStyle();
        boolean explode = parameter.getExplode() == null ? "form".equals(style) : parameter.isExplode();
        ParameterShape shape = new ParameterShape(parameter.getSchema());
        List<String> values = query.getOrDefault(name, List.of());
        // A named value may be either a scalar or a serialized object. Do not force
        // an object interpretation when the specification permits both.
        if (shape.scalar && shape.object && !shape.array && !values.isEmpty()) {
            values = values.stream()
                    .filter(v -> v != null && (!v.isEmpty() || parameter.isAllowEmptyValue()))
                    .toList();
            if (!values.isEmpty()) {
                Status status = check.validateScalars(values);
                if (status == null || values.size() > 1 || explode || "deepObject".equals(style)) return status;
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
                return array == null ? missingQuery(parameter, operation) : check.validate(array);
            }
            // Exploded form objects have no name prefix. Only declared keys can be attributed to them.
            if (!deep && !shape.hasProperties()) return null;
            return validateExplodedObject(query, check, deep, operation, new QueryField(check, shape));
        }
        if (shape.array) {
            if (shape.scalar && values.size() == 1 && singleValue(values, parameter) != null
                    && check.validate(values.get(0)) == null) return null;
            JsonNode array = readArray(values, parameter, explode, style);
            return array == null ? missingQuery(parameter, operation) : check.validate(array);
        }
        if (shape.object) {
            QueryField root = new QueryField(check, shape);
            var object = Config.getInstance().getMapper().createObjectNode();
            for (String text : values) {
                if (text == null || (text.isEmpty() && !parameter.isAllowEmptyValue())) continue;
                String[] parts = splitQueryValue(text, style);
                if (parts.length % 2 != 0) return invalidQuery(parameter);
                for (int i = 0; i < parts.length; i += 2) {
                    QueryField property = root.property(parts[i], true);
                    if (property.array && parts[i + 1].isEmpty() && !parameter.isAllowEmptyValue()) continue;
                    if (object.has(parts[i])) return invalidQuery(parameter);
                    putCompactField(object, parts[i], parts[i + 1], property, parameter);
                }
            }
            return object.isEmpty() ? missingQuery(parameter, operation) : check.validate(object);
        }

        // Check every scalar occurrence while evaluating presence across the whole list.
        boolean present = false;
        for (String text : values) {
            if (text == null || (text.isEmpty() && !parameter.isAllowEmptyValue())) continue;
            present = true;
            Status status = check.validate(text);
            if (status != null) return status;
        }
        return present ? null : missingQuery(parameter, operation);
    }

    // Collect serialization hints only. The full schema still decides whether the value is valid.
    private static final class ParameterShape {
        private final Set<Schema> branches = Collections.newSetFromMap(new IdentityHashMap<>());
        private boolean scalar;
        private boolean array;
        private boolean object;

        ParameterShape(Schema schema) {
            if (schema != null) includeBranch(schema);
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

        boolean hasProperties() {
            return branches.stream().anyMatch(Schema::hasProperties);
        }
    }

    // Top-level parameter presence and cookie handling use ParameterShape.
    // Only nested fields infer possible values from untyped object keywords.
    private final class QueryField {
        final PropertyChecks checks;
        final JsonNode schema;
        final boolean array;
        final boolean object;
        final boolean scalar;

        QueryField(ParameterCheck check, ParameterShape root) {
            checks = check.properties;
            schema = check.schema();
            array = root.array;
            object = root.object;
            scalar = root.scalar;
        }

        QueryField(PropertyChecks checks, JsonNode schema) {
            this.checks = checks;
            this.schema = schema;
            Set<SchemaValidator.Shape> shapes = schema == null ? Set.of() : schemaValidator.queryShapes(schema);
            array = shapes.contains(SchemaValidator.Shape.ARRAY);
            object = shapes.contains(SchemaValidator.Shape.OBJECT);
            scalar = shapes.contains(SchemaValidator.Shape.SCALAR);
        }

        QueryField property(String name, boolean deep) {
            return new QueryField(checks, schemaValidator.queryChild(schema, name,
                    deep ? SchemaValidator.QueryKey.PROPERTY : SchemaValidator.QueryKey.DECLARED_ONLY));
        }

        QueryField items() {
            return new QueryField(checks, schemaValidator.queryChild(schema, "", SchemaValidator.QueryKey.ITEM));
        }

        boolean accepts(JsonNode value) {
            if (schema == null || value == null) return false;
            if (schema.isBoolean()) return schema.asBoolean();
            if (value.isTextual() && !schemaValidator.matchesScalarChoice(schema, child -> checks.matches(child, value))) return false;
            return checks.matches(schema, value);
        }
    }

    // Compact query objects and simple header and path objects carry one text token per property.
    private static void putCompactField(ObjectNode object, String key, String value,
                                        QueryField property, Parameter parameter) {
        JsonNode field = new TextNode(value);
        if (property.array && (!property.scalar || !property.accepts(field))) {
            var items = object.putArray(key);
            // A blank header or path array property is present, with zero items.
            if (!value.isEmpty() || ParameterType.is(parameter.getIn(), ParameterType.QUERY)) items.add(field);
        } else {
            object.set(key, field);
        }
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

    private Status validateExplodedObject(Map<String, List<String>> query, ParameterCheck check,
                                          boolean deep, OpenApiOperation operation, QueryField shape) {
        Parameter parameter = check.parameter;
        record Field(String[] path, int anonymous, String group, boolean list, boolean brackets, List<String> values) {}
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
                names = key.substring(prefix.length(), key.length() - 1).split("\\]\\[", MAX_DEEP_OBJECT_DEPTH + 1);
                if (names.length > MAX_DEEP_OBJECT_DEPTH) return invalidQuery(parameter);
            } else {
                if (shape.property(key, false).schema == null) continue;
                names = new String[]{key};
            }

            // Only anonymous rows need grouping before decoding. Explicit keys
            // retain their original text until the container format is known.
            int anonymous = -1;
            String group = null;
            boolean list = brackets;
            if (deep && key.contains("[]")) {
                QueryField field = shape;
                for (int i = 0; i < names.length; i++) {
                    if (field.array && names[i].isEmpty()) {
                        if (anonymous >= 0) return invalidQuery(parameter);
                        anonymous = i;
                        group = key.substring(0, key.indexOf("[]") + 2);
                    }
                    field = field.array && names[i].matches("[0-9]*") ? field.items() : field.property(names[i], true);
                }
                list |= field.array;
                if (group != null && !list) rowCounts.merge(group, entry.getValue().size(), Math::max);
            }
            fields.add(new Field(names, anonymous, group, list, brackets, entry.getValue()));
        }

        QueryNode root = new QueryNode();
        for (Field input : fields) {
            List<String> values = input.values();
            boolean zip = input.anonymous() >= 0 && (!input.list() || rowCounts.getOrDefault(input.group(), 1) == values.size());
            for (int row = 0; row < (zip ? values.size() : 1); row++) {
                if (input.anonymous() >= 0) input.path()[input.anonymous()] = Integer.toString(row);
                List<String> items = zip ? values.subList(row, row + 1) : values;
                // Keep anonymous row positions, but never reserve a path for an absent leaf.
                if (!parameter.isAllowEmptyValue() && items.stream().allMatch(v -> v == null || v.isEmpty())) continue;
                QueryNode node = root;
                for (String name : input.path()) {
                    if (node.values != null) return invalidQuery(parameter);
                    node = node.children.computeIfAbsent(name, ignored -> new QueryNode());
                }
                if (node.values != null || !node.children.isEmpty()) return invalidQuery(parameter);
                node.values = items;
                node.brackets = input.brackets();
            }
        }
        JsonNode value = decode(root, shape, parameter, deep);
        if (value == null) return missingQuery(parameter, operation);
        return value.isMissingNode() ? invalidQuery(parameter) : check.validate(value);
    }

    private static final class QueryNode {
        final Map<String, QueryNode> children = new LinkedHashMap<>();
        List<String> values;
        boolean brackets;
        // Reuse a subtree when the array and map branches share its schema.
        final Map<JsonNode, JsonNode> decoded = new HashMap<>();
    }

    // null means absent, MissingNode means this interpretation is invalid.
    private JsonNode decode(QueryNode node, QueryField shape, Parameter parameter, boolean deep) {
        if (node.values != null) {
            boolean list = node.brackets || node.values.size() > 1;
            if (list && shape.scalar && !shape.array) return MissingNode.getInstance();
            String text = singleValue(node.values, parameter);
            JsonNode field = text == null ? null : new TextNode(text);
            if (list || (shape.array && (!shape.scalar || !shape.accepts(field)))) {
                return readArray(node.values, parameter, true, "form");
            }
            return field;
        }
        if (node.decoded.containsKey(shape.schema)) return node.decoded.get(shape.schema);
        JsonNode result = decodeContainer(node, shape, parameter, deep);
        node.decoded.put(shape.schema, result);
        return result;
    }

    private JsonNode decodeContainer(QueryNode node, QueryField shape, Parameter parameter, boolean deep) {
        if (deep && shape.array) {
            boolean indexed = node.children.keySet().stream().allMatch(key -> key.matches("0|[1-9][0-9]*"));
            if (indexed) {
                JsonNode rows = decodeFields(node, shape, parameter, true, shape.items());
                if (rows != null && !rows.isMissingNode()) {
                    JsonNode array = compactRows((ObjectNode) rows);
                    if (!shape.object || shape.accepts(array)) return array;
                } else if (!shape.object) {
                    return rows;
                }
            } else if (!shape.object) {
                return MissingNode.getInstance();
            }
        }
        // A map can give each numeric key a different value schema. Decode
        // the original values again, never reuse a rejected array's coercions.
        return decodeFields(node, shape, parameter, deep, null);
    }

    private JsonNode decodeFields(QueryNode node, QueryField shape, Parameter parameter, boolean deep, QueryField item) {
        ObjectNode result = Config.getInstance().getMapper().createObjectNode();
        for (var entry : node.children.entrySet()) {
            QueryField field = item == null ? shape.property(entry.getKey(), deep) : item;
            JsonNode value = decode(entry.getValue(), field, parameter, deep);
            if (value == null) continue;
            if (value.isMissingNode()) return value;
            result.set(entry.getKey(), value);
        }
        return result.isEmpty() ? null : result;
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
            Status status = new ParameterCheck(parameter).validateScalars(values);
            if (status != null) return status;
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

    private Status validateHeaderParameters(APIGatewayProxyRequestEvent event, OpenApiOperation operation,
                                            Collection<Parameter> parameters, PropertyChecks properties) {
        for (Parameter parameter : parameters) {
            if (!ParameterType.is(parameter.getIn(), ParameterType.HEADER)) continue;
            Status status = validateHeader(event, operation, parameter, properties);
            if (status != null) return status;
        }
        return null;
    }

    private static boolean isHeaderCopy(List<String> lines, String value) {
        if (lines.isEmpty()) return false;
        String trimmed = trimHeader(value);
        for (String line : lines) {
            if (trimmed.equals(trimHeader(line))) return true;
        }
        if (lines.size() < 2) return false;

        // Match only the ordered join. Preserve commas and whitespace within each original line.
        int offset = 0;
        for (int i = 0; i < lines.size(); i++) {
            if (i > 0) {
                if (offset == trimmed.length() || trimmed.charAt(offset) != ',') return false;
                offset++;
            }
            while (offset < trimmed.length() && headerSpace(trimmed.charAt(offset))) offset++;
            String line = trimHeader(lines.get(i));
            if (!trimmed.startsWith(line, offset)) return false;
            offset += line.length();
            while (offset < trimmed.length() && headerSpace(trimmed.charAt(offset))) offset++;
        }
        return offset == trimmed.length();
    }

    private static String trimHeader(String value) {
        int start = 0;
        int end = value.length();
        while (start < end && headerSpace(value.charAt(start))) start++;
        while (end > start && headerSpace(value.charAt(end - 1))) end--;
        return value.substring(start, end);
    }

    private static boolean headerSpace(char c) {
        return c == ' ' || c == '\t';
    }

    private Status validateHeader(APIGatewayProxyRequestEvent event, OpenApiOperation operation, Parameter parameter, PropertyChecks properties) {
        String name = parameter.getName();
        List<String> values = new ArrayList<>();
        if (event.getMultiValueHeaders() != null) {
            event.getMultiValueHeaders().forEach((key, headers) -> {
                if (name.equalsIgnoreCase(key) && headers != null) {
                    for (String header : headers) {
                        if (header != null) values.add(header);
                    }
                }
            });
        }
        // A custom event may expose a different value through getHeaders().
        // Check that view independently so it cannot change the collection size.
        List<String> singles = new ArrayList<>();
        if (event.getHeaders() != null) {
            event.getHeaders().forEach((key, value) -> {
                if (name.equalsIgnoreCase(key) && value != null && !isHeaderCopy(values, value)) singles.add(value);
            });
        }
        if (values.isEmpty() && singles.isEmpty()) {
            return parameter.isRequired()
                    ? new Status(VALIDATOR_REQUEST_PARAMETER_HEADER_MISSING, name, operation.getPathString().original())
                    : null;
        }
        ParameterCheck check = new ParameterCheck(parameter, properties);
        ParameterShape shape = new ParameterShape(parameter.getSchema());
        if (!values.isEmpty()) {
            Status status = validateSimple(values, check, shape, false);
            if (status != null) return status;
        }
        return singles.isEmpty() ? null : validateSimple(singles, check, shape, false);
    }

    private Status validateSimple(List<String> values, ParameterCheck check, ParameterShape shape, boolean encoded) {
        Parameter parameter = check.parameter;
        boolean header = ParameterType.is(parameter.getIn(), ParameterType.HEADER);
        if (!shape.array && !shape.object) return check.validateScalars(values, encoded);

        // Preserve scalar text (including commas) before trying simple-style decoding.
        // Repeated lines form a single list when the parameter allows arrays.
        if (shape.scalar) {
            List<String> candidates = shape.array && values.size() > 1
                    ? values.stream().filter(value -> !value.isBlank()).toList() : values;
            if (!shape.array || candidates.size() == 1) {
                Status scalar = check.validateScalars(candidates, encoded);
                if (scalar == null || !SchemaValidator.VALIDATOR_SCHEMA.equals(scalar.getCode())) return scalar;
            }
        }

        List<String> parts = new ArrayList<>();
        boolean compact = shape.object && !parameter.isExplode();
        for (String value : values) {
            String[] items = value.split(",", -1);
            for (int i = 0; i < items.length; i++) {
                String item = header ? items[i].trim() : items[i];
                // In a compact object, "role," supplies an empty value, whereas
                // "role,admin," ends a complete pair with an extra separator.
                boolean trailingKey = i == items.length - 1 && parts.size() % 2 == 0;
                if (header && item.isEmpty() && (!compact || trailingKey)) continue;
                parts.add(item);
            }
        }
        Status arrayError = null;
        if (shape.array) {
            var array = Config.getInstance().getMapper().createArrayNode();
            for (String part : parts) {
                if (!header || !part.isEmpty()) array.add(encoded ? decodePathSegment(part) : part);
            }
            arrayError = check.validate(array);
            if (arrayError == null || !shape.object || !SchemaValidator.VALIDATOR_SCHEMA.equals(arrayError.getCode())) {
                return arrayError;
            }
        }
        return validateSimpleObject(parts, check, new QueryField(check, shape), arrayError, encoded);
    }

    private Status validateSimpleObject(List<String> parts, ParameterCheck check, QueryField root,
                                        Status arrayError, boolean encoded) {
        Parameter parameter = check.parameter;
        var object = Config.getInstance().getMapper().createObjectNode();
        boolean explode = parameter.isExplode();
        for (int i = 0; i < parts.size(); i++) {
            String key = parts.get(i);
            String value;
            if (explode) {
                int equals = key.indexOf('=');
                if (equals < 1) return invalidSimple(parameter, arrayError);
                value = key.substring(equals + 1);
                key = key.substring(0, equals);
                if (ParameterType.is(parameter.getIn(), ParameterType.HEADER)) {
                    value = value.trim();
                    key = key.trim();
                }
            } else {
                if (++i == parts.size()) return invalidSimple(parameter, arrayError);
                value = parts.get(i);
            }
            if (encoded) {
                key = decodePathSegment(key);
                value = decodePathSegment(value);
            }
            if (key.isEmpty() || object.has(key)) return invalidSimple(parameter, arrayError);
            putCompactField(object, key, value, root.property(key, true), parameter);
        }
        return check.validate(object);
    }

    private static Status invalidSimple(Parameter parameter, Status arrayError) {
        if (arrayError != null) return arrayError;
        return new Status(SchemaValidator.VALIDATOR_SCHEMA, "Invalid " + parameter.getIn() + " serialization for " + parameter.getName());
    }

    /**
     * Checks one scalar occurrence without modifying the parameter or requiring an event.
     * Use a validator configured with the same OpenAPI document as the resolved parameter.
     * Pass decoded query text or a single header value, without JSON quoting or further URL decoding.
     * Null and disallowed empty query values are absent. Presence and required checks belong to
     * {@link #validateRequest}, as do collection constraints. Do not call this per array item.
     *
     * @param value scalar text supplied by the gateway, or null for an absent value
     * @param parameter effective, resolved OpenAPI parameter
     * @return null for absent, valid or unconstrained values (including content-only declarations),
     *         ERR11004 for a schema mismatch or ERR11003 if the schema cannot be loaded
     */
    public Status validateParameterValue(final String value, final Parameter parameter) {
        requireNonNull(parameter, "A parameter is required");
        if (value == null || (value.isEmpty() && ParameterType.is(parameter.getIn(), ParameterType.QUERY)
                && !parameter.isAllowEmptyValue())) return null;
        return new ParameterCheck(parameter).validate(value);
    }

    // One instance per effective parameter per request. Defer compilation until a
    // value is present and reuse it for all occurrences and alternative forms.
    private final class ParameterCheck {
        private final Parameter parameter;
        private final PropertyChecks properties;
        private JsonNode schema;
        private Function<JsonNode, Status> validator;

        ParameterCheck(Parameter parameter) {
            this(parameter, new PropertyChecks());
        }

        ParameterCheck(Parameter parameter, PropertyChecks properties) {
            this.properties = properties;
            this.parameter = parameter;
        }

        JsonNode schema() {
            if (schema == null) schema = SchemaValidator.validationSchema((SchemaImpl) parameter.getSchema());
            return schema;
        }

        Status validateScalars(List<String> values) {
            return validateScalars(values, false);
        }

        Status validateScalars(List<String> values, boolean encoded) {
            for (String value : values) {
                Status status = validate(encoded ? decodePathSegment(value) : value);
                if (status != null) return status;
            }
            return null;
        }

        Status validate(String value) {
            return validate(new TextNode(value));
        }

        Status validate(JsonNode value) {
            if (validator == null) validator = prepare();
            return validator.apply(value);
        }

        private Function<JsonNode, Status> prepare() {
            JsonNode model = schema();
            if (model == null || model.isMissingNode()) {
                // A missing schema is permitted for content parameters, but a broken reference must fail.
                JsonNode source = Overlay.getParsedJson((ParameterImpl) parameter);
                if (source != null && source.isObject() && !source.has("schema")) return value -> null;
                LOG.error("Unable to load schema for {} parameter {}", parameter.getIn(), parameter.getName());
                return value -> new Status(SchemaValidator.VALIDATOR_SCHEMA_INVALID_JSON, "Unable to load parameter schema");
            }
            boolean collections = ParameterType.is(parameter.getIn(), ParameterType.QUERY)
                    || ParameterType.is(parameter.getIn(), ParameterType.HEADER)
                    || ParameterType.is(parameter.getIn(), ParameterType.PATH);
            return schemaValidator.prepareParameter(model, parameter.getName(), collections);
        }
    }
}
