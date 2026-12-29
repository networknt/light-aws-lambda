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
import java.util.StringJoiner;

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
        return validate(content, headers, null, body);
    }

    private Status validate(String content, Map<String, String> headers,
                            Map<String, List<String>> multiHeaders, String body) throws Exception {
        var spec = (OpenApi3) new OpenApiParser().parse("""
                {"openapi":"3.0.3","info":{"title":"body","version":"1"},
                 "paths":{"/items":{"post":{"requestBody":{"content":{%s}},
                  "responses":{"200":{"description":"OK"}}}}}}
                """.formatted(content), Path.of("body.json").toUri().toURL(), false);
        var path = spec.getPath("/items");
        var normalized = new ApiNormalisedPath("/items", "");
        var operation = new OpenApiOperation(normalized, path, "post", path.getOperation("post"));
        var request = new APIGatewayProxyRequestEvent().withPath("/items").withHttpMethod("POST")
                .withHeaders(headers).withMultiValueHeaders(multiHeaders).withBody(body);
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
            assertEquals("ERR11108",
                    validate(xml, Map.of("Content-Type", type), "{}").getCode(), type);
        }
        assertEquals("ERR11108", validate(xml, Map.of(), "{}").getCode());
    }

    @Test
    void mediaTypeRangesAcceptJson() throws Exception {
        for (String range : new String[]{"*/*", "application/*", "Application/*; charset=utf-8"}) {
            String content = """
                    "%s":{"schema":{"type":"object","required":["name"]}}
                    """.formatted(range);
            for (var headers : List.of(Map.of("Content-Type", "application/json"),
                    Map.of("Content-Type", "Application/JSON"), Map.<String, String>of())) {
                assertNull(validate(content, headers, "{\"name\":\"cat\"}"), range);
                assertEquals(SchemaValidator.VALIDATOR_SCHEMA, validate(content, headers, "{}").getCode(), range);
            }
        }
    }

    @Test
    void mostSpecificJsonMediaTypeWins() throws Exception {
        // listed from least to most specific, so the first key must not win.
        String[] keys = {"*/*", "application/*", "application/json; version=2", "application/json"};
        for (int last = 1; last < keys.length; last++) {
            var content = new StringJoiner(",");
            for (int i = 0; i <= last; i++) {
                content.add("""
                        "%s":{"schema":{"type":"object","required":["key%d"]}}
                        """.formatted(keys[i], i));
            }
            var headers = Map.of("Content-Type", "application/json");
            assertNull(validate(content.toString(), headers, "{\"key%d\":1}".formatted(last)), keys[last]);
            assertEquals(SchemaValidator.VALIDATOR_SCHEMA,
                    validate(content.toString(), headers, "{\"key0\":1}").getCode(), keys[last]);
        }
    }

    @Test
    void otherMediaTypeRangesDoNotAcceptJson() throws Exception {
        String content = """
                "text/*":{"schema":{"type":"object"}}
                """;
        assertEquals("ERR11108",
                validate(content, Map.of("Content-Type", "application/json"), "{}").getCode());
    }

    private static final String V1 = """
            "application/json; version=1":{"schema":{"required":["first"]}}
            """;
    private static final String V2 = """
            "Application/JSON; VERSION=2":{"schema":{"required":["second"]}}
            """;

    @Test
    void matchingVersionBeatsDeclarationOrderAndPlainJson() throws Exception {
        for (String content : List.of(V1 + "," + V2, V2 + "," + V1, JSON_AND_TEXT + "," + V1 + "," + V2)) {
            var headers = Map.of("content-type", "Application/JSON; charset=utf-8; version = \"2\"");
            assertNull(validate(content, headers, "{\"second\":1}"));
            assertEquals("ERR11004", validate(content, headers, "{\"first\":1}").getCode());
            assertNull(validate(content, Map.of("Content-Type", "application/json;version=1"), "{\"first\":1}"));
        }
    }

    @Test
    void mostSpecificMatchingParametersWinIncludingQuotedValues() throws Exception {
        String content = V2 + """
                ,"application/json;version=2;profile=\\"A;B\\"":{"schema":{"required":["profile"]}}
                """;
        var headers = Map.of("Content-Type", "application/json; profile=\"A;B\"; version=2");
        assertNull(validate(content, headers, "{\"profile\":true}"));
        assertEquals("ERR11004", validate(content, headers, "{\"second\":1}").getCode());
        assertNull(validate(content, Map.of("Content-Type", "application/json; version=2; profile=\"a;b\""),
                "{\"second\":1}"));
    }

    @Test
    void ambiguousOrUnsupportedVariantsDoNotSelectAnArbitraryVersion() throws Exception {
        String versions = V1 + "," + V2;
        assertEquals("ERR11108", validate(versions, Map.of(), "{}").getCode());
        var unknown = Map.of("Content-Type", "application/json; version=3");
        assertEquals("ERR11108", validate(versions, unknown, "{}").getCode());
        assertEquals("ERR11108", validate(V1, unknown, "{}").getCode());
        assertNull(validate(versions + "," + JSON_AND_TEXT, unknown, "{\"name\":\"cat\"}"));
        assertNull(validate(versions + ",\"application/*\":{\"schema\":{\"type\":\"integer\"}}", unknown, "3"));
    }

    @Test
    void versionParametersMustAgreeAcrossHeaderMaps() throws Exception {
        var v2 = Map.of("CONTENT-TYPE", List.of("application/json;version=2"));
        String content = V1 + "," + V2;
        assertNull(validate(content, null, v2, "{\"second\":2}"));
        assertNull(validate(content, Map.of("content-type", "APPLICATION/JSON;Version=\"2\""), v2, "{\"second\":2}"));
        assertEquals("ERR11108", validate(content, Map.of("Content-Type", "application/json;version=1"),
                v2, "{\"first\":1}").getCode());
        assertEquals("ERR11108", validate(content, null, Map.of("Content-Type",
                List.of("application/json;version=1", "application/json;version=2")), "{}").getCode());
        assertEquals("ERR11108", validate(content, Map.of("Content-Type",
                "application/json;version=1;VERSION=2"), "{}").getCode());
    }

    @Test
    void omittedUtf8CharsetDoesNotHideTheVersion() throws Exception {
        String content = JSON_AND_TEXT + "," + V2.replace("VERSION=2", "VERSION=2; charset=UTF-8");
        var headers = Map.of("Content-Type", "application/json;version=2");
        assertNull(validate(content, headers, "{\"second\":1}"));
        assertEquals("ERR11004", validate(content, headers, "{\"name\":\"cat\"}").getCode());
    }

    @Test
    void equallySpecificMatchesAreAmbiguous() throws Exception {
        String content = V2 + "," + V1.replace("version=1", "profile=orders");
        var headers = Map.of("Content-Type", "application/json;version=2;profile=orders");
        assertEquals("ERR11108", validate(content, headers, "{\"second\":1}").getCode());
    }

    @Test
    void nonJsonParametersDoNotChangeBodyHandling() throws Exception {
        String content = """
                "text/plain; version=1":{"schema":{"type":"string"}}
                """;
        assertNull(validate(content, Map.of("Content-Type", "text/plain; version=2"), "text"));
    }

    @Test
    void emptyParametersAreIgnoredBetweenAndAfterValues() throws Exception {
        for (String type : List.of("application/json;", "application/json; charset=utf-8;", "application/json; ;\t;")) {
            assertNull(validate(JSON_AND_TEXT, Map.of("Content-Type", type), "{\"name\":\"cat\"}"));
        }
        var headers = Map.of("Content-Type", "application/json;; version=2; ;");
        assertNull(validate(V1 + "," + V2.replace("VERSION=2", ";VERSION=2;"), headers, "{\"second\":1}"));
    }

    @Test
    void malformedParametersDoNotPreventUnambiguousValidation() throws Exception {
        for (String extra : List.of("utf-8", "profile=https://x/y", "x=1;x=2", "charset=utf-8;charset=utf8")) {
            var headers = Map.of("Content-Type", "application/json;" + extra);
            assertNull(validate(JSON_AND_TEXT, headers, "{\"name\":\"cat\"}"), extra);
            assertEquals("ERR11004", validate(JSON_AND_TEXT, headers, "{}").getCode(), extra);
            String content = JSON_AND_TEXT.replace("application/json", "application/json;" + extra);
            assertNull(validate(content, Map.of(), "{\"name\":\"cat\"}"), extra);
            var versioned = Map.of("Content-Type", "application/json;" + extra + ";version=2");
            assertNull(validate(V1 + "," + V2, versioned, "{\"second\":1}"), extra);
        }
        var duplicate = Map.of("Content-Type", "application/json;version=1;version=2");
        assertNull(validate(JSON_AND_TEXT, duplicate, "{\"name\":\"cat\"}"));
        assertEquals("ERR11108", validate(JSON_AND_TEXT + "," + V2, duplicate, "{}").getCode());
    }

    @Test
    void charsetOnlyBreaksTiesBetweenEquivalentVariants() throws Exception {
        String utf8 = V2.replace("VERSION=2", "VERSION=2;charset=utf-8");
        var headers = Map.of("Content-Type", "application/json;version=2;charset=utf8");
        assertNull(validate(utf8, headers, "{\"second\":1}"));
        assertNull(validate(V1 + "," + utf8, headers, Map.of("Content-Type",
                List.of("application/json;version=2;charset=other")), "{\"second\":1}"));
        String other = V1.replace("version=1", "version=2;charset=other");
        assertNull(validate(other + "," + utf8, Map.of("Content-Type",
                "application/json;version=2;charset=UTF-8"), "{\"second\":1}"));
        assertEquals("ERR11108", validate(V1 + "," + utf8, Map.of("Content-Type",
                "application/json;charset=utf-8"), "{}").getCode());
    }

    @Test
    void equivalentKeysPreferExactSpellingThenDeclarationOrder() throws Exception {
        String mixed = V1.replace("application/json; version=1", "Application/Json");
        String plain = V2.replace("Application/JSON; VERSION=2", "application/json");
        for (String keys : List.of(mixed + "," + plain, plain + "," + mixed)) {
            assertNull(validate(keys, Map.of(), "{\"second\":1}"));
            assertEquals("ERR11004", validate(keys, Map.of(), "{\"first\":1}").getCode());
        }
        assertNull(validate(mixed + "," + plain.replace("application/json", "APPLICATION/JSON"),
                Map.of(), "{\"first\":1}"));
    }

    @Test
    void equivalentVersionKeysPreferCanonicalMediaTypeSpelling() throws Exception {
        String content = V2.replace("VERSION=2", "version=1") + "," + V1;
        var headers = Map.of("Content-Type", "application/json;version=1");
        assertNull(validate(content, headers, "{\"first\":1}"));
        assertEquals("ERR11004", validate(content, headers, "{\"second\":1}").getCode());
    }

    @Test
    void partialMatchWithMoreSuppliedParametersWins() throws Exception {
        String first = V1.replace("version=1", "profile=other");
        String second = V2.replace("VERSION=2", "version=2; profile=orders");
        var headers = Map.of("Content-Type", "application/json; version=2");
        for (String keys : List.of(first + "," + second, second + "," + first)) {
            assertNull(validate(keys, headers, "{\"second\":1}"));
            assertEquals("ERR11004", validate(keys, headers, "{\"first\":1}").getCode());
        }
    }
}
