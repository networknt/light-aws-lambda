package com.networknt.aws.lambda.validator;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.oas.OpenApiParser;
import com.networknt.oas.model.OpenApi3;
import com.networknt.openapi.ApiNormalisedPath;
import com.networknt.openapi.OpenApiOperation;
import com.networknt.openapi.ValidatorConfig;
import com.networknt.status.Status;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RequestBodyValidationTest {
    private static final String JSON = "application/json";
    private static final String STRING = """
            {"required":true,"content":{"application/json":{"schema":{"type":"string","enum":["café"]}}}}
            """;

    private Status validate(String declaration, String contentType, String body, boolean encoded) throws Exception {
        var event = new APIGatewayProxyRequestEvent().withHttpMethod("POST").withPath("/items")
                .withBody(body).withIsBase64Encoded(encoded);
        if (contentType != null) event.setHeaders(Map.of("content-type", contentType));
        return validate(declaration, event, ValidatorConfig.load());
    }

    private Status validate(String declaration, APIGatewayProxyRequestEvent event, ValidatorConfig config) throws Exception {
        String field = declaration == null ? "" : "\"requestBody\":" + declaration + ",";
        var spec = (OpenApi3) new OpenApiParser().parse("""
                {"openapi":"3.0.3","info":{"title":"body","version":"1"},
                 "paths":{"/items":{"post":{%s"responses":{"200":{"description":"OK"}}}}}}
                """.formatted(field), Path.of("body.json").toUri().toURL(), false);
        var path = spec.getPath("/items");
        var normalized = new ApiNormalisedPath("/items", "");
        var operation = new OpenApiOperation(normalized, path, "post", path.getOperation("post"));
        return new RequestValidator(new SchemaValidator(spec), config).validateRequest(normalized, event, operation);
    }

    @Test
    void undeclaredMediaTypesCannotBypassValidation() throws Exception {
        for (String type : new String[]{"text/plain", "application/json-patch+json", "application/json-seq",
                "application/jsonl", "application/*", "*/*", " ", "invalid"}) {
            Status status = validate(STRING, type, "{}", false);
            assertNotNull(status, type);
            assertEquals(415, status.getStatusCode(), type);
            assertEquals("ERR11108", status.getCode(), type);
        }
    }

    @Test
    void declaredNonJsonTypesAndRangesDoNotUseTheJsonParser() throws Exception {
        for (String type : new String[]{"application/json-patch+json", "application/json-seq", "application/jsonl",
                "text/*", "*/*"}) {
            String declaration = """
                    {"content":{"%s":{"schema":{"type":"string"}}}}
                    """.formatted(type);
            String sent = type.contains("*") ? "Text/Plain" : type;
            assertNull(validate(declaration, sent + "; charset=utf-8", "plain text", false), type);
        }
    }

    @Test
    void missingBodyChecksRequirementBeforeContentType() throws Exception {
        for (String body : new String[]{null, ""}) {
            Status status = validate(STRING, "text/plain", body, false);
            assertNotNull(status);
            assertEquals("ERR11014", status.getCode());
            assertNull(validate(STRING.replace("true", "false"), JSON, body, false));
            assertNull(validate(null, JSON, body, false));
        }
    }

    @Test
    void unexpectedBodyIsRejectedEvenWithNonJsonContentType() throws Exception {
        for (String type : new String[]{JSON, "text/plain", null}) {
            Status status = validate(null, type, "{}", false);
            assertNotNull(status);
            assertEquals("ERR11013", status.getCode());
        }
    }

    @Test
    void scalarJsonIsParsedAndValidated() throws Exception {
        assertNull(validate(STRING, " Application/JSON ; charset=UTF-8", "\"café\"", false));
        assertNull(validate(STRING, null, "\"café\"", false));
        for (String value : new String[]{"null", "false", "42", "\"wrong\""}) {
            assertEquals("ERR11004", validate(STRING, JSON, value, false).getCode(), value);
        }
        String number = """
                {"content":{"application/json":{"schema":{"type":"number"}}}}
                """;
        assertNull(validate(number, JSON, "42", false));
    }

    @Test
    void malformedEmptyAndTrailingJsonAreRejected() throws Exception {
        for (String body : new String[]{"  ", "{", "invalid", "\"café\" true"}) {
            assertEquals("ERR10015", validate(STRING, JSON, body, false).getCode(), body);
        }
    }

    @Test
    void base64IsDecodedOnceWithoutChangingTheEvent() throws Exception {
        String encoded = Base64.getEncoder().encodeToString("\"café\"".getBytes(StandardCharsets.UTF_8));
        var event = new APIGatewayProxyRequestEvent().withBody(encoded).withIsBase64Encoded(true);
        assertNull(validate(STRING, event, ValidatorConfig.load()));
        assertEquals(encoded, event.getBody());
        assertTrue(event.getIsBase64Encoded());
        assertEquals("ERR11004", validate(STRING, JSON, "e30=", true).getCode());
        assertEquals("ERR10015", validate(STRING, JSON, "bad!", true).getCode());
        assertEquals("ERR10015", validate(STRING, JSON, "Iv8i", true).getCode());
        assertEquals("ERR10015", validate(STRING, JSON, encoded, false).getCode());
    }

    @Test
    void skipBodyValidationBypassesAllBodyChecks() throws Exception {
        var config = ValidatorConfig.load("validator-skip-body");
        assertTrue(config.isSkipBodyValidation());
        var event = new APIGatewayProxyRequestEvent();
        assertNull(validate(STRING, event, config));
        event.setBody("not JSON");
        assertNull(validate(null, event, config));
        assertNull(validate(STRING, event, config));
    }

    @Test
    void multiValueContentTypeMustAgreeWithSingleHeader() throws Exception {
        var event = new APIGatewayProxyRequestEvent().withBody("\"café\"")
                .withMultiValueHeaders(Map.of("Content-Type", List.of("text/plain")));
        var config = ValidatorConfig.load();
        assertEquals(415, validate(STRING, event, config).getStatusCode());
        event.setHeaders(Map.of("content-type", JSON));
        assertEquals(415, validate(STRING, event, config).getStatusCode());
        event.setMultiValueHeaders(Map.of("Content-Type", List.of(JSON, "text/plain")));
        assertEquals(415, validate(STRING, event, config).getStatusCode());
        event.setMultiValueHeaders(Map.of("Content-Type", List.of("Application/JSON; charset=utf-8")));
        assertNull(validate(STRING, event, config));
    }
}
