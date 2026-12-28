package com.networknt.aws.lambda;

import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;
import io.undertow.util.Methods;
import io.undertow.util.PathTemplateMatch;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class InvokerEventTest {
    @Test
    void joinsSplitCookiesWithoutCombiningOtherHeaders() {
        var exchange = new HttpServerExchange(null).setRequestMethod(Methods.GET).setRequestPath("/items");
        exchange.getRequestHeaders().add(Headers.COOKIE, "first=1").add(Headers.COOKIE, "session=a=b");
        exchange.getRequestHeaders().add(Headers.ACCEPT, "one").add(Headers.ACCEPT, "two");
        var event = LambdaFunctionHandler.createRequestEvent(exchange);
        assertEquals("first=1; session=a=b", event.getHeaders().get("Cookie"));
        assertEquals("one", event.getHeaders().get("Accept"));
    }

    @Test
    void retainsRepeatedQueryValuesAndTheOriginalSingleValue() {
        var exchange = new HttpServerExchange(null).setRequestMethod(Methods.GET).setRequestPath("/items");
        exchange.addQueryParam("ids", "1").addQueryParam("ids", "2").addQueryParam("q", "");
        var event = LambdaFunctionHandler.createRequestEvent(exchange);
        assertEquals("1", event.getQueryStringParameters().get("ids"));
        assertEquals(List.of("1", "2"), event.getMultiValueQueryStringParameters().get("ids"));
        assertEquals(List.of(""), event.getMultiValueQueryStringParameters().get("q"));
    }

    private HttpServerExchange routedItems(String... ids) {
        var exchange = new HttpServerExchange(null).setRequestMethod(Methods.GET).setRequestPath("/items/7");
        for (String id : ids) exchange.addQueryParam("id", id);
        // Handler.start records the match and appends each route value to both maps.
        exchange.putAttachment(PathTemplateMatch.ATTACHMENT_KEY,
                new PathTemplateMatch("/items/{id}", Map.of("id", "7")));
        return exchange.addQueryParam("id", "7").addPathParam("id", "7");
    }

    @Test
    void separatesPathAndQueryParametersWithTheSameName() {
        var exchange = routedItems("5");
        var event = LambdaFunctionHandler.createRequestEvent(exchange);
        assertEquals("7", event.getPathParameters().get("id"));
        assertEquals("5", event.getQueryStringParameters().get("id"));
        assertEquals(List.of("5"), event.getMultiValueQueryStringParameters().get("id"));
        assertEquals(List.of("5", "7"), List.copyOf(exchange.getQueryParameters().get("id")));
    }

    @Test
    void removesOnlyTheAppendedCopyEvenWhenAQueryValueEqualsThePathValue() {
        var event = LambdaFunctionHandler.createRequestEvent(routedItems("5", "7"));
        assertEquals(List.of("5", "7"), event.getMultiValueQueryStringParameters().get("id"));
    }

    @Test
    void pathVariableStaysInTheQueryMapWhenTheClientSendsNoQueryValue() {
        var event = LambdaFunctionHandler.createRequestEvent(routedItems());
        assertEquals("7", event.getPathParameters().get("id"));
        assertEquals("7", event.getQueryStringParameters().get("id"));
        assertEquals(List.of("7"), event.getMultiValueQueryStringParameters().get("id"));
    }

    @Test
    void unroutedExchangeKeepsGenuineRepeatsEvenWhenAPathValueMatches() {
        var exchange = new HttpServerExchange(null).setRequestMethod(Methods.GET).setRequestPath("/items/7");
        exchange.addQueryParam("id", "5").addQueryParam("id", "7").addPathParam("id", "7");
        var event = LambdaFunctionHandler.createRequestEvent(exchange);
        assertEquals(List.of("5", "7"), event.getMultiValueQueryStringParameters().get("id"));
    }
}
