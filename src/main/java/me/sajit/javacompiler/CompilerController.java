package me.sajit.javacompiler;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import io.github.bucket4j.Refill;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.util.Map;
import java.util.function.Supplier;

@RestController
@Profile("!runner")
@RequestMapping("/api")
public class CompilerController {

    private final CodeRunner codeRunner;

    // Idle clients expire, so the map cannot grow without bound; the size cap is a backstop against floods of spoofed IPs.
    private final Cache<String, Bucket> buckets = newBucketCache();
    // The editor checks while typing; its own allowance keeps that from using up the runs.
    private final Cache<String, Bucket> checkBuckets = newBucketCache();

    private static final int REQUEST_LIMIT = 30;
    private static final int CHECK_LIMIT = 60;
    private static final Duration TIME_FRAME = Duration.ofSeconds(30);

    public CompilerController(CodeRunner codeRunner) {
        this.codeRunner = codeRunner;
    }

    @PostMapping("/compile")
    public ResponseEntity<Map<String, Object>> compileCode(@RequestBody Map<String, String> request,
                                                           @RequestHeader(value = "CF-Connecting-IP", required = false) String cfConnectingIp,
                                                           @RequestHeader(value = "X-Forwarded-For", required = false) String forwardedFor) {
        return rateLimited(buckets, REQUEST_LIMIT, clientIp(cfConnectingIp, forwardedFor),
                () -> codeRunner.compile(request.get("code"), request.get("input"), request.get("stdin")));
    }

    /** Counts as a run. */
    @PostMapping("/debug")
    public ResponseEntity<Map<String, Object>> debugCode(@RequestBody DebugRequest request,
                                                         @RequestHeader(value = "CF-Connecting-IP", required = false) String cfConnectingIp,
                                                         @RequestHeader(value = "X-Forwarded-For", required = false) String forwardedFor) {
        return rateLimited(buckets, REQUEST_LIMIT, clientIp(cfConnectingIp, forwardedFor),
                () -> codeRunner.debug(request.code(), request.stdin(), request.breakpoints()));
    }

    @PostMapping("/check")
    public ResponseEntity<Map<String, Object>> checkCode(@RequestBody Map<String, String> request,
                                                         @RequestHeader(value = "CF-Connecting-IP", required = false) String cfConnectingIp,
                                                         @RequestHeader(value = "X-Forwarded-For", required = false) String forwardedFor) {
        return rateLimited(checkBuckets, CHECK_LIMIT, clientIp(cfConnectingIp, forwardedFor),
                () -> codeRunner.check(request.get("code")));
    }

    private static ResponseEntity<Map<String, Object>> rateLimited(Cache<String, Bucket> buckets, int limit, String ipAddress,
                                                                   Supplier<ResponseEntity<Map<String, Object>>> action) {
        ConsumptionProbe probe = buckets.get(ipAddress, ip -> newBucket(limit)).tryConsumeAndReturnRemaining(1);
        if (!probe.isConsumed()) {
            long retryAfterSeconds = Math.max(1, (probe.getNanosToWaitForRefill() + 999_999_999L) / 1_000_000_000L);
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds))
                    .header("X-RateLimit-Limit", String.valueOf(limit))
                    .header("X-RateLimit-Remaining", "0")
                    .body(Map.of("error", "Too many requests. Please try again later."));
        }

        ResponseEntity<Map<String, Object>> result = action.get();
        return ResponseEntity.status(result.getStatusCode())
                .headers(result.getHeaders())
                .header("X-RateLimit-Limit", String.valueOf(limit))
                .header("X-RateLimit-Remaining", String.valueOf(probe.getRemainingTokens()))
                .body(result.getBody());
    }

    // Behind a Cloudflare Tunnel the real client is in CF-Connecting-IP (set by Cloudflare's edge).
    // X-Forwarded-For is the fallback for local runs; only its first entry is the client.
    static String clientIp(String cfConnectingIp, String forwardedFor) {
        if (cfConnectingIp != null && !cfConnectingIp.isBlank()) {
            return cfConnectingIp.trim();
        }
        if (forwardedFor != null && !forwardedFor.isBlank()) {
            return forwardedFor.split(",")[0].trim();
        }
        return "UNKNOWN";
    }

    private static Cache<String, Bucket> newBucketCache() {
        return Caffeine.newBuilder()
                .expireAfterAccess(Duration.ofMinutes(10))
                .maximumSize(100_000)
                .build();
    }

    private static Bucket newBucket(int limit) {
        return Bucket.builder()
                .addLimit(Bandwidth.classic(limit, Refill.greedy(limit, TIME_FRAME)))
                .build();
    }
}
