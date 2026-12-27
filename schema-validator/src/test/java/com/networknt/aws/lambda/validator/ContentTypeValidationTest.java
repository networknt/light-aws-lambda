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
    private Status validate(Map<String, String> headers) throws Exception {
        var spec = (OpenApi3) new OpenApiParser().parse("""
                {"openapi":"3.0.3","info":{"title":"body","version":"1"},
                 "paths":{"/items":{"post":{"requestBody":{"content":{
                  "application/json":{"schema":{"type":"object"}},
                  "text/plain":{"schema":{"type":"string"}}}},
                  "responses":{"200":{"description":"OK"}}}}}}
                """, Path.of("body.json").toUri().toURL(), false);
        var path = spec.getPath("/items");
        var normalized = new ApiNormalisedPath("/items", "");
        var operation = new OpenApiOperation(normalized, path, "post", path.getOperation("post"));
        var request = new APIGatewayProxyRequestEvent().withPath("/items").withHttpMethod("POST")
                .withHeaders(headers).withBody("plain text");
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
}
