package me.sajit.javacompiler;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class RemoteRunnerTest {

    /** What the web pod answers when the runner says {@code status} and {@code body}. */
    private static ResponseEntity<Map<String, Object>> answerFor(int status, String body) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/internal/check", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(status, body.length());
            exchange.getResponseBody().write(body.getBytes());
            exchange.close();
        });
        server.start();
        try {
            return new RemoteRunner(new ObjectMapper(), "http://127.0.0.1:" + server.getAddress().getPort()).check("class A {}");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void passesAnswersThrough() throws Exception {
        assertEquals(Map.of("problems", java.util.List.of()), answerFor(200, "{\"problems\":[]}").getBody());
        assertEquals(413, answerFor(413, "{}").getStatusCode().value());
        assertEquals("5", answerFor(503, "{}").getHeaders().getFirst("Retry-After"));
    }

    @Test
    void anythingUnexpectedBecomesARetryableError() throws Exception {
        for (ResponseEntity<Map<String, Object>> answer : java.util.List.of(
                answerFor(403, "{}"), answerFor(200, "not json"), answerFor(200, "\"" + "x".repeat(9 << 20) + "\""),
                new RemoteRunner(new ObjectMapper(), "http://127.0.0.1:1").check("class A {}"))) {
            assertEquals(503, answer.getStatusCode().value());
            assertEquals("5", answer.getHeaders().getFirst("Retry-After"));
        }
    }

    @Test
    void theRunnerRecognisesItsOwnAddresses() throws Exception {
        assertTrue(RunnerController.isLocal("127.0.0.1"));
        assertTrue(RunnerController.isLocal("127.9.9.9"));
        assertTrue(RunnerController.isLocal("0:0:0:0:0:0:0:1"));
        assertFalse(RunnerController.isLocal("192.0.2.1"));
    }
}
