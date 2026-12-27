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
        return validateParameters(
                """
                {"name":"X-Path","in":"header","schema":{"type":"string"}}
                """,
                """
                {"name":"X-Operation","in":"header",%s"schema":{"type":"string"}}
                """.formatted(required), headers);
    }

    private Status validateParameters(String pathParameter, String operationParameter, Map<String, String> headers) throws Exception {
        var spec = (OpenApi3) new OpenApiParser().parse("""
                {"openapi":"3.0.3","info":{"title":"headers","version":"1"},
                 "paths":{"/pets":{"parameters":[%s],
                 "get":{"parameters":[%s],
                 "responses":{"200":{"description":"OK"}}}}}}
                """.formatted(pathParameter, operationParameter), Path.of("headers.json").toUri().toURL(), false);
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

    private static final String REQUIRED_TENANT = """
            {"name":"X-Tenant","in":"header","required":true,"schema":{"type":"string","enum":["old"]}}
            """;

    @Test
    void operationHeaderReplacesPathRequirementAndSchemaIgnoringCase() throws Exception {
        String override = """
                {"name":"x-tenant","in":"header","required":false,"schema":{"type":"string","enum":["new"]}}
                """;
        assertNull(validateParameters(REQUIRED_TENANT, override, Map.of()));
        assertNull(validateParameters(REQUIRED_TENANT, override, Map.of("X-Tenant", "new")));
        assertEquals(SchemaValidator.VALIDATOR_SCHEMA,
                validateParameters(REQUIRED_TENANT, override, Map.of("X-Tenant", "old")).getCode());
    }

    @Test
    void overridingOneHeaderKeepsOtherPathHeadersRequired() throws Exception {
        String pathHeaders = REQUIRED_TENANT + """
                ,{"name":"X-Region","in":"header","required":true,"schema":{"type":"string"}}
                """;
        String override = """
                {"name":"x-tenant","in":"header","required":false,"schema":{"type":"string"}}
                """;
        assertEquals(RequestValidator.VALIDATOR_REQUEST_PARAMETER_HEADER_MISSING,
                validateParameters(pathHeaders, override, Map.of()).getCode());
        assertNull(validateParameters(pathHeaders, override, Map.of("X-Region", "west")));
    }

    @Test
    void otherParametersDoNotOverrideRequiredPathHeader() throws Exception {
        String query = """
                {"name":"X-Tenant","in":"query","schema":{"type":"string"}}
                """;
        String otherHeader = """
                {"name":"X-Other","in":"header","schema":{"type":"string"}}
                """;
        assertEquals(RequestValidator.VALIDATOR_REQUEST_PARAMETER_HEADER_MISSING,
                validateParameters(REQUIRED_TENANT, query, Map.of()).getCode());
        assertEquals(RequestValidator.VALIDATOR_REQUEST_PARAMETER_HEADER_MISSING,
                validateParameters(REQUIRED_TENANT, otherHeader, Map.of()).getCode());
    }
}
