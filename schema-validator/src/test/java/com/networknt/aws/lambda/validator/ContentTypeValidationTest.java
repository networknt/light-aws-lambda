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

import static org.junit.jupiter.api.Assertions.*;

class ContentTypeValidationTest {
    private static final String JSON_AND_TEXT = """
            "application/json":{"schema":{"type":"object","required":["name"]}},
            "text/plain":{"schema":{"type":"string"}}
            """;

    private Status validate(Map<String, String> headers) throws Exception {
        return validate(JSON_AND_TEXT, headers, "plain text");
    }

    private Status validate(String content, Map<String, String> headers, String body) throws Exception {
        var spec = (OpenApi3) new OpenApiParser().parse("""
                {"openapi":"3.0.3","info":{"title":"body","version":"1"},
                 "paths":{"/items":{"post":{"requestBody":{"content":{%s}},
                  "responses":{"200":{"description":"OK"}}}}}}
                """.formatted(content), Path.of("body.json").toUri().toURL(), false);
        var path = spec.getPath("/items");
        var normalized = new ApiNormalisedPath("/items", "");
        var operation = new OpenApiOperation(normalized, path, "post", path.getOperation("post"));
        var request = new APIGatewayProxyRequestEvent().withPath("/items").withHttpMethod("POST")
                .withHeaders(headers).withBody(body);
        return new RequestValidator(new SchemaValidator(spec), ValidatorConfig.load())
                .validateRequest(normalized, request, operation);
    }

    @Test
    void nonJsonContentTypeIgnoresHeaderNameCase() throws Exception {
        for (String name : new String[]{"Content-Type", "content-type", "CoNtEnT-TyPe"}) {
            assertNull(validate(Map.of(name, "text/plain")), name);
        }
    }

    @Test
    void jsonAndAbsentContentTypeStillValidateBody() throws Exception {
        assertEquals("ERR10015", validate(Map.of("content-type", "application/json")).getCode());
        assertEquals("ERR10015", validate(Map.of()).getCode());
        assertEquals("ERR10015", validate(null).getCode());
    }

    @Test
    void jsonMediaTypeIgnoresCaseWithOrWithoutParameters() throws Exception {
        for (String type : new String[]{"Application/JSON", "APPLICATION/Json; charset=UTF-8"}) {
            Status status = validate(Map.of("content-type", type));
            assertNotNull(status, type);
            assertEquals("ERR10015", status.getCode(), type);
        }
    }

    @Test
    void mixedCaseJsonIsValidatedAgainstTheSchema() throws Exception {
        var headers = Map.of("Content-Type", "Application/JSON");
        assertNull(validate(JSON_AND_TEXT, headers, "{\"name\":\"cat\"}"));
        assertEquals(SchemaValidator.VALIDATOR_SCHEMA, validate(JSON_AND_TEXT, headers, "{}").getCode());
    }

    @Test
    void specJsonMediaTypeIgnoresCaseAndParameters() throws Exception {
        for (String key : new String[]{"Application/JSON", "application/json; charset=utf-8"}) {
            String content = """
                    "%s":{"schema":{"type":"object","required":["name"]}}
                    """.formatted(key);
            for (String type : new String[]{"application/json", "Application/JSON"}) {
                var headers = Map.of("Content-Type", type);
                assertNull(validate(content, headers, "{\"name\":\"cat\"}"), key);
                assertEquals(SchemaValidator.VALIDATOR_SCHEMA, validate(content, headers, "{}").getCode(), key);
            }
        }
    }

    @Test
    void jsonBodyIsRejectedWhenSpecDeclaresNoJson() throws Exception {
        String xml = """
                "application/xml":{"schema":{"type":"object"}}
                """;
        for (String type : new String[]{"application/json", "Application/JSON"}) {
            assertEquals(RequestValidator.CONTENT_TYPE_MISMATCH,
                    validate(xml, Map.of("Content-Type", type), "{}").getCode(), type);
        }
        assertEquals(RequestValidator.CONTENT_TYPE_MISMATCH, validate(xml, Map.of(), "{}").getCode());
    }
}
