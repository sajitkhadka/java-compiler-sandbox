package me.sajit.javacompiler;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Map;

/** What the web pod calls. Rate limiting is the web pod's job; the NetworkPolicy lets nobody else in. */
@RestController
@Profile("runner")
@RequestMapping("/internal")
public class RunnerController {

    private final CodeRunner runner;

    public RunnerController(CodeRunner runner) {
        this.runner = runner;
    }

    @PostMapping("/compile")
    public ResponseEntity<Map<String, Object>> compile(@RequestBody Map<String, String> request) {
        return runner.compile(request.get("code"), request.get("input"), request.get("stdin"));
    }

    @PostMapping("/debug")
    public ResponseEntity<Map<String, Object>> debug(@RequestBody DebugRequest request) {
        return runner.debug(request.code(), request.stdin(), request.breakpoints());
    }

    @PostMapping("/check")
    public ResponseEntity<Map<String, Object>> check(@RequestBody Map<String, String> request) {
        return runner.check(request.get("code"));
    }

    /**
     * Submitted programs share the runner's network namespace, so they can open its port. Without this a program could
     * submit its own successor for ever, past the time limit and the rate limit.
     * Relies on server.forward-headers-strategy=none (application-runner.properties): otherwise a header picks the address.
     */
    @Component
    @Profile("runner")
    @Order(Ordered.HIGHEST_PRECEDENCE)
    static class RefuseLocalCallers extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            if (isLocal(request.getRemoteAddr())) {
                response.sendError(HttpServletResponse.SC_FORBIDDEN);
                return;
            }
            chain.doFilter(request, response);
        }
    }

    static boolean isLocal(String address) throws IOException {
        InetAddress remote = InetAddress.getByName(address);
        return remote.isLoopbackAddress() || remote.isAnyLocalAddress() || NetworkInterface.getByInetAddress(remote) != null;
    }
}
