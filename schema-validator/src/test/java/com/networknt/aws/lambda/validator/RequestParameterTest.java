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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RequestParameterTest {
    private static final String COOKIE = """
            {"in":"cookie","name":"session","required":true,"schema":{"type":"string","enum":["a=b"]}}
            """;

    private Status validate(String inherited, String operation, APIGatewayProxyRequestEvent event) throws Exception {
        return validate("3.0.3", inherited, operation, event);
    }

    private Status validate(String version, String inherited, String operation, APIGatewayProxyRequestEvent event) throws Exception {
        var spec = (OpenApi3) new OpenApiParser().parse("""
                {"openapi":"%s","info":{"title":"parameters","version":"1"},
                 "components":{"schemas":{"Ids":{"type":"array","items":{"type":"integer"}}}},
                 "paths":{"/items":{"parameters":[%s],"get":{"parameters":[%s],
                 "responses":{"200":{"description":"OK"}}}}}}
                """.formatted(version, inherited, operation), Path.of("parameters.json").toUri().toURL(), false);
        var path = spec.getPath("/items");
        var route = new ApiNormalisedPath("/items", "");
        var op = new OpenApiOperation(route, path, "get", path.getOperation("get"));
        return new RequestValidator(new SchemaValidator(spec), ValidatorConfig.load())
                .validateRequest(route, event.withPath("/items").withHttpMethod("GET"), op);
    }

    private APIGatewayProxyRequestEvent query(String name, String value) {
        return new APIGatewayProxyRequestEvent().withQueryStringParameters(Map.of(name, value));
    }

    private void error(String code, Status status) {
        assertNotNull(status, code);
        assertEquals(code, status.getCode());
    }

    @Test
    void emptyQueryValuesAreAbsentByDefaultAndWhenExplicitlyDisabled() throws Exception {
        for (String flag : List.of("", ",\"allowEmptyValue\":false")) {
            String required = """
                    {"in":"query","name":"f","required":true,"schema":{"type":"string"}%s}
                    """.formatted(flag);
            String optional = """
                    {"in":"query","name":"f","schema":{"type":"integer"}%s}
                    """.formatted(flag);
            error("ERR11000", validate(required, "", query("f", "")));
            error("ERR11000", validate("", required, query("f", "")));
            assertNull(validate(optional, "", query("f", "")));
            assertNull(validate("", optional, query("f", "")));
            assertNull(validate(required, "", query("f", "x")));
            error("ERR11004", validate(optional, "", query("f", "bad")));
        }
    }

    @Test
    void operationCanOverrideEmptyQueryPolicyWithoutDisablingSchemaChecks() throws Exception {
        String allow = """
                {"in":"query","name":"f","required":true,"allowEmptyValue":true,"schema":{"type":"string"}}
                """;
        String deny = allow.replace("Value\":true", "Value\":false");
        assertNull(validate(deny, allow, query("f", "")));
        error("ERR11000", validate(allow, deny, query("f", "")));
        error("ERR11000", validate(deny, allow, new APIGatewayProxyRequestEvent()));
        String integer = allow.replace("string", "integer").replace("\"required\":true,", "");
        error("ERR11004", validate("", integer, query("f", "")));
        assertNull(validate(integer, "", query("f", "42")));
    }

    @Test
    void repeatedKeysUseTheFullGatewayListAndValidateEachItem() throws Exception {
        String ids = """
                {"in":"query","name":"ids","required":true,
                 "schema":{"type":"array","minItems":2,"items":{"type":"integer"}}}
                """;
        var event = query("ids", "2").withMultiValueQueryStringParameters(Map.of("ids", List.of("1", "2")));
        assertNull(validate(ids, "", event));
        event.setQueryStringParameters(null);
        assertNull(validate("", ids, event));
        event.setMultiValueQueryStringParameters(Map.of("ids", List.of("bad", "2")));
        error("ERR11004", validate(ids, "", event));
        error("ERR11004", validate(ids, "", query("ids", "1")));
        error("ERR11000", validate(ids, "", query("ids", "")));
    }

    @Test
    void delimitedArraysRespectStyleAndExplode() throws Exception {
        for (String style : List.of("form", "spaceDelimited", "pipeDelimited")) {
            String delimiter = style.equals("form") ? "," : style.equals("spaceDelimited") ? " " : "|";
            String ids = """
                    {"in":"query","name":"ids","style":"%s","explode":false,
                     "schema":{"type":"array","minItems":2,"items":{"type":"integer"}}}
                    """.formatted(style);
            assertNull(validate(ids, "", query("ids", "1" + delimiter + "2")));
            error("ERR11004", validate("", ids, query("ids", "1" + delimiter + "bad")));
        }
    }

    @Test
    void explodedArraysPreserveCommasInsideItems() throws Exception {
        String ids = """
                {"in":"query","name":"ids","explode":true,
                 "schema":{"type":"array","maxItems":1,"items":{"enum":["a,b"]}}}
                """;
        assertNull(validate(ids, "", query("ids", "a,b")));
    }

    @Test
    void deepObjectChecksPresenceAndProperties() throws Exception {
        String filter = """
                {"in":"query","name":"f","required":true,"style":"deepObject","explode":true,
                 "schema":{"type":"object","required":["a"],"properties":{"a":{"type":"integer"}}}}
                """;
        assertNull(validate(filter, "", query("f[a]", "1")));
        error("ERR11004", validate("", filter, query("f[a]", "bad")));
        error("ERR11004", validate("", filter, query("f[b]", "1")));
        error("ERR11000", validate(filter, "", query("other[a]", "1")));
    }

    @Test
    void formObjectsSupportNamedFieldsAndAlternatingKeysAndValues() throws Exception {
        String filter = """
                {"in":"query","name":"f","required":true,"explode":%s,
                 "schema":{"type":"object","properties":{"a":{"type":"integer"}}}}
                """;
        assertNull(validate(filter.formatted(true), "", query("a", "1")));
        assertNull(validate("", filter.formatted(false), query("f", "a,1")));
        error("ERR11004", validate(filter.formatted(false), "", query("f", "a,bad")));
        error("ERR11004", validate(filter.formatted(false), "", query("f", "a")));
        error("ERR11004", validate(filter.formatted(false), "", query("f", "a,bad,a,1")));
    }

    @Test
    void requiredCookiesCannotBeSatisfiedByOtherLocations() throws Exception {
        var event = query("session", "a=b").withHeaders(Map.of("session", "a=b", "Cookie", "Session=a=b"));
        error("ERR11001", validate(COOKIE, "", event));
        error("ERR11001", validate("", COOKIE, event));
        assertNull(validate(COOKIE, COOKIE.replace("true", "false"), event));
    }

    @Test
    void cookieHeaderIsCaseInsensitiveAndValuesCanContainEquals() throws Exception {
        var event = new APIGatewayProxyRequestEvent().withHeaders(Map.of("cOoKiE", "x=1; session=a=b; y=2"));
        assertNull(validate(COOKIE, "", event));
        event.setHeaders(Map.of("Cookie", "session=bad"));
        error("ERR11004", validate("", COOKIE, event));
    }

    @Test
    void multiValueCookiesValidateEveryOccurrence() throws Exception {
        var event = new APIGatewayProxyRequestEvent()
                .withMultiValueHeaders(Map.of("COOKIE", List.of("other=1", "session=a=b")));
        assertNull(validate(COOKIE, "", event));
        event.setMultiValueHeaders(Map.of("cookie", List.of("session=bad", "session=a=b")));
        error("ERR11004", validate(COOKIE, "", event));
    }

    @Test
    void multiValueOnlyEventsUseTheSameEmptyAndRequiredRules() throws Exception {
        String required = """
                {"in":"query","name":"f","required":true,"schema":{"type":"integer"}}
                """;
        var event = new APIGatewayProxyRequestEvent().withMultiValueQueryStringParameters(Map.of("f", List.of("")));
        error("ERR11000", validate("", required, event));
        event.setMultiValueQueryStringParameters(Map.of("f", List.of("1")));
        assertNull(validate(required, "", event));
        event.setMultiValueQueryStringParameters(Map.of("f", List.of("wrong")));
        error("ERR11004", validate(required, "", event));
    }

    @Test
    void cookieOverrideLeavesSameNamedQueryAndOtherCookieRequired() throws Exception {
        String inherited = COOKIE + """
                ,{"in":"query","name":"session","required":true,"schema":{"type":"string"}},
                 {"in":"cookie","name":"tenant","required":true,"schema":{"type":"string"}}
                """;
        String override = COOKIE.replace("true", "false");
        var event = query("session", "query-only");
        error("ERR11001", validate(inherited, override, event));
        event.setHeaders(Map.of("cookie", "tenant=abc"));
        assertNull(validate(inherited, override, event));
        event.setQueryStringParameters(null);
        error("ERR11000", validate(inherited, override, event));
    }

    @Test
    void operationCanOverrideArrayExplodeSetting() throws Exception {
        String ids = """
                {"in":"query","name":"ids","explode":false,
                 "schema":{"type":"array","minItems":2,"items":{"type":"string"}}}
                """;
        assertNull(validate(ids, "", query("ids", "a,b")));
        error("ERR11004", validate(ids, ids.replace("false", "true"), query("ids", "a,b")));
    }

    private APIGatewayProxyRequestEvent repeated(String name, String... values) {
        return new APIGatewayProxyRequestEvent().withMultiValueQueryStringParameters(Map.of(name, List.of(values)));
    }

    @Test
    void complexCookiesAreNotTreatedAsScalarValues() throws Exception {
        String array = """
                {"in":"cookie","name":"ids","explode":false,"schema":{"type":"array","items":{"type":"integer"}}}
                """;
        String object = """
                {"in":"cookie","name":"f","required":true,"schema":{"type":"object","properties":{"a":{"type":"integer"}}}}
                """;
        var event = new APIGatewayProxyRequestEvent().withHeaders(Map.of("Cookie", "ids=1,2; a=1"));
        assertNull(validate(array, "", event));
        assertNull(validate("", object, event));
        error("ERR11001", validate(object + "," + COOKIE, "", event));
    }

    @Test
    void nestedDeepObjectKeysPreserveThePropertyHierarchy() throws Exception {
        String filter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","required":["a"],
                 "properties":{"a":{"type":"object","properties":{"b":{"type":"integer"}}}}}}
                """;
        assertNull(validate(filter, "", query("f[a][b]", "1")));
        error("ERR11004", validate(filter, "", query("f[a][b]", "bad")));
        var conflict = new APIGatewayProxyRequestEvent().withQueryStringParameters(Map.of("f[a]", "1", "f[a][b]", "2"));
        error("ERR11004", validate(filter, "", conflict));
    }

    @Test
    void repeatedArrayPropertiesPreserveAndValidateEveryItem() throws Exception {
        String filter = """
                {"in":"query","name":"f","style":"%s","explode":true,"schema":{"type":"object",
                 "properties":{"a":{"type":"array","minItems":2,"items":{"type":"integer"}}}}}
                """;
        for (String style : List.of("form", "deepObject")) {
            String key = style.equals("form") ? "a" : "f[a]";
            assertNull(validate(filter.formatted(style), "", repeated(key, "1", "2")));
            error("ERR11004", validate(filter.formatted(style), "", repeated(key, "bad", "2")));
            error("ERR11004", validate(filter.formatted(style), "", query(key, "1")));
        }
    }

    @Test
    void emptyArrayIsPresentAndStillChecksMinItems() throws Exception {
        String ids = """
                {"in":"query","name":"ids","required":true,"allowEmptyValue":true,
                 "schema":{"type":"array","minItems":0,"items":{"type":"integer"}}}
                """;
        assertNull(validate(ids, "", query("ids", "")));
        error("ERR11004", validate(ids.replace(":0", ":1"), "", query("ids", "")));
        error("ERR11000", validate(ids, "", new APIGatewayProxyRequestEvent()));
    }

    @Test
    void recognizesArraysDeclaredThroughItemsOrAllOf() throws Exception {
        for (String schema : List.of("""
                {"items":{"type":"integer"},"minItems":2}
                """, """
                {"allOf":[{"type":"array","minItems":2},{"items":{"type":"integer"}}]}
                """)) {
            String ids = "{\"in\":\"query\",\"name\":\"ids\",\"schema\":" + schema + "}";
            assertNull(validate(ids, "", repeated("ids", "1", "2")));
            error("ERR11004", validate(ids, "", repeated("ids", "bad", "2")));
        }
    }

    @Test
    void requiredHeadersCanComeFromMultiValueHeadersAlone() throws Exception {
        String header = """
                {"in":"header","name":"X-Tenant","required":true,"schema":{"type":"string","enum":["east"]}}
                """;
        var event = new APIGatewayProxyRequestEvent().withMultiValueHeaders(Map.of("x-tenant", List.of("east")));
        assertNull(validate(header, "", event));
        event.setMultiValueHeaders(Map.of("X-TENANT", List.of("west", "east")));
        error("ERR11004", validate("", header, event));
    }

    @Test
    void repeatedScalarsCannotHideUncheckedValues() throws Exception {
        String scalar = """
                {"in":"query","name":"n","schema":{"type":"integer"}}
                """;
        error("ERR11004", validate(scalar, "", repeated("n", "bad", "1")));
        error("ERR11004", validate(scalar, "", repeated("n", "1", "bad")));
    }

    @Test
    void arrayAlternativesValidateEveryItemRegardlessOfBranchOrder() throws Exception {
        for (String keyword : List.of("anyOf", "oneOf")) {
            String parameter = """
                    {"in":"query","name":"f","schema":{"%s":[{"type":"null"},
                     {"type":"array","minItems":2,"items":{"type":"integer"}}]}}
                    """.formatted(keyword);
            assertNull(validate(parameter, "", repeated("f", "1", "2")));
            error("ERR11004", validate("", parameter, repeated("f", "bad", "2")));
            error("ERR11004", validate(parameter, "", query("f", "1")));
        }
    }

    @Test
    void scalarOrArrayAcceptsBothSerializations() throws Exception {
        String parameter = """
                {"in":"query","name":"f","schema":{"anyOf":[{"type":"string","enum":["all"]},
                 {"type":"array","items":{"type":"integer"}}]}}
                """;
        assertNull(validate(parameter, "", query("f", "all")));
        assertNull(validate(parameter, "", repeated("f", "1", "2")));
        error("ERR11004", validate(parameter, "", repeated("f", "bad", "2")));
    }

    @Test
    void emptyAndContentSchemasAllowRepeatedQueryValuesButStillRequirePresence() throws Exception {
        for (String definition : List.of("\"schema\":{}", "\"content\":{\"application/json\":{}}")) {
            String parameter = "{\"in\":\"query\",\"name\":\"f\",\"required\":true," + definition + "}";
            assertNull(validate(parameter, "", repeated("f", "a", "b")));
            error("ERR11000", validate("", parameter, new APIGatewayProxyRequestEvent()));
        }
    }

    @Test
    void untypedConstraintsCheckEachRepeatedValue() throws Exception {
        String parameter = """
                {"in":"query","name":"f","schema":{"pattern":"^[a-z]+$"}}
                """;
        assertNull(validate(parameter, "", repeated("f", "a", "b")));
        error("ERR11004", validate(parameter, "", repeated("f", "1", "b")));
    }

    @Test
    void deepObjectFindsArrayPropertiesInCompositionsAndAdditionalProperties() throws Exception {
        String array = """
                {"type":"array","minItems":2,"items":{"type":"integer"}}
                """;
        for (String fields : List.of("""
                "allOf":[{"properties":{"x":%s}}]
                """, """
                "additionalProperties":%s
                """, """
                "properties":{"x":{"oneOf":[{"type":"null"},%s]}}
                """)) {
            String parameter = """
                    {"in":"query","name":"f","style":"deepObject","required":true,
                     "schema":{"type":"object",%s}}
                    """.formatted(fields.formatted(array));
            assertNull(validate(parameter, "", repeated("f[x]", "1", "2")), fields);
            error("ERR11004", validate(parameter, "", repeated("f[x]", "bad", "2")));
            error("ERR11004", validate(parameter, "", query("f[x]", "1")));
        }
    }

    @Test
    void deepObjectAllowsRepeatedUnconstrainedFieldsButRejectsRepeatedScalars() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object",
                 "properties":{"n":{"type":"integer"}}}}
                """;
        assertNull(validate(parameter, "", repeated("f[free]", "a", "b")));
        error("ERR11004", validate(parameter, "", repeated("f[n]", "bad", "2")));
        error("ERR11004", validate(parameter, "", repeated("f[n][]", "bad", "2")));
    }

    @Test
    void trailingBracketsBindToArrayPropertyEvenForOneItem() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","required":["a"],
                 "properties":{"a":{"type":"object","required":["ids"],"additionalProperties":false,
                 "properties":{"ids":{"type":"array","items":{"type":"integer"}}}}}}}
                """;
        assertNull(validate(parameter, "", repeated("f[a][ids][]", "1", "2")));
        assertNull(validate(parameter, "", query("f[a][ids][]", "1")));
        error("ERR11004", validate(parameter, "", repeated("f[a][ids][]", "bad", "2")));
    }

    @Test
    void openApi31NullableListsAndReferencedArraysCheckEveryValue() throws Exception {
        for (String schema : List.of("""
                {"type":["array","null"],"items":{"type":"integer"}}
                """, """
                {"oneOf":[{"type":"null"},{"$ref":"#/components/schemas/Ids"}]}
                """, """
                {"allOf":[{"$ref":"#/components/schemas/Ids"}]}
                """)) {
            String parameter = "{\"in\":\"query\",\"name\":\"f\",\"schema\":" + schema + "}";
            assertNull(validate("3.1.0", parameter, "", repeated("f", "1", "2")), schema);
            error("ERR11004", validate("3.1.0", parameter, "", repeated("f", "bad", "2")));
        }
    }

    @Test
    void explodedFormRecognizesPropertiesDeclaredByAllOf() throws Exception {
        String filter = """
                {"in":"query","name":"f","required":true,"schema":{"type":"object","allOf":[
                 {"properties":{"ids":{"$ref":"#/components/schemas/Ids"}}}]}}
                """;
        assertNull(validate(filter, "", repeated("ids", "1", "2")));
        error("ERR11004", validate(filter, "", repeated("ids", "bad", "2")));
    }

    @Test
    void mixedScalarAndObjectParametersAcceptNamedStringsAndStillRequirePresence() throws Exception {
        for (String keyword : List.of("anyOf", "oneOf")) {
            for (boolean explode : List.of(true, false)) {
                String parameter = """
                        {"in":"query","name":"f","required":true,"explode":%s,
                         "schema":{"%s":[{"type":"string"},{"type":"object","properties":{"a":{"type":"integer"}}}]}}
                        """.formatted(explode, keyword);
                assertNull(validate(parameter, "", query("f", "abc")), parameter);
                error("ERR11000", validate("", parameter, new APIGatewayProxyRequestEvent()));
                if (explode) {
                    assertNull(validate(parameter, "", query("a", "5")));
                    error("ERR11004", validate(parameter, "", query("a", "bad")));
                }
            }
        }
    }

    @Test
    void indexedDeepObjectArraysDoNotBecomeNumericPropertyMaps() throws Exception {
        String parameter = """
                {"in":"query","name":"f","required":true,"style":"deepObject",
                 "schema":{"type":"object","required":["a"],"properties":{
                  "a":{"type":"array","minItems":2,"items":{"type":"integer"}}}}}
                """;
        var event = new APIGatewayProxyRequestEvent().withQueryStringParameters(Map.of("f[a][0]", "1", "f[a][1]", "2"));
        assertNull(validate(parameter, "", event));
        String other = """
                {"in":"query","name":"n","required":true,"schema":{"type":"integer"}}
                """;
        error("ERR11000", validate(parameter, other, event));
        error("ERR11004", validate(parameter, "", query("f[a][]", "1")));
        error("ERR11004", validate(parameter, "", repeated("f[a]", "bad", "2")));
        error("ERR11000", validate(parameter, "", query("other[a][0]", "1")));
    }

    @Test
    void numericObjectPropertyNamesStillUseTheirSchema() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object",
                 "properties":{"a":{"type":"object","properties":{"0":{"type":"integer"}}}}}}
                """;
        error("ERR11004", validate(parameter, "", query("f[a][0]", "bad")));
    }

    @Test
    void namedScalarMustMatchBeforeTryingCompactObject() throws Exception {
        for (String keyword : List.of("anyOf", "oneOf")) {
            String parameter = """
                    {"in":"query","name":"f","schema":{"%s":[{"type":"integer"},
                     {"type":"object","required":["a"],"properties":{"a":{"type":"integer"}}}]}}
                    """.formatted(keyword);
            assertNull(validate(parameter, "", query("f", "5")));
            error("ERR11004", validate(parameter, "", query("f", "abc")));
            error("ERR11004", validate("", parameter, new APIGatewayProxyRequestEvent()
                    .withQueryStringParameters(Map.of("f", "x", "a", "bad"))));
            String compact = parameter.replace("\"schema\"", "\"explode\":false,\"schema\"");
            assertNull(validate("", compact, query("f", "a,5")));
            error("ERR11004", validate("", compact, query("f", "a,bad")));
        }
    }

    @Test
    void singleValuesMustMatchScalarOrArrayItems() throws Exception {
        for (String schema : List.of("""
                {"anyOf":[{"type":"array","items":{"type":"integer"}},{"type":"integer"}]}
                """, """
                {"oneOf":[{"type":"string","enum":["all"]},{"$ref":"#/components/schemas/Ids"}]}
                """, """
                {"type":["integer","array"],"items":{"type":"integer"}}
                """)) {
            String parameter = "{\"in\":\"query\",\"name\":\"f\",\"schema\":" + schema + "}";
            String deep = """
                    {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","properties":{"a":%s}}}
                    """.formatted(schema);
            assertNull(validate("3.1.0", parameter, "", query("f", "5")), schema);
            error("ERR11004", validate("3.1.0", parameter, "", query("f", "bad")));
            error("ERR11004", validate("3.1.0", "", deep, query("f[a]", "bad")));
            if (schema.contains("oneOf")) {
                assertNull(validate("3.1.0", parameter, "", query("f", "all")));
                assertNull(validate("3.1.0", "", deep, query("f[a]", "all")));
            }
        }
    }

    @Test
    void innerBracketsGroupObjectFieldsByOccurrence() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","properties":{
                 "a":{"type":"array","minItems":2,"items":{"type":"object","required":["b","c"],
                 "properties":{"b":{"type":"integer"},"c":{"type":"integer"}}}}}}}
                """;
        var event = new APIGatewayProxyRequestEvent().withMultiValueQueryStringParameters(Map.of(
                "f[a][][b]", List.of("1", "2"), "f[a][][c]", List.of("3", "4")));
        assertNull(validate("", parameter, event));
        assertNull(validate(parameter, "", new APIGatewayProxyRequestEvent().withQueryStringParameters(Map.of(
                "f[a][1][b]", "2", "f[a][0][b]", "1", "f[a][0][c]", "3", "f[a][1][c]", "4"))));
        error("ERR11004", validate(parameter, "", event.withMultiValueQueryStringParameters(Map.of(
                "f[a][][b]", List.of("1", "bad"), "f[a][][c]", List.of("3", "4")))));
        error("ERR11004", validate(parameter, "", event.withMultiValueQueryStringParameters(Map.of(
                "f[a][][b]", List.of("1"), "f[a][][c]", List.of("3")))));
    }

    @Test
    void indexedArraysCheckItemsAndSiblingsWithoutAllocatingForSparseIndexes() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","required":["b"],
                 "properties":{"a":{"$ref":"#/components/schemas/Ids"},"b":{"type":"integer"}}}}
                """;
        var event = new APIGatewayProxyRequestEvent();
        assertNull(validate(parameter, "", event.withQueryStringParameters(Map.of("f[a][0]", "1", "f[b]", "2"))));
        for (var values : List.of(Map.of("f[a][0]", "1", "f[b]", "bad"),
                Map.of("f[a][0]", "bad", "f[b]", "2"), Map.of("f[a][0]", "1"),
                Map.of("f[a][00]", "1", "f[b]", "2"),
                Map.of("f[a][0]", "1", "f[a]", "2", "f[b]", "3"))) {
            error("ERR11004", validate("", parameter, event.withQueryStringParameters(values)));
        }
    }

    @Test
    void queryArrayRulesDoNotChangeSharedHeaderComponents() throws Exception {
        String parameters = """
                {"in":"header","name":"X-Ids","required":true,"schema":{"$ref":"#/components/schemas/Ids"}},
                {"in":"query","name":"f","schema":{"anyOf":[{"type":"integer"},{"$ref":"#/components/schemas/Ids"}]}}
                """;
        assertNull(validate(parameters, "", query("f", "5").withHeaders(Map.of("X-Ids", "1,2"))));
        error("ERR11004", validate(parameters, "", query("f", "bad").withHeaders(Map.of("X-Ids", "1,2"))));
    }

    @Test
    void plainArraySchemasStillAcceptExistingQuerySerializations() throws Exception {
        String matrix = """
                {"in":"query","name":"f","schema":{"type":"array","items":{"type":"array","items":{"type":"integer"}}}}
                """;
        assertNull(validate(matrix, "", repeated("f", "1,2", "3,4")));
        String compact = """
                {"in":"query","name":"f","explode":false,"schema":{"type":"object","properties":{
                 "a":{"type":"array","items":{"type":"integer"}}}}}
                """;
        assertNull(validate(compact, "", query("f", "a,1")));
        String pattern = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","patternProperties":{
                 "^a":{"type":"array","items":{"type":"integer"}}}}}
                """;
        assertNull(validate("3.1.0", "", pattern, query("f[a]", "1")));
    }

    @Test
    void sparseRowsCompactInNumericOrderAfterEmptyValuesAreDropped() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","properties":{
                 "a":{"type":"array","items":{"type":"integer"},"minItems":1,"maxItems":2}}}}
                """;
        var event = new APIGatewayProxyRequestEvent();
        assertNull(validate("", parameter, event.withQueryStringParameters(Map.of("f[a][0]", "", "f[a][1]", "2"))));
        assertNull(validate(parameter, "", event.withQueryStringParameters(Map.of("f[a][2]", "1", "f[a][999999999999]", "2"))));
        error("ERR11004", validate(parameter, "", query("f[a][20]", "bad")));
        String ordered = parameter.replace("\"minItems\":1", "\"prefixItems\":[{\"enum\":[\"1\"]},{\"enum\":[\"2\"]}]");
        assertNull(validate("3.1.0", ordered, "", event.withQueryStringParameters(Map.of("f[a][10]", "2", "f[a][2]", "1"))));
        error("ERR11004", validate("3.1.0", ordered, "", event.withQueryStringParameters(Map.of("f[a][10]", "1", "f[a][2]", "2"))));
    }

    @Test
    void repeatedListInAnonymousRowStaysTogetherAndChecksEveryValue() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","properties":{
                 "a":{"type":"array","items":{"type":"object","required":["n","t"],"properties":{
                 "n":{"type":"string","enum":["x"]},"t":{"type":"array","items":{"type":"integer"}}}}}}}}
                """;
        var event = new APIGatewayProxyRequestEvent();
        assertNull(validate("", parameter, event.withMultiValueQueryStringParameters(Map.of(
                "f[a][][n]", List.of("x"), "f[a][][t][]", List.of("1", "2")))));
        assertNull(validate("", parameter, event.withMultiValueQueryStringParameters(Map.of(
                "f[a][][n]", List.of("x", "x"), "f[a][][t][]", List.of("1", "2")))));
        error("ERR11004", validate("", parameter, event.withMultiValueQueryStringParameters(Map.of(
                "f[a][][n]", List.of("x"), "f[a][][t][]", List.of("1", "bad")))));
        error("ERR11004", validate("", parameter, event.withMultiValueQueryStringParameters(Map.of(
                "f[a][][n]", List.of("bad"), "f[a][][t][]", List.of("1", "2")))));
    }

    @Test
    void deepObjectRootArraysValidateItemsAndSize() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"array","minItems":2,"items":{"type":"integer"}}}
                """;
        var event = new APIGatewayProxyRequestEvent();
        assertNull(validate(parameter, "", event.withQueryStringParameters(Map.of("f[0]", "1", "f[1]", "2"))));
        error("ERR11004", validate(parameter, "", query("f[0]", "1")));
        error("ERR11004", validate(parameter, "", event.withQueryStringParameters(Map.of("f[0]", "1", "f[1]", "bad"))));
    }

    @Test
    void untypedScalarKeywordsWorkAlongsideArraysAndObjects() throws Exception {
        for (String keyword : List.of("\"enum\":[\"all\"]", "\"const\":\"all\"")) {
            for (String other : List.of("{\"type\":\"array\",\"items\":{\"type\":\"integer\"}}",
                    "{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"integer\"}}}")) {
                String schema = "{\"oneOf\":[{" + keyword + "}," + other + "]}";
                String parameter = "{\"in\":\"query\",\"name\":\"f\",\"required\":true,\"schema\":" + schema + "}";
                assertNull(validate("3.1.0", parameter, "", query("f", "all")));
                error("ERR11004", validate("3.1.0", parameter, "", query("f", "bad")));
                String deep = """
                        {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","properties":{"a":%s}}}
                        """.formatted(schema);
                assertNull(validate("3.1.0", "", deep, query("f[a]", "all")));
                error("ERR11004", validate("3.1.0", "", deep, query("f[a]", "bad")));
            }
        }
    }

    @Test
    void undeclaredBracketedListDoesNotCreateAnonymousRows() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","properties":{
                 "a":{"type":"array","items":{"type":"object","required":["n"],"additionalProperties":true,
                 "properties":{"n":{"type":"string","enum":["x"]}}}}}}}
                """;
        var event = new APIGatewayProxyRequestEvent().withMultiValueQueryStringParameters(Map.of(
                "f[a][][n]", List.of("x"), "f[a][][z][]", List.of("1", "2")));
        assertNull(validate("", parameter, event));
        error("ERR11004", validate(parameter.replace("true", "false"), "", event));
        error("ERR11004", validate(parameter, "", event.withMultiValueQueryStringParameters(Map.of(
                "f[a][][n]", List.of("bad"), "f[a][][z][]", List.of("1", "2")))));
    }

    @Test
    void compactObjectChoosesScalarOrOneItemList() throws Exception {
        String parameter = """
                {"in":"query","name":"f","explode":false,"schema":{"type":"object","properties":{
                 "a":{"anyOf":[{"type":"integer"},{"type":"array","items":{"type":"string","pattern":"^a"}}]}}}}
                """;
        assertNull(validate(parameter, "", query("f", "a,abc")));
        assertNull(validate("", parameter, query("f", "a,5")));
        error("ERR11004", validate(parameter, "", query("f", "a,bad")));
    }

    @Test
    void patternPropertiesChooseScalarOrOneItemList() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","additionalProperties":false,
                 "patternProperties":{"^x":{"oneOf":[{"type":"integer"},
                 {"type":"array","items":{"type":"string","pattern":"^a"}}]}}}}
                """;
        assertNull(validate("3.1.0", "", parameter, query("f[x1]", "abc")));
        assertNull(validate("3.1.0", parameter, "", query("f[x1]", "5")));
        error("ERR11004", validate("3.1.0", parameter, "", query("f[x1]", "bad")));
        error("ERR11004", validate("3.1.0", parameter, "", query("f[y1]", "abc")));
        error("ERR11004", validate("3.1.0", parameter, "", repeated("f[x1]", "abc", "bad")));
    }

    @Test
    void numericKeysCanRepresentMapEntriesOrArrayItemsInEitherOrder() throws Exception {
        for (String keyword : List.of("anyOf", "oneOf")) {
            String parameter = """
                    {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","properties":{
                     "a":{"%s":[{"type":"array","items":{"type":"integer"}},
                     {"type":"object","additionalProperties":{"type":"string","pattern":"^a"}}]}}}}
                    """.formatted(keyword);
            assertNull(validate(parameter, "", query("f[a][5]", "abc")));
            assertNull(validate("", parameter, query("f[a][5]", "1")));
            error("ERR11004", validate(parameter, "", query("f[a][5]", "bad")));
            for (String first : List.of("5", "x")) {
                var keys = new java.util.LinkedHashMap<String, String>();
                keys.put("f[a][" + first + "]", "abc");
                keys.put("f[a][" + (first.equals("5") ? "x" : "5") + "]", "abc");
                var event = new APIGatewayProxyRequestEvent().withQueryStringParameters(keys);
                assertNull(validate("", parameter, event));
                keys.put("f[a][x]", "bad");
                error("ERR11004", validate(parameter, "", event.withQueryStringParameters(keys)));
            }
        }
    }

    @Test
    void deepObjectRootBracketsValidateAllItemsAndPresence() throws Exception {
        String parameter = """
                {"in":"query","name":"f","required":true,"style":"deepObject","schema":{
                 "type":"array","minItems":2,"items":{"type":"integer"}}}
                """;
        assertNull(validate(parameter, "", repeated("f[]", "1", "2")));
        error("ERR11004", validate("", parameter, repeated("f[]", "1", "bad")));
        error("ERR11004", validate(parameter, "", query("f[]", "1")));
        error("ERR11000", validate(parameter, "", query("f[]", "")));
        error("ERR11004", validate(parameter, "", new APIGatewayProxyRequestEvent()
                .withQueryStringParameters(Map.of("f[]", "1", "f[0]", "2"))));
    }

    @Test
    void numericKeysUseTheEntirePropertySchemaBeforeChoosingAnArray() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","properties":{
                 "a":{"minItems":2,"anyOf":[{"$ref":"#/components/schemas/Ids"},
                 {"type":"object","additionalProperties":{"enum":["1"]}}]}}}}
                """;
        assertNull(validate(parameter, "", query("f[a][7]", "1")));
        error("ERR11004", validate(parameter, "", query("f[a][7]", "2")));
        assertNull(validate("", parameter, new APIGatewayProxyRequestEvent()
                .withQueryStringParameters(Map.of("f[a][0]", "2", "f[a][7]", "3"))));
    }

    @Test
    void rootMapKeysStayIntactAndRootListsEnforceEmptyValueRules() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"oneOf":[
                 {"$ref":"#/components/schemas/Ids"},
                 {"type":"object","required":["05"],"properties":{"05":{"enum":["abc"]}}}]}}
                """;
        assertNull(validate(parameter, "", query("f[05]", "abc")));
        error("ERR11004", validate(parameter, "", query("f[05]", "bad")));
        assertNull(validate(parameter, "", query("f[]", "2")));
        String empty = """
                {"in":"query","name":"f","style":"deepObject","allowEmptyValue":true,
                 "required":true,"schema":{"type":"array","items":{"type":"integer"}}}
                """;
        assertNull(validate("", empty, query("f[]", "")));
    }

    @Test
    void patternPropertiesRetainObjectAlongsideScalarAndArray() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object",
                 "patternProperties":{"^x":{"anyOf":[{"type":"integer"},{"type":"array","items":{"type":"integer"}},
                 {"type":"object","required":["k"],"properties":{"k":{"enum":["v"]}}}]}}}}
                """;
        assertNull(validate("3.1.0", parameter, "", query("f[x1][k]", "v")));
        assertNull(validate("3.1.0", "", parameter, query("f[x1]", "5")));
        assertNull(validate("3.1.0", "", parameter, repeated("f[x1]", "1", "2")));
        error("ERR11004", validate("3.1.0", parameter, "", query("f[x1][k]", "bad")));
        error("ERR11004", validate("3.1.0", parameter, "", query("f[x1][other]", "v")));
    }

    @Test
    void indexedPatternPropertiesTryArrayAndMapAndEnforceEveryMatch() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object",
                 "patternProperties":{"^x":{"oneOf":[{"type":"array","items":{"type":"integer"}},
                 {"type":"object","required":["k"]}]},"1$":{"maxItems":2}}}}
                """;
        var event = new APIGatewayProxyRequestEvent();
        assertNull(validate("3.1.0", "", parameter, event.withQueryStringParameters(
                Map.of("f[x1][0]", "1", "f[x1][1]", "2"))));
        assertNull(validate("3.1.0", parameter, "", query("f[x1][k]", "v")));
        error("ERR11004", validate("3.1.0", parameter, "", query("f[x1][0]", "bad")));
        error("ERR11004", validate("3.1.0", parameter, "", event.withQueryStringParameters(
                Map.of("f[x1][0]", "1", "f[x1][1]", "2", "f[x1][2]", "3"))));
    }

    @Test
    void untypedPropertyDoesNotOverrideScalarPatternChoice() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object",
                 "properties":{"x1":{"description":"selector"}},"patternProperties":{"^x":{"anyOf":[
                 {"enum":["all"]},{"$ref":"#/components/schemas/Ids"}]}}}}
                """;
        assertNull(validate("3.1.0", parameter, "", query("f[x1]", "all")));
        assertNull(validate("3.1.0", "", parameter, query("f[x1]", "5")));
        error("ERR11004", validate("3.1.0", parameter, "", query("f[x1]", "bad")));
    }

    @Test
    void booleanPatternsRespectDeclaredAlternatives() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object",
                 "properties":{"x1":{"anyOf":[{"enum":["all"]},{"$ref":"#/components/schemas/Ids"}]}},
                 "patternProperties":{"^x":true}}}
                """;
        assertNull(validate("3.1.0", parameter, "", query("f[x1]", "all")));
        error("ERR11004", validate("3.1.0", parameter.replace("true", "false"), "", query("f[x1]", "all")));
    }

    @Test
    void requiredQueryChecksSurviveUnrelatedObjectKeywordsAndEmptyAlternatives() throws Exception {
        for (String schema : List.of("""
                {"type":"string","enum":["a"],"additionalProperties":false}
                """, """
                {"anyOf":[{"type":"string"},{}]}
                """)) {
            String parameter = """
                    {"in":"query","name":"f","required":true,"schema":%s}
                    """.formatted(schema);
            error("ERR11000", validate(parameter, "", new APIGatewayProxyRequestEvent()));
            assertNull(validate("", parameter, query("f", "a")));
            if (schema.contains("enum")) error("ERR11004", validate("", parameter, query("f", "bad")));
        }
    }

    @Test
    void requiredScalarCookiesStillCheckPresenceAndValue() throws Exception {
        String parameter = """
                {"in":"cookie","name":"session","required":true,"schema":{
                 "anyOf":[{"type":"string"},{}],"enum":["a"]}}
                """;
        error("ERR11001", validate("", parameter, new APIGatewayProxyRequestEvent()));
        assertNull(validate(parameter, "", new APIGatewayProxyRequestEvent().withHeaders(Map.of("Cookie", "session=a"))));
        error("ERR11004", validate(parameter, "", new APIGatewayProxyRequestEvent().withHeaders(Map.of("Cookie", "session=b"))));
    }

    @Test
    void objectAlternativesCanGiveTheSamePropertyDifferentTypes() throws Exception {
        for (String keyword : List.of("anyOf", "oneOf")) {
            String schema = """
                    {"%s":[{"type":"object","required":["a"],"properties":{"a":{"enum":["all"]}}},
                     {"type":"object","required":["a"],"properties":{"a":{"anyOf":[
                     {"type":"integer"},{"$ref":"#/components/schemas/Ids"}]}}}]}
                    """.formatted(keyword);
            String parameter = """
                    {"in":"query","name":"f","style":"%s","explode":%s,"schema":%s}
                    """;
            assertNull(validate(parameter.formatted("deepObject", true, schema), "", query("f[a]", "all")));
            assertNull(validate("", parameter.formatted("form", false, schema), query("f", "a,all")));
            assertNull(validate(parameter.formatted("form", true, schema), "", query("a", "all")));
            assertNull(validate("", parameter.formatted("deepObject", true, schema), repeated("f[a]", "1", "2")));
            error("ERR11004", validate("", parameter.formatted("deepObject", true, schema), query("f[a]", "bad")));
        }
    }

    @Test
    void taggedObjectAlternativesValidateTheSelectedVariant() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"oneOf":[
                 {"type":"object","required":["kind","a"],"properties":{"kind":{"enum":["keyword"]},"a":{"enum":["all"]}}},
                 {"type":"object","required":["kind","a"],"properties":{"kind":{"enum":["ids"]},
                  "a":{"anyOf":[{"type":"integer"},{"$ref":"#/components/schemas/Ids"}]}}}]}}
                """;
        var event = new APIGatewayProxyRequestEvent();
        assertNull(validate(parameter, "", event.withQueryStringParameters(Map.of("f[kind]", "keyword", "f[a]", "all"))));
        error("ERR11004", validate(parameter, "", event.withQueryStringParameters(Map.of("f[kind]", "ids", "f[a]", "all"))));
    }

    @Test
    void repeatedNumericMapKeysCanHoldListsWithoutRelaxingScalarIndexes() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","properties":{
                 "a":{"anyOf":[{"type":"array","items":{"type":"integer"}},
                 {"type":"object","additionalProperties":{"type":"array","minItems":2,
                 "items":{"type":"string","pattern":"^[xy]$"}}}]}}}}
                """;
        for (String key : List.of("f[a][x]", "f[a][5]", "f[a][5][]")) {
            assertNull(validate(parameter, "", repeated(key, "x", "y")));
            error("ERR11004", validate("", parameter, repeated(key, "x", "bad")));
        }
        String scalar = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","properties":{
                 "a":{"type":"array","items":{"type":"integer"}}}}}
                """;
        error("ERR11004", validate(scalar, "", repeated("f[a][5]", "1", "2")));
    }

    @Test
    void patternRowsFollowItemsPropertiesAdditionalPropertiesAndNestedPatterns() throws Exception {
        for (String fields : List.of(
                "\"properties\":{\"t\":{\"$ref\":\"#/components/schemas/Ids\"}}",
                "\"additionalProperties\":{\"type\":\"array\",\"items\":{\"type\":\"integer\"}},\"properties\":{\"n\":{\"type\":\"string\"}}",
                "\"patternProperties\":{\"^t\":{\"type\":\"array\",\"items\":{\"type\":\"integer\"}}}")) {
            String parameter = """
                    {"in":"query","name":"f","style":"deepObject","schema":{"type":"object",
                     "patternProperties":{"^x":{"type":"array","items":{"type":"object","required":["n","t"],%s}}}}}
                    """.formatted(fields);
            var event = new APIGatewayProxyRequestEvent();
            assertNull(validate("3.1.0", "", parameter, event.withMultiValueQueryStringParameters(
                    Map.of("f[x1][][n]", List.of("x"), "f[x1][][t]", List.of("1", "2")))), fields);
            error("ERR11004", validate("3.1.0", parameter, "", event.withMultiValueQueryStringParameters(
                    Map.of("f[x1][][n]", List.of("x"), "f[x1][][t]", List.of("bad", "2")))));
        }
    }

    @Test
    void patternArrayAlternativesAllowUntypedObjects() throws Exception {
        for (String choice : List.of("{\"required\":[\"k\"]}", "{}", "true")) {
            String parameter = """
                    {"in":"query","name":"f","style":"deepObject","schema":{"type":"object",
                     "patternProperties":{"^x":{"anyOf":[{"type":"array","items":{"type":"integer"}},%s]}}}}
                    """.formatted(choice);
            assertNull(validate("3.1.0", parameter, "", query("f[x1][k]", "v")), choice);
            if (choice.contains("required")) {
                error("ERR11004", validate("3.1.0", "", parameter, query("f[x1][other]", "v")));
            }
        }
    }

    @Test
    void singleAndNestedNumericKeysUseMapValueSchemas() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","properties":{
                 "a":{"anyOf":[{"type":"array","items":{"type":"integer"}},
                 {"type":"object","additionalProperties":%s}]}}}}
                """;
        String choice = """
                {"anyOf":[{"type":"integer"},{"type":"array","items":{"type":"string","enum":["abc"]}}]}
                """;
        String direct = parameter.formatted(choice);
        assertNull(validate(direct, "", query("f[a][5]", "abc")));
        assertNull(validate(direct, "", query("f[a][5]", "3")));
        error("ERR11004", validate(direct, "", query("f[a][5]", "bad")));
        String keyword = parameter.formatted("""
                {"anyOf":[{"enum":["all"]},{"$ref":"#/components/schemas/Ids"}]}
                """);
        assertNull(validate(keyword, "", query("f[a][5]", "all")));
        assertNull(validate(keyword, "", query("f[a][5]", "3")));
        error("ERR11004", validate(keyword, "", query("f[a][5]", "bad")));
        String nested = parameter.formatted("{\"type\":\"object\",\"properties\":{\"t\":" + choice + "}}");
        assertNull(validate("", nested, query("f[a][5][t]", "abc")));
        error("ERR11004", validate("", nested, query("f[a][5][t]", "bad")));
    }

    @Test
    void numericKeysWithNamedSiblingsUseMapValuesInEitherOrder() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","properties":{
                 "a":{"anyOf":[{"type":"array","items":{"type":"integer"}},
                 {"type":"object","additionalProperties":{"anyOf":[{"enum":["all"]},{"$ref":"#/components/schemas/Ids"}]}}]}}}}
                """;
        for (String first : List.of("5", "x")) {
            var values = new java.util.LinkedHashMap<String, String>();
            values.put("f[a][" + first + "]", first.equals("5") ? "3" : "all");
            values.put("f[a][x]", "all");
            values.put("f[a][5]", "3");
            var event = new APIGatewayProxyRequestEvent();
            assertNull(validate("", parameter, event.withQueryStringParameters(values)));
            values.put("f[a][5]", "bad");
            error("ERR11004", validate(parameter, "", event.withQueryStringParameters(values)));
        }
    }

    @Test
    void mixedPatternsRespectVariantBoundariesAndOneOfExclusivity() throws Exception {
        String keyword = """
                {"anyOf":[{"enum":["all"]},{"$ref":"#/components/schemas/Ids"}]}
                """;
        for (String first : List.of("\"properties\":{\"x1\":" + keyword + "}",
                "\"patternProperties\":{\"^x\":" + keyword + "}", "\"additionalProperties\":" + keyword)) {
            for (String op : List.of("anyOf", "oneOf")) {
                String parameter = """
                        {"in":"query","name":"f","style":"deepObject","schema":{"%s":[
                         {"type":"object",%s},{"type":"object","patternProperties":{
                         "^x":{"anyOf":[{"type":"integer"},{"$ref":"#/components/schemas/Ids"}]}}}]}}
                        """.formatted(op, first);
                assertNull(validate("3.1.0", parameter, "", query("f[x1]", "all")), first);
                error("ERR11004", validate("3.1.0", "", parameter, query("f[x1]", "bad")));
                Status both = validate("3.1.0", parameter, "", repeated("f[x1]", "1", "2"));
                if ("oneOf".equals(op)) error("ERR11004", both);
                else assertNull(both);
            }
        }
    }

    @Test
    void explicitObjectAndItsPatternKeepNumericPropertyNames() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object",
                 "properties":{"x1":{"type":"object","required":["0"],"properties":{"0":{"enum":["1"]}}}},
                 "patternProperties":{"^x":{"anyOf":[{"type":"object"},{"$ref":"#/components/schemas/Ids"}]}}}}
                """;
        assertNull(validate("3.1.0", parameter, "", query("f[x1][0]", "1")));
        error("ERR11004", validate("3.1.0", parameter, "", query("f[x1][0]", "2")));
    }

    @Test
    void plainPatternArraysCheckSingleRepeatedAndIndexedItems() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object",
                 "patternProperties":{"^x":{"type":"array","items":{"type":"integer"},"minItems":%d}}}}
                """;
        error("ERR11004", validate("3.1.0", "", parameter.formatted(1), query("f[x1]", "bad")));
        assertNull(validate("3.1.0", parameter.formatted(1), "", query("f[x1]", "3")));
        error("ERR11004", validate("3.1.0", "", parameter.formatted(2), query("f[x1][0]", "1")));
        assertNull(validate("3.1.0", parameter.formatted(2), "", new APIGatewayProxyRequestEvent()
                .withQueryStringParameters(Map.of("f[x1][0]", "1", "f[x1][1]", "2"))));
        error("ERR11004", validate("3.1.0", parameter.formatted(2), "", repeated("f[x1]", "1", "bad")));
    }

    @Test
    void patternObjectFieldsChooseScalarOrList() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object",
                 "patternProperties":{"^x":{"type":"object","properties":{"t":{"anyOf":[
                 {"type":"integer"},{"type":"array","items":{"type":"string","pattern":"^a"}}]}}}}}}
                """;
        assertNull(validate("3.1.0", parameter, "", query("f[x1][t]", "abc")));
        assertNull(validate("3.1.0", "", parameter, query("f[x1][t]", "3")));
        error("ERR11004", validate("3.1.0", "", parameter, query("f[x1][t]", "bad")));
    }

    @Test
    void propertyAndOverlappingPatternsMustAgreeWithinOneVariant() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object",
                 "properties":{"x1":{"enum":["all","apple","other"]}},
                 "patternProperties":{
                 "^x":{"anyOf":[{"type":"string","pattern":"^a"},{"$ref":"#/components/schemas/Ids"}]},
                 "1$":{"anyOf":[{"type":"string","pattern":"l$"},{"$ref":"#/components/schemas/Ids"}]}}}}
                """;
        assertNull(validate("3.1.0", parameter, "", query("f[x1]", "all")));
        for (String invalid : List.of("apple", "other", "annual", "1")) {
            error("ERR11004", validate("3.1.0", parameter, "", query("f[x1]", invalid)));
        }
    }

    @Test
    void untypedAlternativeDoesNotMakeAnObjectMatchAnArrayInOneOf() throws Exception {
        for (String choice : List.of("true", "{}", "{\"required\":[\"k\"]}")) {
            String parameter = """
                    {"in":"query","name":"f","style":"deepObject","schema":{"type":"object",
                     "patternProperties":{"^x":{"oneOf":[{"type":"array","items":{"type":"integer"}},%s]}}}}
                    """.formatted(choice);
            assertNull(validate("3.1.0", parameter, "", query("f[x1][k]", "v")), choice);
        }
    }

    @Test
    void openConstraintsDoNotTurnRequiredArraysIntoMaps() throws Exception {
        for (String open : List.of("true", "{}", "{\"description\":\"open\"}")) {
            String parameter = """
                    {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","allOf":[
                     {"properties":{"ids":{"$ref":"#/components/schemas/Ids"}}},{"additionalProperties":%s}]}}
                    """.formatted(open);
            assertNull(validate("3.1.0", parameter, "", query("f[ids][0]", "1")));
            error("ERR11004", validate("3.1.0", parameter, "", query("f[ids][0]", "bad")));
        }
    }

    @Test
    void openObjectVariantsDoNotChooseTextForTypedListValues() throws Exception {
        for (String open : List.of("true", "{}", "{\"description\":\"open\"}")) {
            String parameter = """
                    {"in":"query","name":"f","style":"deepObject","schema":{"oneOf":[
                     {"type":"object","properties":{"kind":{"enum":["open"]},"x":%s}},
                     {"type":"object","properties":{"kind":{"enum":["typed"]},
                      "x":{"anyOf":[{"enum":["all"]},{"$ref":"#/components/schemas/Ids"}]}}}]}}
                    """.formatted(open);
            var event = new APIGatewayProxyRequestEvent();
            assertNull(validate("3.1.0", parameter, "", event.withQueryStringParameters(Map.of("f[kind]", "typed", "f[x]", "1"))));
            assertNull(validate("3.1.0", parameter, "", event.withQueryStringParameters(Map.of("f[kind]", "typed", "f[x]", "all"))));
            error("ERR11004", validate("3.1.0", parameter, "", event.withQueryStringParameters(Map.of("f[kind]", "typed", "f[x]", "bad"))));
        }
    }

    @Test
    void indexedArraysAndMapsDecodeTheirValuesIndependently() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","properties":{
                 "a":{"anyOf":[{"type":"array","items":{"$ref":"#/components/schemas/Ids"}},
                 {"type":"object","required":["name"],"additionalProperties":{"type":"string"}}]},
                 "b":{"anyOf":[{"$ref":"#/components/schemas/Ids"},
                 {"type":"object","additionalProperties":{"anyOf":[{"enum":["all"]},{"$ref":"#/components/schemas/Ids"}]}}]}}}}
                """;
        assertNull(validate(parameter, "", query("f[a][0]", "1")));
        error("ERR11004", validate(parameter, "", query("f[a][0]", "bad")));
        var event = new APIGatewayProxyRequestEvent();
        assertNull(validate("", parameter, event.withQueryStringParameters(Map.of("f[b][5]", "3", "f[b][7]", "all"))));
        error("ERR11004", validate(parameter, "", event.withQueryStringParameters(Map.of("f[b][5]", "bad", "f[b][7]", "all"))));
    }

    @Test
    void compactArraysCheckTheSingleItem() throws Exception {
        String parameter = """
                {"in":"query","name":"f","explode":false,"schema":{"type":"object",
                 "properties":{"a":{"$ref":"#/components/schemas/Ids"}},
                 "patternProperties":{"^x":{"type":"array","items":{"type":"integer"}}}}}
                """;
        for (String key : List.of("a", "x1")) {
            assertNull(validate("3.1.0", parameter, "", query("f", key + ",1")));
            error("ERR11004", validate("3.1.0", parameter, "", query("f", key + ",bad")));
        }
    }

    @Test
    void deepObjectDepthBoundary() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object"}}
                """;
        assertNull(validate(parameter, "", query("f" + "[k]".repeat(10), "ok")));
        error("ERR11004", validate(parameter, "", query("f" + "[k]".repeat(11), "ok")));
    }

    @Test
    void projectedChoicesKeepEachDistinctFieldSchemaOnce() throws Exception {
        var schema = com.networknt.config.Config.getInstance().getMapper().readTree("""
                {"anyOf":[
                 {"properties":{"x":{"$ref":"#/components/schemas/Ids"}}},
                 {"properties":{"x":{"anyOf":[{"type":"integer"},{"$ref":"#/components/schemas/Ids"}]}}},
                 {"properties":{"x":{"type":"integer"}}}]}
                """);
        var field = new SchemaValidator().queryChild(schema, "x", SchemaValidator.QueryKey.PROPERTY);
        assertEquals(2, field.path("anyOf").size());
        assertEquals("#/components/schemas/Ids", field.at("/anyOf/0/$ref").asText());
        assertEquals("integer", field.at("/anyOf/1/type").asText());
    }

    @Test
    void absentLeavesDoNotConflictWithNestedValues() throws Exception {
        String parameter = """
                {"in":"query","name":"f","style":"deepObject","allowEmptyValue":false,
                 "schema":{"type":"object","required":["a"],"properties":{"a":{"anyOf":[
                  {"type":"array","items":{"type":"integer"}},{"type":"object","required":["k"]}]}}}}
                """;
        for (String key : List.of("f[a][0]", "f[a][]", "f[a][k]")) {
            for (boolean first : List.of(true, false)) {
                var fields = new java.util.LinkedHashMap<String, String>();
                if (first) fields.put("f[a]", "");
                fields.put(key, "1");
                if (!first) fields.put("f[a]", "");
                var event = new APIGatewayProxyRequestEvent().withQueryStringParameters(fields);
                assertNull(validate(parameter, "", event));
                error("ERR11004", validate(parameter.replace("false", "true"), "", event));
            }
        }
    }

    @Test
    void compactBlankArrayFieldIsAbsent() throws Exception {
        String parameter = """
                {"in":"query","name":"f","explode":false,"schema":{"type":"object","required":["b"],
                 "properties":{"a":{"$ref":"#/components/schemas/Ids"},"b":{"type":"string"}}}}
                """;
        assertNull(validate(parameter, "", query("f", "a,,b,x")));
        error("ERR11004", validate(parameter, "", query("f", "a,bad,b,x")));
    }

    @Test
    void openSiblingDoesNotTurnIndexedValuesIntoMaps() throws Exception {
        for (String open : List.of("true", "{}")) {
            for (String ids : List.of(
                    "{\"anyOf\":[{\"type\":\"integer\"},{\"type\":\"array\",\"items\":{\"enum\":[\"all\"]}}]}",
                    "{\"anyOf\":[{\"$ref\":\"#/components/schemas/Ids\"},{\"type\":\"array\",\"items\":{\"enum\":[\"all\"]}}]}",
                    "{\"items\":{\"type\":\"integer\"}}")) {
                String parameter = """
                        {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","allOf":[
                         {"additionalProperties":%s},{"properties":{"ids":%s}}]}}
                        """.formatted(open, ids);
                assertNull(validate("3.1.0", parameter, "", query("f[ids][0]", ids.contains("enum") ? "all" : "1")));
                error("ERR11004", validate("3.1.0", parameter, "", query("f[ids][0]", "bad")));
            }
        }
    }

    @Test
    void openVariantDoesNotSelectTheContainerForTypedFields() throws Exception {
        String template = """
                {"in":"query","name":"f","style":"deepObject","schema":{"type":"object","oneOf":[
                 {"properties":{"t":{"enum":["x"]}},"additionalProperties":%s},
                 {"properties":{"t":{"enum":["y"]},"a":%s}}]}}
                """;
        String array = "{\"$ref\":\"#/components/schemas/Ids\"}";
        String either = """
                {"anyOf":[{"$ref":"#/components/schemas/Ids"},
                 {"type":"object","additionalProperties":{"type":"array","items":{"enum":["x"]}}}]}
                """;
        var event = new APIGatewayProxyRequestEvent();
        for (String open : List.of("true", "{}")) {
            error("ERR11004", validate("3.1.0", template.formatted(open, array), "",
                    event.withQueryStringParameters(Map.of("f[t]", "y", "f[a][k]", "1"))));
            assertNull(validate("3.1.0", template.formatted(open, either), "",
                    event.withQueryStringParameters(Map.of("f[t]", "y", "f[a][5]", "x"))));
        }
    }
}
