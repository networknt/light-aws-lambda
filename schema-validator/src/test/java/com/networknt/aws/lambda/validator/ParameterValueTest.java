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

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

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
}
