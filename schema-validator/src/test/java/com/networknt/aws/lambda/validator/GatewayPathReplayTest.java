package com.networknt.aws.lambda.validator;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.config.Config;
import com.networknt.oas.OpenApiParser;
import com.networknt.oas.model.OpenApi3;
import com.networknt.openapi.ApiNormalisedPath;
import com.networknt.openapi.OpenApiOperation;
import com.networknt.openapi.ValidatorConfig;
import com.networknt.status.Status;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class GatewayPathReplayTest {
    private static final String ROUTE = "/pets/{petId}";

    private record Probe(String name, String wire, String schema) {}

    private static final List<Probe> PROBES = List.of(
            new Probe("mixed", "New%20York%2B%25+%2520", """
                    {"type":"string","enum":["New York+%+%20"]}
                    """),
            // A bare percent in the mixed case can make a second decode abort early.
            new Probe("literal", "A%2520B", """
                    {"type":"string","enum":["A%20B"]}
                    """),
            new Probe("comma", "a%2Cb,c", """
                    {"type":"array","minItems":2,"maxItems":2,"items":{"enum":["a,b","c"]}}
                    """));

    @Test
    void syntheticEncodedControls() throws Exception {
        for (Probe probe : PROBES) {
            replay(probe, "/pets/" + probe.wire(), probe.wire());
        }
    }

    private record Capture(String version, String path, Map<String, String> pathParameters) {}

    @TestFactory
    @EnabledIfSystemProperty(named = "gateway.captureDir", matches = ".+")
    List<DynamicTest> replayGatewayCaptures() {
        Path dir = Path.of(System.getProperty("gateway.captureDir"));
        List<DynamicTest> tests = new ArrayList<>();
        for (String api : List.of("rest", "http")) {
            for (Probe probe : PROBES) {
                String file = api + "-" + probe.name() + ".json";
                tests.add(DynamicTest.dynamicTest(file, () -> {
                    String json = Files.readString(dir.resolve(file));
                    Capture capture = Config.getInstance().getMapper().readValue(json, Capture.class);
                    assertEquals("http".equals(api) ? "1.0" : null, capture.version());
                    assertNotNull(capture.path());
                    assertTrue(capture.path().startsWith("/pets/") && capture.path().length() > 6);
                    assertNotNull(capture.pathParameters());
                    String named = capture.pathParameters().get("petId");
                    assertNotNull(named);
                    assertFalse(named.isEmpty());
                    replay(probe, capture.path(), named);
                }));
            }
        }
        return tests;
    }

    private void replay(Probe probe, String path, String named) throws Exception {
        String parameter = """
                {"name":"petId","in":"path","required":true,"schema":%s}
                """.formatted(probe.schema());
        for (boolean inherited : List.of(false, true)) {
            var api = (OpenApi3) new OpenApiParser().parse("""
                    {"openapi":"3.0.3","info":{"title":"Path replay","version":"1"},
                     "paths":{"/pets/{petId}":{"parameters":[%s],"get":{"parameters":[%s],
                     "responses":{"200":{"description":"OK"}}}}}}
                    """.formatted(inherited ? parameter : "", inherited ? "" : parameter),
                    Path.of("replay.json").toUri().toURL(), false);
            var item = api.getPath(ROUTE);
            var operation = new OpenApiOperation(new ApiNormalisedPath(ROUTE, ""), item, "get", item.getOperation("get"));
            var validator = new RequestValidator(new SchemaValidator(api), ValidatorConfig.load());
            for (boolean fallback : List.of(false, true)) {
                var event = new APIGatewayProxyRequestEvent().withHttpMethod("GET").withPath(path)
                        .withRequestContext(new APIGatewayProxyRequestEvent.ProxyRequestContext())
                        .withPathParameters(fallback ? Map.of("proxy", path.substring(1)) : Map.of("petId", named));
                String context = probe.name() + " inherited=" + inherited + " fallback=" + fallback;
                assertNull(validator.validateRequest(new ApiNormalisedPath(path, ""), event, operation), context);
                // A missing parameter declaration or a skipped validation must not pass this check.
                event.setPath("/pets/wrong");
                if (!fallback) event.setPathParameters(Map.of("petId", "wrong"));
                Status error = validator.validateRequest(new ApiNormalisedPath(event.getPath(), ""), event, operation);
                assertNotNull(error, context);
                assertEquals(SchemaValidator.VALIDATOR_SCHEMA, error.getCode(), context);
            }
        }
    }
}
