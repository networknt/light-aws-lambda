package com.networknt.aws.lambda.validator;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.oas.OpenApiParser;
import com.networknt.oas.model.OpenApi3;
import com.networknt.oas.model.Parameter;
import com.networknt.openapi.ApiNormalisedPath;
import com.networknt.openapi.OpenApiOperation;
import com.networknt.openapi.ValidatorConfig;
import com.networknt.status.Status;
import org.junit.jupiter.api.Test;
import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class ParameterValueTest {
    private static final String NUMBER = """
            {"type":"integer","not":{"const":3}}
            """;

    private record Fixture(RequestValidator validator, Parameter parameter, OpenApiOperation operation,
                           ApiNormalisedPath route) {
        Status check(APIGatewayProxyRequestEvent event) {
            return validator.validateRequest(route, event, operation);
        }
    }

    private Fixture fixture(String location, String definition, String override) throws Exception {
        var spec = (OpenApi3) new OpenApiParser().parse("""
                {"openapi":"3.1.0","info":{"title":"Repeated values","version":"1"},
                 "components":{"schemas":{"Number":%s,"Any":{}}},
                 "paths":{"/items":{"parameters":[{"in":"%s","name":"Tag","required":true,%s}],
                 "get":{"parameters":[%s],"responses":{"200":{"description":"OK"}}}}}}
                """.formatted(NUMBER, location, definition, override), Path.of("values.json").toUri().toURL(), false);
        var path = spec.getPath("/items");
        var route = new ApiNormalisedPath("/items", "");
        return new Fixture(new RequestValidator(new SchemaValidator(spec), ValidatorConfig.load()),
                path.getParameters().get(0), new OpenApiOperation(route, path, "get", path.getOperation("get")), route);
    }

    private APIGatewayProxyRequestEvent event(String location, String... values) {
        var event = new APIGatewayProxyRequestEvent().withPath("/items").withHttpMethod("GET");
        var multi = Map.of("Tag", Arrays.asList(values));
        String last = values[values.length - 1];
        if ("header".equals(location)) {
            if (last != null) event.setHeaders(Map.of("Tag", last));
            return event.withMultiValueHeaders(Map.of("tAG", Arrays.asList(values)));
        }
        if (last != null) event.setQueryStringParameters(Map.of("Tag", last));
        return event.withMultiValueQueryStringParameters(multi);
    }

    private void error(String code, Status status) {
        assertNotNull(status);
        assertEquals(code, status.getCode());
    }

    @Test
    void restoredConstraintsApplyAtEveryPosition() throws Exception {
        for (String location : List.of("query", "header")) {
            for (String schema : List.of(NUMBER, "{\"$ref\":\"#/components/schemas/Number\"}")) {
                var f = fixture(location, "\"schema\":" + schema, "");
                assertNull(f.check(event(location, "1", "2", "4")));
                for (int index = 0; index < 3; index++) {
                    String[] values = {"1", "2", "4"};
                    values[index] = "3";
                    error("ERR11004", f.check(event(location, values)));
                }
            }
        }
    }

    @Test
    void unconstrainedValuesStillRequirePresence() throws Exception {
        for (String location : List.of("query", "header")) {
            for (String definition : List.of("\"schema\":{}", "\"schema\":{\"$ref\":\"#/components/schemas/Any\"}",
                    "\"content\":{\"application/json\":{}}")) {
                var f = fixture(location, definition, "");
                assertNull(f.check(event(location, "a", "b", "c")));
                error(location.equals("query") ? "ERR11000" : "ERR11017", f.check(event(location, null, null)));
            }
        }
    }

    @Test
    void onlyHeadersIgnoreCaseWhenMergingParameters() throws Exception {
        String override = """
                {"name":"tag","in":"%s","schema":{"type":"integer"}}
                """;
        var header = fixture("header", "\"schema\":" + NUMBER, override.formatted("header"));
        assertNull(header.check(event("header", "3", "2")));
        error("ERR11004", header.check(event("header", "bad", "2")));
        var query = fixture("query", "\"schema\":" + NUMBER, override.formatted("query"));
        error("ERR11004", query.check(event("query", "3", "2")));
        error("ERR11000", query.check(event("query", "1").withQueryStringParameters(Map.of("tag", "1"))
                .withMultiValueQueryStringParameters(Map.of("tag", List.of("1")))));
    }

    @Test
    void nullsAndBlanksFollowTheEffectiveQueryPolicy() throws Exception {
        var f = fixture("query", "\"schema\":" + NUMBER, "");
        assertNull(f.check(event("query", null, "", "1")));
        error("ERR11000", f.check(event("query", null, "")));
        var allow = fixture("query", "\"schema\":" + NUMBER, """
                {"name":"Tag","in":"query","allowEmptyValue":true,"schema":{"type":"integer"}}
                """);
        error("ERR11004", allow.check(event("query", "", "1")));
        assertNull(allow.check(event("query", null, "1")));
    }

    @Test
    void arraysCheckEveryItemAndTheCompleteCollection() throws Exception {
        String schema = """
                "schema":{"type":"array","items":{"type":"integer"},"minItems":2,"maxItems":3}
                """;
        for (String location : List.of("query", "header")) {
            var f = fixture(location, schema, "");
            assertNull(f.check(event(location, "1", "2")));
            error("ERR11004", f.check(event(location, "1")));
            error("ERR11004", f.check(event(location, "bad", "2")));
            error("ERR11004", f.check(event(location, "1", "2", "3", "4")));
        }
        var header = fixture("header", schema, "");
        assertNull(header.check(event("header", "1, 2", "3")));
        error("ERR11004", header.check(event("header", "1,bad", "3")));
    }

    @Test
    void scalarApiMatchesRequestValidationWithoutChangingInputs() throws Exception {
        for (String location : List.of("header", "query")) {
            for (String schema : List.of(NUMBER, "{\"$ref\":\"#/components/schemas/Number\"}")) {
                var f = fixture(location, "\"schema\":" + schema, "");
                var parameter = f.parameter();
                var model = (com.networknt.oas.model.impl.ParameterImpl) parameter;
                var before = com.networknt.jsonoverlay.Overlay.toJson(model).deepCopy();
                assertNull(f.validator().validateParameterValue(null, parameter));
                assertNull(f.validator().validateParameterValue("2", parameter));
                var invalid = f.validator().validateParameterValue("3", parameter);
                error("ERR11004", invalid);
                for (int i = 0; i < 3; i++) {
                    String[] values = {"1", "2", "4"};
                    values[i] = "3";
                    var request = event(location, values);
                    var original = event(location, values.clone());
                    var result = f.check(request);
                    error(invalid.getCode(), result);
                    assertEquals(invalid.getStatusCode(), result.getStatusCode());
                    assertEquals(original, request);
                }
                assertEquals(before, com.networknt.jsonoverlay.Overlay.toJson(model));
            }
            for (String definition : List.of("\"schema\":{}", "\"schema\":{\"$ref\":\"#/components/schemas/Any\"}",
                    "\"content\":{\"application/json\":{}}")) {
                var f = fixture(location, definition, "");
                assertNull(f.validator().validateParameterValue("abc", f.parameter()));
            }
        }
    }

    @Test
    void scalarApiDistinguishesEmptyQueriesFromUnresolvableSchemas() throws Exception {
        var optional = fixture("query", "\"schema\":" + NUMBER, "");
        assertNull(optional.validator().validateParameterValue("", optional.parameter()));
        var allow = fixture("query", "\"allowEmptyValue\":true,\"schema\":" + NUMBER, "");
        error("ERR11004", allow.validator().validateParameterValue("", allow.parameter()));
        var broken = fixture("header", "\"schema\":{\"$ref\":\"#/components/schemas/Missing\"}", "");
        error("ERR11003", broken.validator().validateParameterValue("1", broken.parameter()));
    }

    @Test
    void blankArrayHeaderIsPresentWithZeroItems() throws Exception {
        var empty = fixture("header", """
                "schema":{"type":"array","items":{"type":"integer"},"maxItems":0}
                """, "");
        var nonempty = fixture("header", """
                "schema":{"type":"array","items":{"type":"integer"},"minItems":1}
                """, "");
        for (String value : List.of("", " \t ", ", ,")) {
            var request = new APIGatewayProxyRequestEvent().withHeaders(Map.of("Tag", value));
            assertNull(empty.check(request));
            error("ERR11004", nonempty.check(request));
        }
        error("ERR11017", empty.check(new APIGatewayProxyRequestEvent()));
    }

    @Test
    void arrayHeadersIgnoreEmptyElementsAcrossLines() throws Exception {
        var header = fixture("header", """
                "schema":{"type":"array","items":{"type":"integer"},"minItems":2,"maxItems":2}
                """, "");
        assertNull(header.check(event("header", "1,2,")));
        assertNull(header.check(event("header", "1,,2")));
        assertNull(header.check(event("header", ",1, \t", " , 2,")));
        error("ERR11004", header.check(event("header", ",1,,")));
        error("ERR11004", header.check(event("header", "1,,bad,")));
    }

    private APIGatewayProxyRequestEvent singleHeader(String value) {
        return new APIGatewayProxyRequestEvent().withHeaders(Map.of("TAG", value));
    }

    @Test
    void headerKeywordOrArrayChecksTheSelectedRepresentation() throws Exception {
        for (String choice : List.of("oneOf", "anyOf")) {
            var f = fixture("header", """
                    "schema":{"%s":[{"enum":["all"]},
                     {"type":"array","minItems":2,"maxItems":2,"items":{"type":"integer"}}]}
                    """.formatted(choice), "");
            assertNull(f.check(singleHeader("all")));
            assertNull(f.check(singleHeader("1,2")));
            assertNull(f.check(event("header", "1,", ",2,")));
            assertNull(f.check(event("header", "1", "2").withHeaders(null)));
            for (String invalid : List.of("bad", "1,bad", "1", " ", "1,,", "1,2,3")) {
                error("ERR11004", f.check(singleHeader(invalid)));
            }
            error("ERR11004", f.check(event("header", "bad", "2")));
            error("ERR11004", f.check(event("header", "1", "bad")));
            error("ERR11017", f.check(new APIGatewayProxyRequestEvent()));
            error("ERR11004", f.validator().validateParameterValue("bad", f.parameter()));
        }
    }

    @Test
    void headerArrayOrObjectChecksItemsAndProperties() throws Exception {
        var f = fixture("header", """
                "schema":{"oneOf":[{"type":"array","items":{"type":"integer"}},
                 {"type":"object","required":["n"],"properties":{"n":{"type":"integer"}}}]}
                """, "");
        assertNull(f.check(singleHeader("1,2")));
        assertNull(f.check(singleHeader("n,2")));
        assertNull(f.check(event("header", "n", "2")));
        assertNull(f.check(singleHeader(" ")));
        error("ERR11004", f.check(singleHeader("x")));
        error("ERR11004", f.check(singleHeader("n,bad")));
        error("ERR11004", f.check(event("header", "x", "1")));
    }

    @Test
    void simpleObjectHeadersValidatePairsAcrossLines() throws Exception {
        var f = fixture("header", """
                "schema":{"type":"object","required":["role","n"],"additionalProperties":false,
                 "properties":{"role":{"enum":["admin"]},"n":{"type":"integer"}}}
                """, "");
        assertNull(f.check(singleHeader("role,admin,n,1")));
        assertNull(f.check(event("header", " role, admin ", "n, 1").withHeaders(null)));
        for (String invalid : List.of("role,admin,n,bad", "role,admin,n", "role,admin,n,1,n,2",
                "role,admin,n,1,x,2", "role,user,n,1", "")) {
            error("ERR11004", f.check(singleHeader(invalid)));
        }
        error("ERR11017", f.check(new APIGatewayProxyRequestEvent()));
    }

    @Test
    void explodedObjectHeadersSplitOnlyOnTheFirstEqualsSign() throws Exception {
        var f = fixture("header", """
                "explode":true,"schema":{"type":"object","required":["role","n"],
                 "properties":{"role":{"enum":["admin","a=b"]},"n":{"type":"integer"}}}
                """, "");
        assertNull(f.check(singleHeader("role=admin,n=1")));
        assertNull(f.check(event("header", "role=a=b,", " , n=2")));
        error("ERR11004", f.check(singleHeader("role=admin,n")));
        error("ERR11004", f.check(singleHeader("role=admin,n=1,=x")));
        error("ERR11004", f.check(event("header", "role=admin", "n=bad")));
        error("ERR11004", f.check(event("header", "role=admin,n=1", "n=2")));
    }

    @Test
    void repeatedNamedScalarsRemainValidAlongsideAnObjectAlternative() throws Exception {
        for (boolean explode : List.of(true, false)) {
            var f = fixture("query", """
                    "explode":%s,"schema":{"anyOf":[{"type":"integer"},
                     {"type":"object","required":["k"],"properties":{"k":{"type":"integer"}}}]}
                    """.formatted(explode), "");
            assertNull(f.check(event("query", "1", "2")));
            assertNull(f.check(event("query", null, "1", "", "2")));
            error("ERR11000", f.check(event("query", "", null)));
            error("ERR11004", f.check(event("query", "bad", "2")));
            error("ERR11004", f.check(event("query", "1", "bad", "2")));
            error("ERR11004", f.check(event("query", "1", "bad")));
            if (explode) {
                assertNull(f.check(new APIGatewayProxyRequestEvent().withQueryStringParameters(Map.of("k", "1"))));
            } else {
                assertNull(f.check(event("query", "k,1")));
                error("ERR11004", f.check(event("query", "k,bad")));
            }
        }
    }

    @Test
    void scalarOrObjectHeadersRetainRepeatedScalarChecks() throws Exception {
        var f = fixture("header", """
                "schema":{"anyOf":[{"type":"integer"},
                 {"type":"object","required":["k"],"properties":{"k":{"type":"integer"}}}]}
                """, "");
        assertNull(f.check(event("header", "1", "2")));
        assertNull(f.check(singleHeader("k,1")));
        error("ERR11004", f.check(event("header", "bad", "2")));
    }

    @Test
    void headerTypeListChecksBothScalarAndArrayConstraints() throws Exception {
        var f = fixture("header", """
                "schema":{"type":["integer","array"],"items":{"type":"integer"}}
                """, "");
        assertNull(f.check(singleHeader("3")));
        assertNull(f.check(singleHeader("1,2")));
        error("ERR11004", f.check(singleHeader("bad")));
        error("ERR11004", f.check(event("header", "1", "bad")));
    }

    @Test
    void compactObjectHeadersKeepEmptyValuesInPosition() throws Exception {
        var f = fixture("header", """
                "schema":{"type":"object","required":["role"],
                 "properties":{"role":{"type":"string"},"n":{"type":"integer"}}}
                """, "");
        assertNull(f.check(singleHeader("role,,n,1")));
        assertNull(f.check(singleHeader("role,")));
        assertNull(f.check(singleHeader("role,admin,n,1,")));
        assertNull(f.check(event("header", "role,", "n,1")));
        assertNull(f.check(event("header", "role,admin,", "n,1")));
        error("ERR11004", f.check(singleHeader("role,,n")));
        error("ERR11004", f.check(singleHeader("role,,n,bad")));
        error("ERR11004", f.check(singleHeader("role,admin,,1")));
    }

    @Test
    void objectHeaderArrayFieldsCheckItemsAndLength() throws Exception {
        for (boolean explode : List.of(false, true)) {
            String definition = """
                    "explode":%s,"schema":{"type":"object","required":["ids"],"properties":{
                     "ids":{"type":"array","minItems":1,"items":{"type":"integer"}}}}
                    """.formatted(explode);
            String prefix = explode ? "ids=" : "ids,";
            var f = fixture("header", definition, "");
            assertNull(f.check(singleHeader(prefix + "1")));
            error("ERR11004", f.check(singleHeader(prefix + "bad")));
            var two = fixture("header", definition.replace("Items\":1", "Items\":2"), "");
            error("ERR11004", two.check(singleHeader(prefix + "1")));
        }
    }

    @Test
    void blankHeaderLinesDoNotHideAScalarAlternative() throws Exception {
        var f = fixture("header", """
                "schema":{"oneOf":[{"enum":["all"]},{"type":"array","items":{"type":"integer"}}]}
                """, "");
        assertNull(f.check(event("header", "all", "")));
        assertNull(f.check(event("header", " \t", "all").withHeaders(null)));
        error("ERR11004", f.check(event("header", "", "bad")));
        error("ERR11004", f.check(event("header", "all", "1")));
    }

    @Test
    void malformedObjectFallbackKeepsTheArrayDiagnostic() throws Exception {
        var f = fixture("header", """
                "schema":{"anyOf":[{"type":"array","items":{"type":"integer"}},{"type":"object"}]}
                """, "");
        var status = f.check(singleHeader("bad"));
        error("ERR11004", status);
        assertFalse(status.getDescription().contains("Invalid header serialization"));
    }

    @Test
    void disagreeingHeaderMapsCheckBothRepresentations() throws Exception {
        var f = fixture("header", "\"schema\":" + NUMBER, "");
        var request = event("header", "1", "2");
        error("ERR11004", f.check(request.withHeaders(Map.of("TAG", "bad"))));
        assertNull(f.check(request.withHeaders(Map.of("tag", "4"))));
        error("ERR11004", f.check(event("header", "bad", "1").withHeaders(Map.of("TAG", "2"))));
    }

    @Test
    void distinctHeaderViewsAreCheckedAsSeparateCollections() throws Exception {
        var f = fixture("header", """
                "schema":{"type":"array","minItems":2,"maxItems":2,"items":{"type":"integer"}}
                """, "");
        var request = event("header", "1", "2");
        assertNull(f.check(request));
        assertNull(f.check(request.withHeaders(Map.of("TAG", "1,2"))));
        error("ERR11004", f.check(request.withHeaders(Map.of("tag", "1,bad"))));
    }

    @Test
    void blankHeaderArrayPropertyIsPresentWithNoItems() throws Exception {
        for (boolean explode : List.of(false, true)) {
            String definition = """
                    "explode":%s,"schema":{"type":"object","required":["ids"],
                     "properties":{"ids":{"type":"array","maxItems":0,"items":{"type":"integer"}}}}
                    """.formatted(explode);
            String value = explode ? "ids=" : "ids,";
            assertNull(fixture("header", definition, "").check(singleHeader(value)));
            var nonempty = fixture("header", definition.replace("maxItems\":0", "minItems\":1"), "");
            error("ERR11004", nonempty.check(singleHeader(value)));
            assertNull(nonempty.check(singleHeader(value + "1")));
        }
    }

    @Test
    void repeatedValuesPrepareOncePerParameterAndRequest() throws Exception {
        class CountingValidator extends SchemaValidator {
            int preparations;

            @Override
            Function<JsonNode, Status> prepareParameter(JsonNode schema, String name, boolean collections) {
                preparations++;
                return super.prepareParameter(schema, name, collections);
            }
        }
        var schema = new CountingValidator();
        var validator = new RequestValidator(schema, ValidatorConfig.load());
        var f = fixture("query", "\"schema\":" + NUMBER, """
                {"in":"header","name":"Tag","schema":{"type":"integer","not":{"const":3}}}
                """);
        var values = new String[2500];
        Arrays.fill(values, "1");
        var request = event("query", values)
                .withMultiValueHeaders(Map.of("TAG", List.copyOf(Arrays.asList(values))))
                .withHeaders(Map.of("tag", "2"));
        assertNull(validator.validateRequest(f.route(), request, f.operation()));
        assertEquals(2, schema.preparations);

        values[values.length - 1] = "3";
        request.setMultiValueQueryStringParameters(Map.of("Tag", Arrays.asList(values)));
        error("ERR11004", validator.validateRequest(f.route(), request, f.operation()));
        assertEquals(3, schema.preparations);
        request.setMultiValueQueryStringParameters(Map.of("Tag", List.of("1")));
        request.setMultiValueHeaders(Map.of("TAG", Arrays.asList(values)));
        error("ERR11004", validator.validateRequest(f.route(), request, f.operation()));
        assertEquals(5, schema.preparations);
    }

    @Test
    void trimmedAndJoinedHeaderCopiesDoNotChangeValidation() throws Exception {
        var array = fixture("header", """
                "schema":{"type":"array","minItems":2,"items":{"type":"integer"}}
                """, "");
        var values = event("header", "1", " 2");
        assertNull(array.check(values.withHeaders(Map.of("TAG", "2"))));
        assertNull(array.check(values.withHeaders(Map.of("TAG", " 1\t"))));
        error("ERR11004", array.check(values.withHeaders(Map.of("TAG", " 9 "))));
        var scalar = fixture("header", "\"schema\":" + NUMBER, "");
        var repeated = event("header", "1", "2");
        for (String joined : List.of("1,2", " 1, 2 ", "1,\t2")) {
            assertNull(scalar.check(repeated.withHeaders(Map.of("TAG", joined))));
        }
        for (String distinct : List.of("1,bad", "2,1", "1,2,", "1,,2", "1,2,3")) {
            error("ERR11004", scalar.check(repeated.withHeaders(Map.of("tag", distinct))));
        }
        error("ERR11004", scalar.check(event("header", "1", "bad").withHeaders(Map.of("tag", "1,bad"))));
    }

    @Test
    void propertyAndScalarChoiceChecksAreSharedWithinOneRequest() throws Exception {
        class CountingValidator extends SchemaValidator {
            int preparations;

            @Override
            Function<JsonNode, Status> prepareParameter(JsonNode schema, String name, boolean collections) {
                preparations++;
                return super.prepareParameter(schema, name, collections);
            }
        }
        var schema = new CountingValidator();
        var validator = new RequestValidator(schema, ValidatorConfig.load());
        String object = """
                "schema":{"type":"object","additionalProperties":{"anyOf":[
                 {"type":"integer"},{"type":"array","items":{"type":"integer"}}]}}
                """;
        var f = fixture("query", "\"explode\":false," + object, "{\"in\":\"header\",\"name\":\"Tag\"," + object + "}");
        var pairs = new java.util.StringJoiner(",");
        for (int i = 0; i < 100; i++) pairs.add("k" + i).add("1");
        var request = event("query", pairs.toString()).withHeaders(Map.of("tag", pairs.toString()));
        assertNull(validator.validateRequest(f.route(), request, f.operation()));
        // Two parameter checks, one shared property and its scalar branch.
        assertEquals(4, schema.preparations);
        request.setHeaders(Map.of("tag", pairs.add("last").add("bad").toString()));
        error("ERR11004", validator.validateRequest(f.route(), request, f.operation()));
        assertEquals(8, schema.preparations);
    }
}
