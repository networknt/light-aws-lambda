package com.networknt.aws.lambda.validator;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.networknt.config.Config;
import com.networknt.jsonoverlay.Overlay;
import com.networknt.oas.model.MediaType;
import com.networknt.oas.model.Parameter;
import com.networknt.oas.model.RequestBody;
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

import static com.networknt.aws.lambda.utility.HeaderKey.CONTENT_TYPE;
import static java.util.Objects.requireNonNull;

public class RequestValidator {
    static final Logger LOG = LoggerFactory.getLogger(RequestValidator.class);
    static final String VALIDATOR_REQUEST_BODY_UNEXPECTED = "ERR11013";
    static final String VALIDATOR_REQUEST_BODY_MISSING = "ERR11014";
    static final String VALIDATOR_REQUEST_PARAMETER_HEADER_MISSING = "ERR11017";
    static final String VALIDATOR_REQUEST_PARAMETER_QUERY_MISSING = "ERR11000";
    static final String CONTENT_TYPE_MISMATCH = "ERR10015";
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
        if(status != null) return status;
        String contentType = Optional.ofNullable(requestEvent.getHeaders())
                .flatMap(headers -> MapUtil.getValueIgnoreCase(headers, CONTENT_TYPE))
                .orElse(null);
        if (contentType == null || contentType.regionMatches(true, 0, JSON_MEDIA_TYPE, 0, JSON_MEDIA_TYPE.length())) {
            String body = requestEvent.getBody();
            // skip the body validation if body parser is not in the request chain.
            if(body == null || validatorConfig.isSkipBodyValidation()) return null;
            status = validateRequestBody(body, openApiOperation);
        }
        return status;
    }

    private Status validateRequestBody(String requestBody, final OpenApiOperation openApiOperation) {
        final RequestBody specBody = openApiOperation.getOperation().getRequestBody();

        if (requestBody != null && specBody == null) {
            return new Status(VALIDATOR_REQUEST_BODY_UNEXPECTED, openApiOperation.getMethod(), openApiOperation.getPathString().original());
        }

        if (specBody == null || !Overlay.isPresent((RequestBodyImpl)specBody)) {
            return null;
        }

        if (requestBody == null) {
            if (specBody.getRequired() != null && specBody.getRequired()) {
                return new Status(VALIDATOR_REQUEST_BODY_MISSING, openApiOperation.getMethod(), openApiOperation.getPathString().original());
            }
            return null;
        }
        // the body can be converted to JsonNode here. If not, an error is returned.
        JsonNode requestNode = null;
        requestBody = requestBody.trim();
        if(requestBody.startsWith("{") || requestBody.startsWith("[")) {
            try {
                requestNode = Config.getInstance().getMapper().readTree(requestBody);
            } catch (Exception e) {
                return new Status(CONTENT_TYPE_MISMATCH, "application/json");
            }
        } else {
            return new Status(CONTENT_TYPE_MISMATCH, "application/json");
        }
        final MediaType mediaType = findJsonMediaType(specBody);
        if (mediaType == null) {
            // the operation does not accept JSON.
            return new Status(CONTENT_TYPE_MISMATCH, JSON_MEDIA_TYPE);
        }
        return schemaValidator.validate(requestNode,
                Overlay.toJson((SchemaImpl)mediaType.getSchema()),
                false, validatorConfig.isHandleNullableField());
    }

    /**
     * Find the media type that applies to a JSON request body. The most specific key wins: an exact key, a key that
     * differs only in case or parameters, then the application/* and *&#47;* ranges.
     */
    private static MediaType findJsonMediaType(final RequestBody specBody) {
        final MediaType exact = specBody.getContentMediaType(JSON_MEDIA_TYPE);
        if (exact != null) return exact;
        for (String candidate : List.of(JSON_MEDIA_TYPE, "application/*", "*/*")) {
            for (String key : specBody.getContentMediaTypes().keySet()) {
                if (candidate.equalsIgnoreCase(key.split(";", 2)[0].trim())) {
                    return specBody.getContentMediaType(key);
                }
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

        return validateHeaderParameters(requestEvent, openApiOperation, effective.values());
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

    private Status validateQueryParameters(final APIGatewayProxyRequestEvent requestEvent,
                                           final OpenApiOperation openApiOperation, final Collection<Parameter> parameters) {
        ValidationResult result = validateDeserializedValues(requestEvent, parameters, ParameterType.QUERY);

        if (null!=result.getStatus() || result.getSkippedParameters().isEmpty()) {
            return result.getStatus();
        }

        // validate values that cannot be deserialized or do not need to be deserialized
        Optional<Status> optional = result.getSkippedParameters()
                .stream()
                .map(p -> validateQueryParameter(requestEvent, openApiOperation, p))
                .filter(s -> s != null)
                .findFirst();

        return optional.orElse(null);
    }


    private Status validateQueryParameter(final APIGatewayProxyRequestEvent requestEvent,
                                          final OpenApiOperation openApiOperation,
                                          final Parameter queryParameter) {

        String queryParameterValue = requestEvent.getQueryStringParameters() != null ? requestEvent.getQueryStringParameters().get(queryParameter.getName()) : null;
        if ((queryParameterValue == null || queryParameterValue.isEmpty())) {
            if(queryParameter.getRequired() != null && queryParameter.getRequired()) {
                return new Status(VALIDATOR_REQUEST_PARAMETER_QUERY_MISSING, queryParameter.getName(), openApiOperation.getPathString().original());
            }
        } else {
            return validateParameterValue(queryParameterValue, queryParameter);
        }
        return null;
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
        if (headerValue.isEmpty()) {
            if (headerParameter.isRequired()) {
                return new Status(VALIDATOR_REQUEST_PARAMETER_HEADER_MISSING, headerParameter.getName(), openApiOperation.getPathString().original());
            }
        } else {
            return validateParameterValue(headerValue.get(), headerParameter);
        }
        return null;
    }


    private Status validateParameterValue(final String value, final Parameter parameter) {
        SchemaImpl model = (SchemaImpl) parameter.getSchema();
        JsonNode schema = model == null ? null : Overlay.toJson(model);
        if (schema == null || schema.isMissingNode()) {
            // The parser also emits a missing node for unresolved refs and unsupported keywords.
            JsonNode source = Overlay.getParsedJson((ParameterImpl) parameter);
            if (source != null && source.isObject() && !source.has("schema")) return null;
            // The model has followed any ref: an empty target is an empty object, a broken ref is a missing node.
            JsonNode resolved = model == null ? null : Overlay.getParsedJson(model);
            if (resolved != null && resolved.isObject() && resolved.isEmpty()) return null;
            LOG.error("Unable to load schema for {} parameter {}", parameter.getIn(), parameter.getName());
            return new Status(SchemaValidator.VALIDATOR_SCHEMA_INVALID_JSON, "Unable to load parameter schema");
        }
        return schemaValidator.validate(new TextNode(value), schema, parameter.getName());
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
                case QUERY:
                    return requestEvent.getQueryStringParameters() != null ? requestEvent.getQueryStringParameters().get(name) : null;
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
