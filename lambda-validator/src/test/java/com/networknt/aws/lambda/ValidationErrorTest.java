package com.networknt.aws.lambda;

import com.amazonaws.services.lambda.runtime.events.APIGatewayProxyRequestEvent;
import com.networknt.config.Config;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ValidationErrorTest {
    private final LambdaSchemaValidator validator = new LambdaSchemaValidator();

    private APIGatewayProxyRequestEvent get(String path) {
        return new APIGatewayProxyRequestEvent().withPath(path).withHttpMethod("GET");
    }

    @Test
    void unknownPathReturnsJson404WithEscapedDescription() throws Exception {
        String path = "/unknown/\"quoted\"\\path";
        var response = validator.validateRequest(get(path));
        assertEquals(404, response.getStatusCode());
        assertEquals("application/json", response.getHeaders().get("Content-Type"));
        var body = Config.getInstance().getMapper().readTree(response.getBody());
        assertEquals(404, body.path("statusCode").asInt());
        assertEquals("ERR10007", body.path("code").asText());
        assertTrue(body.path("description").asText().contains(path));
    }

    @Test
    void knownPathStillValidatesAndReturnsJsonErrors() throws Exception {
        assertNull(validator.validateRequest(get("/pets")));
        var response = validator.validateRequest(get("/pets").withQueryStringParameters(Map.of("limit", "wrong")));
        assertEquals(400, response.getStatusCode());
        var body = Config.getInstance().getMapper().readTree(response.getBody());
        assertEquals(400, body.path("statusCode").asInt());
        assertEquals("ERR11004", body.path("code").asText());
        assertFalse(body.path("description").asText().isEmpty());
    }

    @Test
    void skipPrefixesMatchWholeSegmentsOnly() {
        var config = LambdaSchemaValidator.config;
        var saved = config.getSkipPathPrefixes();
        try {
            config.setSkipPathPrefixes(List.of("/health", "/ready/", "", "/pet"));
            assertNull(validator.validateRequest(get("/health")));
            assertNull(validator.validateRequest(get("/health/live")));
            assertNull(validator.validateRequest(get("/ready/live")));
            assertNotNull(validator.validateRequest(get("/pets").withQueryStringParameters(Map.of("limit", "bad"))));
            assertEquals(404, validator.validateRequest(get("/healthrecords")).getStatusCode());
        } finally {
            config.setSkipPathPrefixes(saved);
        }
    }

    @Test
    void callersCanAddCorsHeadersToValidationErrors() {
        var response = validator.validateRequest(get("/pets").withQueryStringParameters(Map.of("limit", "bad")));
        assertEquals(400, response.getStatusCode());
        response.getHeaders().put("Access-Control-Allow-Origin", "https://example.org");
        assertEquals("https://example.org", response.getHeaders().get("Access-Control-Allow-Origin"));
        assertEquals("application/json", response.getHeaders().get("Content-Type"));
    }
}
