package me.sajit;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Set;

/**
 * Sends pages on the site's other addresses to jvmpad.com. The API is left alone: many HTTP clients do not follow a
 * redirect on POST. Browsers carry the URL fragment over, so old share links keep working.
 */
@Component
public class OldHostRedirectFilter extends OncePerRequestFilter {

    private static final String SITE = "https://jvmpad.com";
    private static final Set<String> OTHER_HOSTS = Set.of("www.jvmpad.com", "java-sandbox.sajitkhadka.com");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean page = Set.of("GET", "HEAD").contains(request.getMethod()) && !request.getRequestURI().startsWith("/api/");
        if (page && OTHER_HOSTS.contains(request.getServerName())) {
            String query = request.getQueryString();
            // 302 while the move is new, because browsers remember a 301 for good. Make it 301 once jvmpad.com has settled.
            response.setStatus(HttpServletResponse.SC_FOUND);
            response.setHeader("Location", SITE + request.getRequestURI() + (query == null ? "" : "?" + query));
            return;
        }
        chain.doFilter(request, response);
    }
}
