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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class ParameterInheritanceTest {
    private static final String QUERY_PARAMETERS = """
            {"in":"path","name":"petId","required":true,"schema":{"type":"string"}},
            {"in":"query","name":"tenant","required":true,"schema":{"type":"string","enum":["east"]}}
            """;
    private static final String PATH_PARAMETERS = """
            {"in":"path","name":"petId","required":true,"schema":{"type":"string","enum":["cat"]}}
            """;

    private static final String ROUTE = "/stores/{store}/pets/{petId}";

    private Status validate(String pathParameters, String operationParameters, Map<String, String> query,
                            Map<String, String> pathValues) throws Exception {
        return validate(pathParameters, operationParameters, query, pathValues, null, "/stores/main/pets/dog");
    }

    private Status validate(String pathParameters, String operationParameters, Map<String, String> query,
                            Map<String, String> pathValues, Map<String, String> headers, String requestPath) throws Exception {
        return validate(pathParameters, operationParameters, query, pathValues, headers, requestPath,
                new APIGatewayProxyRequestEvent.ProxyRequestContext());
    }

    private Status validate(String pathParameters, String operationParameters, Map<String, String> query,
                            Map<String, String> pathValues, Map<String, String> headers, String requestPath,
                            APIGatewayProxyRequestEvent.ProxyRequestContext context) throws Exception {
        var spec = (OpenApi3) new OpenApiParser().parse("""
                {"openapi":"3.0.3","info":{"title":"inheritance","version":"1"},
                 "components":{"schemas":{"Pet":{"type":"object"},"Any":{},
                 "Alias":{"$ref":"#/components/schemas/Any"},"Broken":{"$ref":"#/components/schemas/Unknown"}}},
                 "paths":{"%s":{"parameters":[
                 {"in":"path","name":"store","required":true,"schema":{"type":"string"}},%s],"get":{"parameters":[%s],
                 "responses":{"200":{"description":"OK"}}}}}}
                """.formatted(ROUTE, pathParameters, operationParameters), Path.of("parameters.json").toUri().toURL(), false);
        var path = spec.getPath(ROUTE);
        var operation = new OpenApiOperation(new ApiNormalisedPath(ROUTE, ""), path, "get", path.getOperation("get"));
        var request = new APIGatewayProxyRequestEvent().withPath(requestPath).withHttpMethod("GET")
                .withQueryStringParameters(query).withPathParameters(pathValues).withHeaders(headers).withRequestContext(context);
        return new RequestValidator(new SchemaValidator(spec), ValidatorConfig.load())
                .validateRequest(new ApiNormalisedPath(request.getPath(), ""), request, operation);
    }

    @Test
    void inheritedQueryChecksRequirementAndSchema() throws Exception {
        assertEquals(RequestValidator.VALIDATOR_REQUEST_PARAMETER_QUERY_MISSING,
                validate(QUERY_PARAMETERS, "", null, null).getCode());
        assertEquals(SchemaValidator.VALIDATOR_SCHEMA,
                validate(QUERY_PARAMETERS, "", Map.of("tenant", "west"), null).getCode());
        assertNull(validate(QUERY_PARAMETERS, "", Map.of("tenant", "east"), null));
    }

    @Test
    void operationReplacesQueryRequirementAndSchema() throws Exception {
        String override = """
                {"in":"query","name":"tenant","required":false,"schema":{"type":"string","enum":["west"]}}
                """;
        assertNull(validate(QUERY_PARAMETERS, override, null, null));
        assertNull(validate(QUERY_PARAMETERS, override, Map.of("tenant", "west"), null));
        assertEquals(SchemaValidator.VALIDATOR_SCHEMA,
                validate(QUERY_PARAMETERS, override, Map.of("tenant", "east"), null).getCode());
    }

    @Test
    void queryNamesAreCaseSensitiveAndScopedToTheirLocation() throws Exception {
        String others = """
                {"in":"query","name":"Tenant","schema":{"type":"string"}},
                {"in":"header","name":"tenant","schema":{"type":"string"}}
                """;
        assertEquals(RequestValidator.VALIDATOR_REQUEST_PARAMETER_QUERY_MISSING,
                validate(QUERY_PARAMETERS, others, null, null).getCode());
    }

    @Test
    void inheritedPathSchemaChecksGatewayValuesAndRouteFallback() throws Exception {
        assertEquals(SchemaValidator.VALIDATOR_SCHEMA, validate(PATH_PARAMETERS, "", null, Map.of("petId", "dog")).getCode());
        assertEquals(SchemaValidator.VALIDATOR_SCHEMA, validate(PATH_PARAMETERS, "", null, null).getCode());
        String override = """
                {"in":"path","name":"petId","required":true,"schema":{"type":"string","enum":["dog"]}}
                """;
        assertNull(validate(PATH_PARAMETERS, override, null, null));
    }

    @Test
    void parametersWithoutSchemaConstraintsAreAccepted() throws Exception {
        for (String definition : new String[]{"\"schema\":{}", "\"content\":{\"application/json\":{}}"}) {
            String parameters = """
                    {"in":"path","name":"petId","required":true,%1$s},
                    {"in":"query","name":"filter","required":true,%1$s},
                    {"in":"header","name":"X-Filter","required":true,%1$s}
                    """.formatted(definition);
            var query = Map.of("filter", "any");
            String route = "/stores/main/pets/dog";
            // exact and case-insensitive header names, with and without named gateway values.
            assertNull(validate(parameters, "", query, null, Map.of("X-Filter", "any"), route), definition);
            assertNull(validate(parameters, "", query, Map.of("petId", "dog"), Map.of("x-filter", "any"), route), definition);
            assertNull(validate("""
                    {"in":"path","name":"petId","required":true,"schema":{"type":"string"}}
                    """, parameters, query, null, Map.of("X-Filter", "any"), route), definition);
            // the required flag still applies.
            assertEquals(RequestValidator.VALIDATOR_REQUEST_PARAMETER_QUERY_MISSING,
                    validate(parameters, "", null, null, Map.of("X-Filter", "any"), route).getCode(), definition);
            assertEquals(RequestValidator.VALIDATOR_REQUEST_PARAMETER_HEADER_MISSING,
                    validate(parameters, "", query, null, null, route).getCode(), definition);
        }
    }

    @Test
    void routeFallbackKeepsPlusAndDecodesPercentEscapes() throws Exception {
        String parameter = """
                {"in":"path","name":"petId","required":true,"schema":{"type":"string","enum":["a+b c"]}}
                """;
        for (String value : new String[]{"a+b%20c", "a%2Bb%20c"}) {
            assertNull(validate(parameter, "", null, null, null, "/stores/main/pets/" + value), value);
        }
        assertEquals(SchemaValidator.VALIDATOR_SCHEMA,
                validate(parameter, "", null, null, null, "/stores/main/pets/a+b+c").getCode());
    }

    @Test
    void namedAndFallbackPathSegmentsDecodeOnce() throws Exception {
        String parameter = """
                {"in":"path","name":"petId","required":true,
                 "schema":{"type":"string","enum":["New York+50%+%20"]}}
                """;
        String encoded = "New%20York%2B50%25+%2520";
        String route = "/stores/main/pets/" + encoded;
        for (boolean inherited : new boolean[]{true, false}) {
            String path = inherited ? parameter : PATH_PARAMETERS;
            String operation = inherited ? "" : parameter;
            assertNull(validate(path, operation, null, Map.of("petId", encoded), null, route));
            assertNull(validate(path, operation, null, Map.of("proxy", "pets/" + encoded), null, route));
            assertNull(validate(path, operation, null, Map.of("petId", "New York+50%+%20"), null, route));
            assertEquals(SchemaValidator.VALIDATOR_SCHEMA,
                    validate(path, operation, null, Map.of("petId", "other"), null, route).getCode());
        }
    }

    @Test
    void alreadyDecodedNamedPercentEscapeIsNotDecodedAgain() throws Exception {
        String parameter = """
                {"in":"path","name":"petId","required":true,"schema":{"type":"string","enum":["%20"]}}
                """;
        assertNull(validate(parameter, "", null, Map.of("petId", "%20"), null, "/stores/main/pets/%2520"));
        assertEquals(SchemaValidator.VALIDATOR_SCHEMA,
                validate(parameter, "", null, Map.of("petId", "%20"), null, "/stores/main/pets/%20").getCode());
    }

    @Test
    void pathSegmentsUseUtf8AndPreserveMalformedEscapes() throws Exception {
        String parameter = """
                {"in":"path","name":"petId","required":true,"schema":{"type":"string","enum":["café","bad%2"]}}
                """;
        for (String value : new String[]{"caf%C3%A9", "bad%2"}) {
            String route = "/stores/main/pets/" + value;
            assertNull(validate(parameter, "", null, Map.of("petId", value), null, route));
            assertNull(validate(parameter, "", null, null, null, route));
        }
    }

    @Test
    void invokerPathValuesAlreadyDecodedByUndertowStayLiteral() throws Exception {
        // Undertow has decoded %2541 to %41 before lambda-invoker builds the event.
        String parameter = """
                {"in":"path","name":"petId","required":true,"schema":{"type":"string","enum":["%41"]}}
                """;
        String route = "/stores/main/pets/%41";
        for (boolean inherited : new boolean[]{true, false}) {
            String path = inherited ? parameter : PATH_PARAMETERS;
            String operation = inherited ? "" : parameter;
            assertNull(validate(path, operation, null, Map.of("petId", "%41"), null, route, null));
            assertNull(validate(path, operation, null, null, null, route, null));
            assertEquals(SchemaValidator.VALIDATOR_SCHEMA,
                    validate(path, operation, null, Map.of("petId", "A"), null, route, null).getCode());
        }
    }

    @Test
    void malformedUtf8KeepsTheEntireOriginalSegment() throws Exception {
        for (String value : new String[]{"%FF", "%E2%82", "a%20b%C3%28", "%41-%FF", "%41-%GG"}) {
            String parameter = """
                    {"in":"path","name":"petId","required":true,"schema":{"type":"string","enum":["%s"]}}
                    """.formatted(value);
            String route = "/stores/main/pets/" + value;
            assertNull(validate(parameter, "", null, Map.of("petId", value), null, route), value);
            assertNull(validate(parameter, "", null, null, null, route), value);
        }
    }

    @Test
    void brokenSchemaReferenceFailsValidation() throws Exception {
        assertInvalidSchema("""
                {"$ref":"#/components/schemas/Unknown"}
                """);
    }

    @Test
    void brokenSchemaReferenceBehindAnAliasFailsValidation() throws Exception {
        assertInvalidSchema("""
                {"$ref":"#/components/schemas/Broken"}
                """);
    }

    @Test
    void referenceToAnEmptySchemaAcceptsAnyValue() throws Exception {
        for (String name : new String[]{"Any", "Alias"}) {
            String schema = "\"schema\":{\"$ref\":\"#/components/schemas/%s\"}".formatted(name);
            String parameters = """
                    {"in":"path","name":"petId","required":true,%1$s},
                    {"in":"query","name":"filter","required":true,%1$s},
                    {"in":"header","name":"X-Filter","required":true,%1$s}
                    """.formatted(schema);
            assertNull(validate(parameters, "", Map.of("filter", "any"), null, Map.of("x-filter", "any"),
                    "/stores/main/pets/dog"), name);
        }
    }

    @Test
    void parameterConstIsEnforcedWithOrWithoutType() throws Exception {
        for (String schema : new String[]{"{\"const\":\"east\"}", "{\"type\":\"string\",\"const\":\"east\"}"}) {
            String parameters = PATH_PARAMETERS + """
                    ,{"in":"query","name":"tenant","schema":%s}
                    """.formatted(schema);
            assertNull(validate(parameters, "", Map.of("tenant", "east"), Map.of("petId", "cat")));
            Status status = validate(parameters, "", Map.of("tenant", "west"), Map.of("petId", "cat"));
            assertEquals(SchemaValidator.VALIDATOR_SCHEMA, status.getCode());
        }
    }

    @Test
    void headerParametersEnforceNumericExclusiveBounds() throws Exception {
        String parameters = PATH_PARAMETERS + """
                ,{"in":"header","name":"count","schema":{"type":"integer","exclusiveMinimum":0}}
                """;
        assertNull(validate(parameters, "", null, Map.of("petId", "cat"), Map.of("count", "1"), ROUTE));
        Status status = validate(parameters, "", null, Map.of("petId", "cat"), Map.of("count", "0"), ROUTE);
        assertNotNull(status);
        assertEquals(SchemaValidator.VALIDATOR_SCHEMA, status.getCode());
    }

    @Test
    void emptySchemaInParameterAllOfAcceptsValues() throws Exception {
        String parameters = PATH_PARAMETERS + """
                ,{"in":"query","name":"tenant","schema":{"allOf":[{}]}}
                """;
        assertNull(validate(parameters, "", Map.of("tenant", "east"), Map.of("petId", "cat")));
    }

    private void assertInvalidSchema(String schema) throws Exception {
        String parameters = PATH_PARAMETERS + """
                ,{"in":"query","name":"tenant","schema":%s}
                """.formatted(schema);
        Status status = validate(parameters, "", Map.of("tenant", "west"), Map.of("petId", "cat"));
        assertNotNull(status, schema);
        assertEquals(SchemaValidator.VALIDATOR_SCHEMA_INVALID_JSON, status.getCode());
    }

    private Status queryValue(String schema, String value) throws Exception {
        String parameters = PATH_PARAMETERS + """
                ,{"in":"query","name":"tenant","schema":%s}
                """.formatted(schema);
        return validate(parameters, "", Map.of("tenant", value), Map.of("petId", "cat"));
    }

    @Test
    void numericAndBooleanConstantsAcceptMatchingParameterText() throws Exception {
        for (String literal : new String[]{"5", "true", "false"}) {
            String schema = "{\"const\":" + literal + "}";
            assertNull(queryValue(schema, literal), literal);
            assertEquals(SchemaValidator.VALIDATOR_SCHEMA, queryValue(schema, "other").getCode());
        }
    }

    @Test
    void notRejectsMatchingParameterConstants() throws Exception {
        for (String literal : new String[]{"5", "true"}) {
            String schema = "{\"not\":{\"const\":" + literal + "}}";
            assertNull(queryValue(schema, "other"));
            assertEquals(SchemaValidator.VALIDATOR_SCHEMA, queryValue(schema, literal).getCode());
        }
    }

    @Test
    void constantAndEnumBothApplyToParameters() throws Exception {
        String schema = """
                {"type":"integer","enum":[4,5],"const":5}
                """;
        assertNull(queryValue(schema, "5"));
        assertEquals(SchemaValidator.VALIDATOR_SCHEMA, queryValue(schema, "4").getCode());
        assertEquals(SchemaValidator.VALIDATOR_SCHEMA, queryValue("{\"enum\":[4],\"const\":5}", "5").getCode());
    }

    private Status pathValue(String definition, String raw, String named) throws Exception {
        String parameter = """
                {"in":"path","name":"petId","required":true,%s}
                """.formatted(definition);
        return validate(parameter, "", null, named == null ? null : Map.of("petId", named), null,
                "/stores/main/pets/" + raw);
    }

    @Test
    void simplePathArraysCheckEveryItemAndLength() throws Exception {
        String ids = """
                "schema":{"type":"array","items":{"type":"integer"}}
                """;
        assertEquals("ERR11004", pathValue(ids, "bad", null).getCode());
        assertEquals("ERR11004", pathValue(ids, "1,bad", "1,bad").getCode());
        String pair = """
                "style":"simple","schema":{"type":"array","minItems":2,"items":{"type":"integer"}}
                """;
        assertNull(pathValue(pair, "1,2", null));
        assertNull(pathValue(pair, "1,2", "1,2"));
        assertEquals("ERR11004", pathValue(pair, "1", null).getCode());
    }

    @Test
    void simplePathObjectsCheckBothSerializations() throws Exception {
        for (boolean explode : new boolean[]{false, true}) {
            String object = """
                    "explode":%s,"schema":{"type":"object","required":["n"],
                     "properties":{"n":{"type":"integer"}}}
                    """.formatted(explode);
            String key = explode ? "n=" : "n,";
            assertNull(pathValue(object, key + "1", null));
            assertEquals("ERR11004", pathValue(object, key + "bad", null).getCode());
            assertEquals("ERR11004", pathValue(object, "n", null).getCode());
        }
    }

    @Test
    void simplePathsValidateKeywordOrArray() throws Exception {
        String choice = """
                "schema":{"oneOf":[{"type":"string","enum":["all"]},
                 {"type":"array","items":{"type":"integer"}}]}
                """;
        assertNull(pathValue(choice, "all", null));
        assertNull(pathValue(choice, "1,2", null));
        assertEquals("ERR11004", pathValue(choice, "bad", null).getCode());
        assertEquals("ERR11004", pathValue(choice, "1,bad", null).getCode());
    }

    @Test
    void escapedPathSeparatorsAreDataAndDecodeOnlyOnce() throws Exception {
        String array = """
                "schema":{"type":"array","minItems":2,"maxItems":2,
                 "items":{"type":"string","enum":["a,b","%2C+"]}}
                """;
        String raw = "a%2Cb,%252C+";
        assertNull(pathValue(array, raw, null));
        assertNull(pathValue(array, raw, raw));
        assertNull(pathValue(array, raw, "a,b,%2C+"));
        assertEquals("ERR11004", pathValue(array, "a,b,%252C+", null).getCode());
        String object = """
                "explode":true,"schema":{"type":"object","required":["a=b"],
                 "properties":{"a=b":{"type":"string","enum":["x,y"]}}}
                """;
        assertNull(pathValue(object, "a%3Db=x%2Cy", null));
        assertEquals("ERR11004", pathValue(object, "a%3Db=x%2Cz", null).getCode());
    }

    @Test
    void blankArrayPropertiesInPathObjectsArePresentAndEmpty() throws Exception {
        for (boolean explode : new boolean[]{false, true}) {
            String definition = """
                    "explode":%s,"schema":{"type":"object","required":["ids","r"],"properties":{
                    "ids":{"type":"array","maxItems":0,"items":{"type":"integer"}},"r":{"enum":["x"]}}}
                    """.formatted(explode);
            String path = explode ? "ids=,r=x" : "ids,,r,x";
            assertNull(pathValue(definition, path, null));
            assertNull(pathValue(definition, path, path));
            assertEquals("ERR11004", pathValue(definition.replace("maxItems\":0", "minItems\":1"), path, null).getCode());
        }
    }

    @Test
    void labelAndMatrixArraysCheckEachItemAndTheCollection() throws Exception {
        for (String style : new String[]{"label", "matrix"}) {
            for (boolean explode : new boolean[]{false, true}) {
                String definition = """
                        "style":"%s","explode":%s,"schema":{"type":"array","minItems":2,"maxItems":2,
                        "items":{"type":"integer"}}
                        """.formatted(style, explode);
                String prefix = style.equals("label") ? "." : ";petId=";
                String delimiter = explode ? prefix : ",";
                String pair = prefix + "1" + delimiter + "2";
                assertNull(pathValue(definition, pair, null));
                assertNull(pathValue(definition, pair, pair));
                for (String invalid : new String[]{prefix + "1", prefix + "bad" + delimiter + "2",
                        prefix + "1" + delimiter + "bad", pair + delimiter + "3", "1,2"}) {
                    assertEquals("ERR11004", pathValue(definition, invalid, null).getCode(), invalid);
                }
            }
        }
    }

    @Test
    void styledArraysSplitBeforePercentDecodingAndRespectMatrixNames() throws Exception {
        String schema = """
                "explode":true,"schema":{"type":"array","minItems":2,"maxItems":2,
                 "items":{"enum":["a.b","a;b","c,d"]}}
                """;
        String label = "\"style\":\"label\"," + schema;
        assertNull(pathValue(label, ".a%2Eb.c%2Cd", ".a.b.c,d"));
        String matrix = "\"style\":\"matrix\"," + schema;
        assertNull(pathValue(matrix, ";petId=a%3Bb;petId=c%2Cd", null));
        assertEquals("ERR11004", pathValue(matrix, ";petId=a%3Bb;other=c%2Cd", null).getCode());
    }

    @Test
    void styledIntegerArraysRejectBadItemsWithoutLengthConstraints() throws Exception {
        String schema = "\"schema\":{\"type\":\"array\",\"items\":{\"type\":\"integer\"}}";
        assertEquals("ERR11004", pathValue("\"style\":\"label\",\"explode\":true," + schema, ".1.bad", null).getCode());
        assertEquals("ERR11004", pathValue("\"style\":\"matrix\"," + schema, ";petId=1,bad", null).getCode());
    }

    @Test
    void styledKeywordOrArrayChecksBothAlternatives() throws Exception {
        for (String style : new String[]{"label", "matrix"}) {
            String parameter = """
                    "style":"%s","schema":{"oneOf":[{"enum":["all"]},{"type":"array","items":{"type":"integer"}}]}
                    """.formatted(style);
            String prefix = style.equals("label") ? "." : ";petId=";
            assertNull(pathValue(parameter, prefix + "all", null));
            assertNull(pathValue(parameter, prefix + "1,2", null));
            assertEquals("ERR11004", pathValue(parameter, prefix + "1,bad", null).getCode());
        }
    }

    @Test
    void compactLabelAcceptsLegacyDotsAfterTryingCommas() throws Exception {
        String colors = """
                "style":"label","schema":{"type":"array","minItems":3,"maxItems":3,
                "items":{"enum":["blue","black","brown"]}}
                """;
        assertNull(pathValue(colors, ".blue.black.brown", null));
        assertNull(pathValue(colors, ".blue,black,brown", null));
        assertEquals("ERR11004", pathValue(colors, ".blue.bad.brown", null).getCode());
        assertEquals("ERR11004", pathValue(colors, ".blue%2Eblack.brown", null).getCode());
        String number = """
                "style":"label","schema":{"type":"array","maxItems":1,"items":{"type":"number"}}
                """;
        assertNull(pathValue(number, ".1.5", null));
    }

    @Test
    void explodedMatrixScalarsRejectExtraSegments() throws Exception {
        String style = "\"style\":\"matrix\",\"explode\":true,\"schema\":";
        for (String schema : new String[]{
                "{\"type\":\"integer\"}", "{\"enum\":[\"1\"]}", "{\"type\":\"string\",\"maxLength\":1}",
                "{\"$ref\":\"#/components/schemas/Missing\"}"}) {
            for (String value : new String[]{";petId=bad;", ";petId=1;", ";petId=1;petId=bad"}) {
                Status status = pathValue(style + schema, value, null);
                assertNotNull(status, schema + " " + value);
                assertEquals("ERR11004", status.getCode(), schema + " " + value);
            }
        }
        assertNull(pathValue(style + "{\"type\":\"integer\"}", ";petId=1", null));
        assertNull(pathValue(style + "{\"enum\":[\"a;b\"]}", ";petId=a%3Bb", ";petId=a;b"));
    }

    @Test
    void legacyInvokerMatrixValuesHaveNoPrefix() throws Exception {
        // Undertow splits both compact and exploded arrays. Older invokers forwarded only the first item.
        for (boolean explode : new boolean[]{false, true}) {
            String definition = """
                    "style":"matrix","explode":%s,"schema":{"type":"array","items":{"type":"integer"}}
                    """.formatted(explode);
            String parameter = "{\"in\":\"path\",\"name\":\"petId\",\"required\":true," + definition + "}";
            assertNull(validate(parameter, "", null, Map.of("petId", "1"), null, "/stores/main/pets/", null));
            assertEquals("ERR11004", validate(parameter, "", null, Map.of("petId", "bad"), null,
                    "/stores/main/pets/", null).getCode());
            String pair = parameter.replace("\"items\"", "\"minItems\":2,\"items\"");
            assertEquals("ERR11004", validate(pair, "", null, Map.of("petId", "1"), null,
                    "/stores/main/pets/", null).getCode());
            assertEquals("ERR11004", pathValue(definition, "1,2", "1,2").getCode());
        }
    }

    @Test
    void explodedLabelTriesDottedScalarBeforeSplitting() throws Exception {
        String definition = """
                "style":"label","explode":true,"schema":{"oneOf":[
                {"enum":["v1.2"]},{"type":"array","items":{"type":"integer"}}]}
                """;
        assertNull(pathValue(definition, ".v1.2", null));
        assertNull(pathValue(definition, ".1.2", null));
        assertEquals("ERR11004", pathValue(definition, ".v2.3", null).getCode());
    }

    @Test
    void explodedStyledPathCanBeAnArrayOrAnObject() throws Exception {
        for (boolean matrix : new boolean[]{true, false}) {
            String definition = """
                    "style":"%s","explode":true,"schema":{"oneOf":[
                    {"type":"array","items":{"type":"integer"}},
                    {"type":"object","required":["n"],"properties":{"n":{"type":"integer"}}}]}
                    """.formatted(matrix ? "matrix" : "label");
            assertNull(pathValue(definition, matrix ? ";n=1" : ".n=1", null));
            assertNull(pathValue(definition, matrix ? ";petId=1;petId=2" : ".1.2", null));
            assertEquals("ERR11004", pathValue(definition, matrix ? ";n=x" : ".n=x", null).getCode());
        }
    }

    @Test
    void styledScalarAndObjectParametersDecodeTheirOwnPrefixes() throws Exception {
        for (boolean matrix : new boolean[]{true, false}) {
            String style = matrix ? "\"style\":\"matrix\"," : "\"style\":\"label\",";
            String prefix = matrix ? ";petId=" : ".";
            String scalar = style + "\"schema\":{\"type\":\"integer\"}";
            assertNull(pathValue(scalar, prefix + "5", null));
            assertEquals("ERR11004", pathValue(scalar, prefix + "x", null).getCode());
            String object = style + """
                    "schema":{"type":"object","required":["n"],"properties":{"n":{"type":"integer"}}}
                    """;
            assertNull(pathValue(object, prefix + "n,1", null));
            if (!matrix) assertNull(pathValue(object, ".n.1", null));
            assertNull(pathValue("\"explode\":true," + object, matrix ? ";n=1" : ".n=1", null));
        }
    }

    @Test
    void styledBlankArraysHaveZeroItems() throws Exception {
        for (String blank : new String[]{".", ";petId", ";petId="}) {
            for (boolean explode : new boolean[]{false, true}) {
                String definition = """
                        "style":"%s","explode":%s,"schema":{"type":"array","maxItems":0,"items":{"type":"integer"}}
                        """.formatted(blank.equals(".") ? "label" : "matrix", explode);
                assertNull(pathValue(definition, blank, null));
                assertEquals("ERR11004", pathValue(definition.replace("maxItems\":0", "minItems\":1"), blank, null).getCode());
            }
        }
    }
}
