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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ExclusiveBoundsTest {
    private static final String BOUNDS = """
            {"type":"integer","minimum":0,"exclusiveMinimum":true,"maximum":10,"exclusiveMaximum":true}
            """;

    private Status validate(String schema, String body, String query) throws Exception {
        var spec = (OpenApi3) new OpenApiParser().parse("""
                {"openapi":"3.0.3","info":{"title":"bounds","version":"1"},
                 "components":{"schemas":{"Range":%s}},
                 "paths":{"/items":{"post":{
                   "parameters":[{"in":"query","name":"count","schema":%s}],
                   "requestBody":{"content":{"application/json":{"schema":%s}}},
                   "responses":{"200":{"description":"OK"}}}}}}
                """.formatted(BOUNDS, BOUNDS, schema), Path.of("bounds.json").toUri().toURL(), false);
        var path = spec.getPath("/items");
        var normalized = new ApiNormalisedPath("/items", "");
        var operation = new OpenApiOperation(normalized, path, "post", path.getOperation("post"));
        var event = new APIGatewayProxyRequestEvent().withPath("/items").withHttpMethod("POST").withBody(body);
        if (query != null) event.withQueryStringParameters(java.util.Map.of("count", query));
        return new RequestValidator(new SchemaValidator(spec), ValidatorConfig.load())
                .validateRequest(normalized, event, operation);
    }

    @Test
    void exclusiveMinimumRejectsOnlyValuesAtOrBelowTheLimit() throws Exception {
        String schema = """
                {"type":"number","minimum":0.5,"exclusiveMinimum":true}
                """;
        assertNull(validate(schema, "0.6", null));
        assertEquals("ERR11004", validate(schema, "0.5", null).getCode());
        assertEquals("ERR11004", validate(schema, "0.4", null).getCode());
    }

    @Test
    void exclusiveMaximumRejectsOnlyValuesAtOrAboveTheLimit() throws Exception {
        String schema = """
                {"type":"integer","maximum":0,"exclusiveMaximum":true}
                """;
        assertNull(validate(schema, "-1", null));
        assertEquals("ERR11004", validate(schema, "0", null).getCode());
        assertEquals("ERR11004", validate(schema, "1", null).getCode());
    }

    @Test
    void falseKeepsInclusiveBounds() throws Exception {
        String schema = """
                {"type":"integer","minimum":0,"exclusiveMinimum":false,"maximum":10,"exclusiveMaximum":false}
                """;
        assertNull(validate(schema, "0", null));
        assertNull(validate(schema, "10", null));
        assertEquals("ERR11004", validate(schema, "-1", null).getCode());
        assertEquals("ERR11004", validate(schema, "11", null).getCode());
    }

    @Test
    void queryParametersUseExclusiveBounds() throws Exception {
        assertNull(validate("{}", null, "5"));
        assertEquals("ERR11004", validate("{}", null, "0").getCode());
        assertEquals("ERR11004", validate("{}", null, "10").getCode());
    }

    @Test
    void nestedSchemasAndComponentReferencesUseExclusiveBounds() throws Exception {
        String schema = """
                {"type":"object","properties":{
                  "minimum":{"allOf":[{"type":"integer","minimum":0,"exclusiveMinimum":true}]},
                  "values":{"type":"array","items":{"$ref":"#/components/schemas/Range"}}}}
                """;
        assertNull(validate(schema, "{\"minimum\":1,\"values\":[9]}", null));
        assertEquals("ERR11004", validate(schema, "{\"minimum\":0}", null).getCode());
        assertEquals("ERR11004", validate(schema, "{\"values\":[10]}", null).getCode());
    }

    @Test
    void standaloneValidationDoesNotModifyTheCallerSchema() throws Exception {
        var mapper = com.networknt.config.Config.getInstance().getMapper();
        var schema = mapper.readTree(BOUNDS);
        var validator = new SchemaValidator();
        assertNull(validator.validate(mapper.readTree("5"), schema, false, false));
        assertEquals("ERR11004", validator.validate(mapper.readTree("10"), schema, false, false).getCode());
        assertEquals(mapper.readTree(BOUNDS), schema);
    }

    @Test
    void openApi30WithoutPatchNumberUsesBooleanModifiers() throws Exception {
        var spec = (OpenApi3) new OpenApiParser().parse("""
                {"openapi":"3.0","info":{"title":"bounds","version":"1"},"paths":{}}
                """, Path.of("bounds.json").toUri().toURL(), false);
        var mapper = com.networknt.config.Config.getInstance().getMapper();
        var validator = new SchemaValidator(spec);
        var schema = mapper.readTree(BOUNDS);
        assertNull(validator.validate(mapper.readTree("5"), schema, false, false));
        assertEquals("ERR11004", validator.validate(mapper.readTree("0"), schema, false, false).getCode());
    }

    @Test
    void openApi31DoesNotAcceptBooleanModifiers() throws Exception {
        var spec = (OpenApi3) new OpenApiParser().parse("""
                {"openapi":"3.1.0","info":{"title":"bounds","version":"1"},"paths":{}}
                """, Path.of("bounds.json").toUri().toURL(), false);
        var mapper = com.networknt.config.Config.getInstance().getMapper();
        var status = new SchemaValidator(spec).validate(mapper.readTree("5"), mapper.readTree(BOUNDS), false, false);
        assertEquals("ERR11003", status.getCode());
    }

    @Test
    void numericBoundsAndLiteralObjectsAreUnchanged() throws Exception {
        var mapper = com.networknt.config.Config.getInstance().getMapper();
        var schema = mapper.readTree("""
                {"properties":{"value":{"exclusiveMaximum":10},
                 "data":{"enum":[{"minimum":0,"exclusiveMinimum":true}]}}}
                """);
        var validator = new SchemaValidator();
        assertNull(validator.validate(mapper.readTree("""
                {"value":9,"data":{"minimum":0,"exclusiveMinimum":true}}
                """), schema, false, false));
        assertEquals("ERR11004", validator.validate(mapper.readTree("{\"value\":10}"), schema, false, false).getCode());
    }
}
