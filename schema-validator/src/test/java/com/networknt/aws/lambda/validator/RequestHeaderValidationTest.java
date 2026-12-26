package com.networknt.aws.lambda.validator;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.oas.OpenApiParser;
import com.networknt.oas.model.OpenApi3;
import com.networknt.openapi.ApiNormalisedPath;
import com.networknt.openapi.OpenApiOperation;
import com.networknt.openapi.ValidatorConfig;
import com.networknt.status.Status;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class RequestHeaderValidationTest {
    private Status validate(String required, Map<String, String> headers) throws Exception {
        var spec = (OpenApi3) new OpenApiParser().parse("""
                {"openapi":"3.0.3","info":{"title":"headers","version":"1"},
                 "paths":{"/pets":{"parameters":[{"name":"X-Path","in":"header","schema":{"type":"string"}}],
                 "get":{"parameters":[{"name":"X-Operation","in":"header",%s"schema":{"type":"string"}}],
                 "responses":{"200":{"description":"OK"}}}}}}
                """.formatted(required), Path.of("headers.json").toUri().toURL(), false);
        var path = spec.getPath("/pets");
        var normalized = new ApiNormalisedPath("/pets", "");
        var operation = new OpenApiOperation(normalized, path, "get", path.getOperation("get"));
        var request = new APIGatewayProxyRequestEvent().withPath("/pets").withHttpMethod("GET").withHeaders(headers);
        return new RequestValidator(new SchemaValidator(spec), ValidatorConfig.load())
                .validateRequest(normalized, request, operation);
    }

    @Test
    void omittedRequiredDefaultsToOptional() throws Exception {
        assertNull(validate("", Map.of()));
        assertNull(validate("\"required\":false,", null));
    }

    @Test
    void requiredHeaderIsStillCheckedIgnoringCase() throws Exception {
        assertEquals(RequestValidator.VALIDATOR_REQUEST_PARAMETER_HEADER_MISSING,
                validate("\"required\":true,", null).getCode());
        assertNull(validate("\"required\":true,", Map.of("x-operation", "value")));
    }
}
