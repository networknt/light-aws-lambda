package com.networknt.aws.lambda;

import io.undertow.server.HttpServerExchange;
import io.undertow.util.Headers;
import io.undertow.util.Methods;
import org.junit.jupiter.api.Test;

import java.util.List;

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
}
