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
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class GatewayPathReplayTest {
    private record Route(String name, String prefix, String key) {}

    private static final List<Route> ROUTES = List.of(
            new Route("named", "/pets/", "petId"),
            new Route("proxy", "/fallback/", "proxy"));

    private record Probe(String name, String wire, String schema) {}

    private static final String COMMA_SCHEMA = """
            {"type":"array","minItems":2,"maxItems":2,"items":{"enum":["a,b","c"]}}
            """;

    // The slash probe is capture-only because decoding it can change route matching.
    private static final List<Probe> PROBES = List.of(
            new Probe("mixed", "New%20York%2B%25+%2520", """
                    {"type":"string","enum":["New York+%+%20"]}
                    """),
            // A bare percent in the mixed case can make a second decode abort early.
            new Probe("literal", "A%2520B", """
                    {"type":"string","enum":["A%20B"]}
                    """),
            new Probe("comma", "a%2Cb,c", COMMA_SCHEMA),
            new Probe("lowercase", "a%2cb,c", COMMA_SCHEMA),
            new Probe("utf8", "caf%C3%A9", """
                    {"type":"string","enum":["café"]}
                    """));

    private record Capture(String version, String path, String requestContextPath,
                           Map<String, String> pathParameters) {}

    @TestFactory
    List<DynamicTest> syntheticEncodedControls() {
        return cases("synthetic", null);
    }

    @TestFactory
    @EnabledIfSystemProperty(named = "gateway.captureDir", matches = ".+")
    List<DynamicTest> replayGatewayCaptures() {
        Path dir = Path.of(System.getProperty("gateway.captureDir"));
        List<DynamicTest> tests = cases("rest", dir);
        tests.addAll(cases("http", dir));
        return tests;
    }

    private List<DynamicTest> cases(String api, Path dir) {
        List<DynamicTest> tests = new ArrayList<>();
        for (Route route : ROUTES) {
            for (Probe probe : PROBES) {
                String file = api + "-" + route.name() + "-" + probe.name() + ".json";
                for (boolean inherited : List.of(false, true)) {
                    String label = file + (inherited ? " inherited" : " operation");
                    tests.add(DynamicTest.dynamicTest(label, () -> {
                        Capture capture;
                        if (dir == null) {
                            String path = route.prefix() + probe.wire();
                            String value = route.key().equals("proxy") ? path.substring(1) : probe.wire();
                            capture = new Capture(null, path, path, Map.of(route.key(), value));
                        } else {
                            String json = Files.readString(dir.resolve(file));
                            capture = Config.getInstance().getMapper().readValue(json, Capture.class);
                            assertEquals("http".equals(api) ? "1.0" : null, capture.version(), label);
                        }
                        replay(probe, route, capture, inherited, label);
                    }));
                }
            }
        }
        return tests;
    }

    private void replay(Probe probe, Route route, Capture capture, boolean inherited, String label) throws Exception {
        String context = label + " " + capture;
        String path = capture.path();
        assertNotNull(path, context);
        assertTrue(path.startsWith(route.prefix()) && path.length() > route.prefix().length(), context);
        assertNotNull(capture.pathParameters(), context);
        assertEquals(java.util.Set.of(route.key()), capture.pathParameters().keySet(), context);
        assertFalse(capture.pathParameters().get(route.key()).isEmpty(), context);

        String template = route.prefix() + "{petId}";
        String parameter = """
                {"name":"petId","in":"path","required":true,"schema":%s}
                """.formatted(probe.schema());
        var api = (OpenApi3) new OpenApiParser().parse("""
                {"openapi":"3.0.3","info":{"title":"Path replay","version":"1"},
                 "paths":{"%s":{"parameters":[%s],"get":{"parameters":[%s],
                 "responses":{"200":{"description":"OK"}}}}}}
                """.formatted(template, inherited ? parameter : "", inherited ? "" : parameter),
                Path.of("replay.json").toUri().toURL(), false);
        var item = api.getPath(template);
        var operation = new OpenApiOperation(new ApiNormalisedPath(template, ""), item, "get", item.getOperation("get"));
        var validator = new RequestValidator(new SchemaValidator(api), ValidatorConfig.load());
        var event = new APIGatewayProxyRequestEvent().withHttpMethod("GET").withPath(path)
                .withRequestContext(new APIGatewayProxyRequestEvent.ProxyRequestContext().withPath(capture.requestContextPath()))
                .withPathParameters(capture.pathParameters());
        assertNull(validator.validateRequest(new ApiNormalisedPath(path, ""), event, operation), context);

        // A missing parameter declaration or a skipped validation must not pass this check.
        event.setPath(route.prefix() + "wrong");
        event.setPathParameters(Map.of(route.key(), route.key().equals("proxy") ? event.getPath().substring(1) : "wrong"));
        Status error = validator.validateRequest(new ApiNormalisedPath(event.getPath(), ""), event, operation);
        assertNotNull(error, context);
        assertEquals(SchemaValidator.VALIDATOR_SCHEMA, error.getCode(), context);
    }
}
