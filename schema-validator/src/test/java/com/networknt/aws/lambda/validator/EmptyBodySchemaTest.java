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

class EmptyBodySchemaTest {
    private static final String COMPONENTS = """
            "components":{"schemas":{
              "Any":{},
              "Alias":{"$ref":"#/components/schemas/Any"},
              "Envelope":{"type":"object","properties":{"data":{},"n":{"type":"integer"}}}
            }},
            """;

    private Status validate(String components, String media, String body) throws Exception {
        var spec = (OpenApi3) new OpenApiParser().parse("""
                {"openapi":"3.0.3","info":{"title":"schemas","version":"1"},%s
                 "paths":{"/items":{"post":{"requestBody":{"required":true,"content":{"application/json":%s}},
                 "responses":{"200":{"description":"OK"}}}}}}
                """.formatted(components, media), Path.of("schemas.json").toUri().toURL(), false);
        var path = spec.getPath("/items");
        var normalized = new ApiNormalisedPath("/items", "");
        var operation = new OpenApiOperation(normalized, path, "post", path.getOperation("post"));
        var request = new APIGatewayProxyRequestEvent().withPath("/items").withHttpMethod("POST").withBody(body);
        return new RequestValidator(new SchemaValidator(spec), ValidatorConfig.load())
                .validateRequest(normalized, request, operation);
    }

    @Test
    void absentAndEmptySchemasStillRequireValidJson() throws Exception {
        for (String components : new String[]{"", COMPONENTS}) {
            for (String media : new String[]{"{}", "{\"schema\":{}}"}) {
                for (String body : new String[]{"{}", "[1]", "null", "42", "\"text\""}) {
                    assertNull(validate(components, media, body), body);
                }
                assertEquals("ERR10015", validate(components, media, "{").getCode());
                assertEquals("ERR11014", validate(components, media, null).getCode());
            }
        }
    }

    @Test
    void inlineFreeFormPropertyKeepsSiblingConstraints() throws Exception {
        checkEnvelope("", """
                {"schema":{"type":"object","properties":{"data":{},"n":{"type":"integer"}}}}
                """);
    }

    @Test
    void freeFormComponentReferencesWorkDirectlyAndThroughAliases() throws Exception {
        for (String name : new String[]{"Any", "Alias"}) {
            assertNull(validate(COMPONENTS, """
                    {"schema":{"$ref":"#/components/schemas/%s"}}
                    """.formatted(name), "42"));
            checkEnvelope(COMPONENTS, """
                    {"schema":{"type":"object","properties":{
                      "data":{"$ref":"#/components/schemas/%s"},"n":{"type":"integer"}}}}
                    """.formatted(name));
        }
    }

    @Test
    void bodySchemaCanReferenceAnEnvelopeWithAnEmptyProperty() throws Exception {
        checkEnvelope(COMPONENTS, """
                {"schema":{"$ref":"#/components/schemas/Envelope"}}
                """);
    }

    private void checkEnvelope(String components, String media) throws Exception {
        assertNull(validate(components, media, "{}"));
        assertNull(validate(components, media, "{\"data\":42,\"n\":3}"));
        assertNull(validate(components, media, "{\"data\":{\"nested\":[true]}}"));
        assertEquals("ERR11004", validate(components, media, "{\"data\":null,\"n\":\"wrong\"}").getCode());
    }

    @Test
    void nestedReferencesKeepComponentAndArrayConstraints() throws Exception {
        String media = """
                {"schema":{"type":"array","items":{"$ref":"#/components/schemas/Envelope"}}}
                """;
        assertNull(validate(COMPONENTS, media, "[{\"data\":[1],\"n\":2}]"));
        assertEquals("ERR11004", validate(COMPONENTS, media, "[{\"n\":false}]").getCode());
    }

    @Test
    void emptyPropertiesWithinComposedSchemasRemainUnconstrained() throws Exception {
        checkEnvelope(COMPONENTS, """
                {"schema":{"allOf":[{"type":"object","properties":{"data":{}}},
                                    {"properties":{"n":{"type":"integer"}}}]}}
                """);
    }

    @Test
    void componentSnapshotIncludesEditsMadeBeforeConstruction() throws Exception {
        var spec = (OpenApi3) new OpenApiParser().parse("""
                {"openapi":"3.0.3","info":{"title":"edits","version":"1"},"paths":{},
                 "components":{"schemas":{"Value":{"type":"string"}}}}
                """, Path.of("edits.json").toUri().toURL(), false);
        spec.getSchema("Value").setType("integer");
        var validator = new SchemaValidator(spec);
        spec.getSchema("Value").setType("boolean");
        var mapper = com.networknt.config.Config.getInstance().getMapper();
        var ref = mapper.readTree("""
                {"$ref":"#/components/schemas/Value"}
                """);
        assertNull(validator.validate(mapper.readTree("7"), ref, false, false));
        assertEquals("ERR11004", validator.validate(mapper.readTree("\"str\""), ref, false, false).getCode());
    }

    @Test
    void unresolvedReferenceIsNotAnEmptySchema() throws Exception {
        assertEquals("ERR11003", validate(COMPONENTS, """
                {"schema":{"$ref":"#/components/schemas/Unknown"}}
                """, "{}").getCode());
    }

    @Test
    void parsedSchemaRetainsConstraintsDroppedByTheOverlay() throws Exception {
        String media = """
                {"schema":{"type":"string","const":"ok"}}
                """;
        assertNull(validate("", media, "\"ok\""));
        assertEquals("ERR11004", validate("", media, "\"wrong\"").getCode());
    }
}
