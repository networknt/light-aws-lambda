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
import static org.junit.jupiter.api.Assertions.assertNotNull;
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

    private void checkConstraint(String schema, String valid, String invalid) throws Exception {
        String media = "{\"schema\":" + schema + "}";
        assertNull(validate("", media, valid), schema);
        Status status = validate("", media, invalid);
        assertNotNull(status, schema);
        assertEquals("ERR11004", status.getCode(), schema);
    }

    @Test
    void restoresItemsConstraint() throws Exception {
        checkConstraint("""
                {"type":"array","items":{"const":"ok"}}
                """, "[\"ok\"]", "[\"bad\"]");
    }

    @Test
    void restoresAdditionalPropertiesConstraint() throws Exception {
        checkConstraint("""
                {"type":"object","additionalProperties":{"const":"ok"}}
                """, "{\"key\":\"ok\"}", "{\"key\":\"bad\"}");
    }

    @Test
    void restoresNegatedConstraint() throws Exception {
        checkConstraint("""
                {"type":"string","not":{"const":"bad"}}
                """, "\"ok\"", "\"bad\"");
    }

    @Test
    void restoresPatternProperties() throws Exception {
        checkConstraint("""
                {"type":"object","patternProperties":{"^x":{"type":"integer"}}}
                """, "{\"x\":1,\"y\":\"ok\"}", "{\"x\":\"bad\"}");
    }

    @Test
    void restoredSchemasAlsoUseOpenApi30Bounds() throws Exception {
        checkConstraint("""
                {"type":"object","patternProperties":{"^x":{"minimum":0,"exclusiveMinimum":true}}}
                """, "{\"x\":1}", "{\"x\":0}");
    }

    @Test
    void propertiesNamedLikeKeywordsRemainProperties() throws Exception {
        checkConstraint("""
                {"type":"object","properties":{"const":{"const":"ok"},"not":{"type":"integer"}}}
                """, "{\"const\":\"ok\",\"not\":1}", "{\"const\":\"bad\"}");
    }

    @Test
    void restoresPropertyNames() throws Exception {
        checkConstraint("""
                {"type":"object","propertyNames":{"maxLength":1}}
                """, "{\"x\":1}", "{\"long\":1}");
    }

    @Test
    void restoresNumericExclusiveBounds() throws Exception {
        checkConstraint("""
                {"type":"integer","exclusiveMinimum":0}
                """, "1", "0");
        checkConstraint("""
                {"type":"integer","exclusiveMaximum":0}
                """, "-1", "0");
    }

    @Test
    void restoresKeywordsInComponentSchemas() throws Exception {
        String components = """
                "components":{"schemas":{"List":{"type":"array","items":{"const":"ok"}}}},
                """;
        String media = """
                {"schema":{"type":"object","properties":{"values":{"$ref":"#/components/schemas/List"}}}}
                """;
        assertNull(validate(components, media, "{\"values\":[\"ok\"]}"));
        assertEquals("ERR11004", validate(components, media, "{\"values\":[\"bad\"]}").getCode());
    }

    @Test
    void bodyConstantsStillRequireJsonNumbersAndBooleans() throws Exception {
        checkConstraint("{\"const\":5}", "5", "\"5\"");
        checkConstraint("{\"const\":true}", "true", "\"true\"");
    }

    @Test
    void schemaIdentifiersCannotChangeValidationOrReferenceResolution() throws Exception {
        for (String keyword : new String[]{"id", "$id", "$schema"}) {
            String media = """
                    {"schema":{"type":"array","%s":"urn:test:schema","items":{"$ref":"#/components/schemas/Envelope"}}}
                    """.formatted(keyword);
            assertNull(validate(COMPONENTS, media, "[{\"n\":1}]"), keyword);
            assertEquals("ERR11004", validate(COMPONENTS, media, "[{\"n\":false}]").getCode(), keyword);
        }
    }

    @Test
    void identifiersAreRemovedOnlyAtSchemaPositions() throws Exception {
        checkConstraint("""
                {"type":"object","patternProperties":{"^id$":{"id":"ignored","const":5}},
                 "properties":{"$id":{"const":{"id":"keep","$schema":"keep"}}}}
                """, "{\"id\":5,\"$id\":{\"id\":\"keep\",\"$schema\":\"keep\"}}", "{\"id\":6}");
        assertNull(validate("", "{\"schema\":{\"id\":\"ignored\"}}", "1"));
    }

    @Test
    void openApi30IgnoresSiblingsOfNestedReferences() throws Exception {
        String media = """
                {"schema":{"type":"array","items":{"$ref":"#/components/schemas/Envelope","const":false}}}
                """;
        assertNull(validate(COMPONENTS, media, "[{\"n\":1}]"));
        assertEquals("ERR11004", validate(COMPONENTS, media, "[{\"n\":false}]").getCode());
    }

    @Test
    void openApi31RetainsSiblingsOfNestedReferences() throws Exception {
        var spec = (OpenApi3) new OpenApiParser().parse("""
                {"openapi":"3.1.0","info":{"title":"refs","version":"1"},"paths":{},
                 "components":{"schemas":{"Value":{"type":"integer"},
                 "List":{"type":"array","items":{"$ref":"#/components/schemas/Value","const":1}}}}}
                """, Path.of("refs.json").toUri().toURL(), false);
        var validator = new SchemaValidator(spec);
        var mapper = com.networknt.config.Config.getInstance().getMapper();
        var ref = mapper.readTree("{\"$ref\":\"#/components/schemas/List\"}");
        assertNull(validator.validate(mapper.readTree("[1]"), ref, false, false));
        assertEquals("ERR11004", validator.validate(mapper.readTree("[2]"), ref, false, false).getCode());
    }

    @Test
    void referencedConstantsStayStrictForBodiesAfterParameterValidation() throws Exception {
        var spec = (OpenApi3) new OpenApiParser().parse("""
                {"openapi":"3.0.3","info":{"title":"refs","version":"1"},"paths":{},
                 "components":{"schemas":{"Five":{"const":5}}}}
                """, Path.of("refs.json").toUri().toURL(), false);
        var validator = new SchemaValidator(spec);
        var mapper = com.networknt.config.Config.getInstance().getMapper();
        var ref = mapper.readTree("{\"allOf\":[{\"$ref\":\"#/components/schemas/Five\"}]}");
        var text = mapper.readTree("\"5\"");
        assertNull(validator.validate(text, ref, "count"));
        assertEquals("ERR11004", validator.validate(mapper.readTree("\"6\""), ref, "count").getCode());
        assertEquals("ERR11004", validator.validate(text, ref, false, false).getCode());
        assertNull(validator.validate(mapper.readTree("5"), ref, false, false));
    }
}
