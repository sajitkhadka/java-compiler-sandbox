package me.sajit.javacompiler;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The web pod's side: hands the code to the runner pod, so no submitted code is ever compiled or run next to the site. */
@Service
@Profile("web")
public class RemoteRunner implements CodeRunner {
    private static final Logger log = LoggerFactory.getLogger(RemoteRunner.class);
    // Waiting for a compiler, compiling and running all have their own limits in the runner; this only catches a dead one.
    private static final Duration TIMEOUT = Duration.ofSeconds(40);
    // The runner is the less trusted side, so its answer is bounded too.
    private static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
    private static final Set<Integer> EXPECTED = Set.of(200, 400, 413, 422, 503);

    private final HttpClient http = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build();
    private final ObjectMapper json;
    private final String baseUrl;

    public RemoteRunner(ObjectMapper json, @Value("${sandbox.runner-url}") String baseUrl) {
        if (baseUrl.isBlank()) {
            throw new IllegalStateException("The web profile needs sandbox.runner-url");
        }
        this.json = json;
        this.baseUrl = baseUrl;
    }

    @Override
    public ResponseEntity<Map<String, Object>> compile(String javaCode, String inputStr, String stdin) {
        ResponseEntity<Map<String, Object>> refusal = CompilerService.refuse(javaCode, stdin);
        if (refusal != null) {
            return refusal;
        }
        Map<String, String> body = new HashMap<>();
        body.put("code", javaCode);
        body.put("input", inputStr);
        body.put("stdin", stdin);
        return post("/internal/compile", body);
    }

    @Override
    public ResponseEntity<Map<String, Object>> debug(String javaCode, String stdin, List<Integer> breakpoints) {
        ResponseEntity<Map<String, Object>> refusal = CompilerService.refuse(javaCode, stdin);
        return refusal != null ? refusal : post("/internal/debug", new DebugRequest(javaCode, stdin, breakpoints));
    }

    @Override
    public ResponseEntity<Map<String, Object>> check(String javaCode) {
        ResponseEntity<Map<String, Object>> refusal = CompilerService.refuse(javaCode, null);
        if (refusal != null) {
            return refusal;
        }
        Map<String, String> body = new HashMap<>();
        body.put("code", javaCode);
        return post("/internal/check", body);
    }

    private ResponseEntity<Map<String, Object>> post(String path, Object body) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(TIMEOUT)
                    .header(HttpHeaders.CONTENT_TYPE, "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = response.body()) {
                byte[] bytes = in.readNBytes(MAX_RESPONSE_BYTES + 1);
                if (!EXPECTED.contains(response.statusCode()) || bytes.length > MAX_RESPONSE_BYTES) {
                    throw new IOException("unexpected answer: status " + response.statusCode() + ", " + bytes.length + " bytes");
                }
                ResponseEntity.BodyBuilder result = ResponseEntity.status(response.statusCode());
                if (response.statusCode() == 503) {
                    result.header(HttpHeaders.RETRY_AFTER, "5");
                }
                return result.body(json.readValue(bytes, new TypeReference<Map<String, Object>>() {}));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return unavailable();
        } catch (IOException e) {
            log.warn("Runner call {} failed: {}", path, e.toString());
            return unavailable();
        }
    }

    private static ResponseEntity<Map<String, Object>> unavailable() {
        return ResponseEntity.status(503).header(HttpHeaders.RETRY_AFTER, "5").body(Map.of(
                "status", "error",
                "errors", List.of(Map.of("line", 0, "message", "The code runner is restarting. Please retry in a few seconds."))));
    }
}
