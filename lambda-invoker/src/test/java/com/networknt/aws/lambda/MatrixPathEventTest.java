package com.networknt.aws.lambda;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.aws.lambda.validator.RequestValidator;
import com.networknt.aws.lambda.validator.SchemaValidator;
import com.networknt.config.JsonMapper;
import com.networknt.openapi.ApiNormalisedPath;
import com.networknt.openapi.OpenApiHelper;
import com.networknt.openapi.OpenApiOperation;
import com.networknt.openapi.ValidatorConfig;
import com.networknt.status.Status;
import com.networknt.utility.PathTemplateMatcher;
import io.undertow.Undertow;
import io.undertow.util.PathTemplateMatch;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MatrixPathEventTest {
    private static Undertow server;
    private static String base;
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    @BeforeAll
    static void start() {
        var routes = new PathTemplateMatcher<String>();
        routes.add("/pets/{petId}", "pets");
        routes.add("/wild/{petId}/*", "wild");
        routes.add("/slash/{petId}/", "slash");
        routes.add("/stores/{store}/pets/{petId}", "storePets");
        server = Undertow.builder().addHttpListener(0, "127.0.0.1").setIoThreads(1)
                .setHandler(exchange -> {
                    var match = routes.match(exchange.getRequestPath());
                    if (match != null) {
                        // Apply the complete match as Handler.start does, including empty values.
                        exchange.putAttachment(PathTemplateMatch.ATTACHMENT_KEY,
                                new PathTemplateMatch(match.getMatchedTemplate(), match.getParameters()));
                        match.getParameters().forEach((key, value) ->
                                exchange.addPathParam(key, value).addQueryParam(key, value));
                    }
                    var event = LambdaFunctionHandler.createRequestEvent(exchange);
                    exchange.getResponseSender().send(JsonMapper.objectMapper.writeValueAsString(event));
                }).build();
        server.start();
        var address = (InetSocketAddress) server.getListenerInfo().get(0).getAddress();
        base = "http://127.0.0.1:" + address.getPort();
    }

    @AfterAll
    static void stop() {
        server.stop();
    }

    private APIGatewayProxyRequestEvent request(String target) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(base + target)).GET().build();
        var response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return JsonMapper.fromJson(response.body(), APIGatewayProxyRequestEvent.class);
    }

    private Status validate(APIGatewayProxyRequestEvent event, boolean explode, String items) throws Exception {
        return validateSchema(event, explode,
                "{\"type\":\"array\",\"minItems\":2,\"maxItems\":2,\"items\":" + items + "}");
    }

    private Status validateSchema(APIGatewayProxyRequestEvent event, boolean explode, String schema) throws Exception {
        String route = event.getPath().startsWith("/default/") ? "/default/{petId}" : "/pets/{petId}";
        var helper = new OpenApiHelper("""
                {"openapi":"3.0.3","info":{"title":"Matrix","version":"1"},"paths":{"%s":{
                "get":{"parameters":[{"in":"path","name":"petId","required":true,"style":"matrix",
                "explode":%s,"schema":%s}],
                "responses":{"200":{"description":"OK"}}}}}}
                """.formatted(route, explode, schema));
        var actual = new ApiNormalisedPath(event.getPath(), "");
        var template = helper.findMatchingApiPath(actual).orElseThrow();
        var path = helper.openApi3.getPath(template.original());
        var op = new OpenApiOperation(template, path, "get", path.getOperation("get"));
        return new RequestValidator(new SchemaValidator(helper.openApi3), ValidatorConfig.load())
                .validateRequest(actual, event, op);
    }

    @Test
    void preservesCompactAndExplodedArraysThroughRouteMatching() throws Exception {
        for (boolean explode : new boolean[]{false, true}) {
            String first = ";petId=1" + (explode ? ";petId=" : ",");
            var event = request("/pets/" + first + "2?petId=7&petId=8");
            assertEquals(first + "2", event.getPathParameters().get("petId"));
            assertEquals("7", event.getQueryStringParameters().get("petId"));
            assertEquals(List.of("7", "8"), event.getMultiValueQueryStringParameters().get("petId"));
            String integer = "{\"type\":\"integer\"}";
            assertNull(validate(event, explode, integer));
            Status error = validate(request("/pets/" + first + "bad"), explode, integer);
            assertNotNull(error);
            assertEquals("ERR11004", error.getCode());
        }
    }

    @Test
    void escapedDelimitersStayInsideTheirItems() throws Exception {
        for (String separator : List.of(",", ";petId=")) {
            String matrix = ";petId=a%2Cb" + separator + "c%3Bd%2520+";
            var event = request("/pets/" + matrix);
            assertEquals(matrix, event.getPathParameters().get("petId"));
            assertNull(validate(event, !separator.equals(","), "{\"enum\":[\"a,b\",\"c;d%20+\"]}"));
        }
    }

    @Test
    void encodedCommaCannotSupplyASecondArrayItem() throws Exception {
        var event = request("/pets/;petId=1%2C2");
        assertEquals(";petId=1%2C2", event.getPathParameters().get("petId"));
        Status error = validate(event, false, "{\"type\":\"string\"}");
        assertNotNull(error);
        assertEquals("ERR11004", error.getCode());
    }

    @Test
    void separatesMatrixNamesAndKeepsOrdinaryRouteAndQueryValues() throws Exception {
        var event = request("/stores/New%20York/pets/;petId=2;tag=a,b;petId=1?store=east&petId=9");
        assertEquals("/stores/New York/pets/;petId=2;tag=a,b;petId=1", event.getPath());
        assertEquals("New York", event.getPathParameters().get("store"));
        assertEquals(";petId=2;petId=1", event.getPathParameters().get("petId"));
        assertEquals(";tag=a,b", event.getPathParameters().get("tag"));
        assertEquals(Map.of("store", "east", "petId", "9"), event.getQueryStringParameters());
        assertEquals(List.of("east"), event.getMultiValueQueryStringParameters().get("store"));
    }

    @Test
    void attachedMatrixFieldsDoNotReplaceAMatchedRouteValue() throws Exception {
        var event = request("/stores/7;store=8,9/pets/;petId=1,2?store=5");
        assertEquals("/stores/7/pets/;petId=1,2", event.getPath());
        assertEquals("7", event.getPathParameters().get("store"));
        assertEquals("5", event.getQueryStringParameters().get("store"));
        assertEquals(";petId=1,2", event.getPathParameters().get("petId"));
    }

    @Test
    void restoresOnlyMissingSegmentsAndIgnoresMatrixTextInTheQuery() throws Exception {
        var event = request("/pets/;petId=1,2/items/;tag=b;tag=a?x=3;petId=bad");
        assertEquals("/pets/;petId=1,2/items/;tag=b;tag=a", event.getPath());
        assertEquals(";petId=1,2", event.getPathParameters().get("petId"));
        assertEquals(";tag=b;tag=a", event.getPathParameters().get("tag"));
    }

    @Test
    void blankRouteValueDoesNotHideInvalidItemsEvenWithoutMinItems() throws Exception {
        var event = request("/pets/;petId=1,bad");
        assertEquals("", event.getQueryStringParameters().get("petId"));
        var error = validateSchema(event, false, """
                {"type":"array","items":{"type":"integer"}}
                """);
        assertNotNull(error);
        assertEquals("ERR11004", error.getCode());
        assertEquals(";petId=5", request("/pets/;petId=5").getPathParameters().get("petId"));
    }

    @Test
    void standaloneSlotIsIndependentOfSameNameInAnotherSegment() throws Exception {
        for (String prefix : List.of("/pets", "/default")) {
            var event = request(prefix + ";petId=bad/;petId=1;petId=2");
            assertEquals(";petId=1;petId=2", event.getPathParameters().get("petId"));
            assertNull(validate(event, true, "{\"type\":\"integer\"}"));
        }
        var event = request("/default/;petId=1,2/end;petId=bad");
        assertEquals(";petId=1,2", event.getPathParameters().get("petId"));
    }

    @Test
    void escapedMatrixNamesKeepEveryItem() throws Exception {
        for (String prefix : List.of("/default/", "/pets/")) {
            var event = request(prefix + ";pet%49d=1;petId=bad");
            assertEquals(";petId=1;petId=bad", event.getPathParameters().get("petId"));
            var error = validate(event, true, "{\"type\":\"integer\"}");
            assertNotNull(error);
            assertEquals("ERR11004", error.getCode());
        }
    }

    @Test
    void explodedObjectDecodesEscapesWithAndWithoutARouteMatch() throws Exception {
        String object = """
                {"type":"object","required":["n"],"properties":{"n":{"enum":["a;b%20"]}}}
                """;
        for (String prefix : List.of("/default/", "/pets/")) {
            assertNull(validateSchema(request(prefix + ";n=a%3Bb%2520"), true, object));
            assertNotNull(validateSchema(request(prefix + ";n=bad"), true, object));
        }
    }

    @Test
    void trailingSlashPreservesMatrixScalarsAndArrays() throws Exception {
        String integer = "{\"type\":\"integer\"}";
        var scalar = request("/pets/;petId=5/");
        assertEquals("", scalar.getQueryStringParameters().get("petId"));
        assertEquals(";petId=5", scalar.getPathParameters().get("petId"));
        assertNull(validateSchema(scalar, false, integer));
        for (boolean explode : new boolean[]{false, true}) {
            String first = ";petId=1" + (explode ? ";petId=" : ",");
            var pair = request("/pets/" + first + "2/");
            assertEquals(first + "2", pair.getPathParameters().get("petId"));
            assertNull(validate(pair, explode, integer));
            var error = validateSchema(request("/pets/" + first + "bad/"), explode, """
                    {"type":"array","items":{"type":"integer"}}
                    """);
            assertNotNull(error);
            assertEquals("ERR11004", error.getCode());
        }
    }

    @Test
    void wildcardTailDoesNotChangeTheMatchedMatrixSlot() throws Exception {
        var event = request("/wild/;petId=1,2/images/full;petId=9");
        assertEquals("", event.getQueryStringParameters().get("petId"));
        assertEquals(";petId=1,2", event.getPathParameters().get("petId"));
    }

    @Test
    void templateWithTrailingSlashRestoresMatrixSlot() throws Exception {
        var event = request("/slash/;petId=5");
        assertEquals("", event.getQueryStringParameters().get("petId"));
        assertEquals(";petId=5", event.getPathParameters().get("petId"));
    }
}
