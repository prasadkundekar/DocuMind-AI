package com.documind.auth;

import com.documind.common.ProblemJsonWriter;
import com.documind.config.AuthProperties;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Enforces canonical path matching and origin checks on {@code /api/v1/auth/**}.
 *
 * <p>Policy for requests with neither {@code Origin} nor {@code Referer}: permitted so non-browser
 * CLI clients and automated tests continue working. Browsers always send {@code Origin} on
 * cross-origin state-changing requests (and {@code Origin: null} from sandboxed contexts), which
 * are rejected when not in {@code documind.auth.allowed-origins}. Cookie-authenticated endpoints
 * ({@code /refresh}, {@code /logout}) additionally enforce double-submit CSRF validation.
 */
public class OriginValidationFilter extends OncePerRequestFilter {
    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");
    private static final RequestMatcher AUTH_PATHS =
            PathPatternRequestMatcher.withDefaults().matcher("/api/v1/auth/**");

    private final Set<String> allowedOrigins;

    public OriginValidationFilter(AuthProperties authProperties) {
        this.allowedOrigins = authProperties.allowedOrigins().stream()
                .map(OriginValidationFilter::normalizeOrigin)
                .collect(Collectors.toUnmodifiableSet());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String rawUri = request.getRequestURI();
        String contextPath = request.getContextPath() == null ? "" : request.getContextPath();
        String appPath = (!contextPath.isEmpty() && rawUri != null && rawUri.startsWith(contextPath))
                ? rawUri.substring(contextPath.length())
                : rawUri;

        if (isAmbiguousAuthPath(appPath)) {
            ProblemJsonWriter.write(
                    response,
                    HttpServletResponse.SC_BAD_REQUEST,
                    "Invalid request",
                    "Non-canonical authentication path rejected.");
            return;
        }

        if (SAFE_METHODS.contains(request.getMethod()) || !AUTH_PATHS.matches(request)) {
            chain.doFilter(request, response);
            return;
        }

        String originHeader = request.getHeader("Origin");
        if (originHeader != null && !originHeader.isBlank()) {
            String normalized = normalizeOrigin(originHeader);
            if ("null".equalsIgnoreCase(originHeader.trim()) || normalized == null || !allowedOrigins.contains(normalized)) {
                ProblemJsonWriter.write(
                        response,
                        HttpServletResponse.SC_FORBIDDEN,
                        "Forbidden",
                        "Cross-origin request rejected.");
                return;
            }
            chain.doFilter(request, response);
            return;
        }

        String refererHeader = request.getHeader("Referer");
        if (refererHeader != null && !refererHeader.isBlank()) {
            String refererOrigin = extractOriginFromReferer(refererHeader);
            if (refererOrigin == null || !allowedOrigins.contains(refererOrigin)) {
                ProblemJsonWriter.write(
                        response,
                        HttpServletResponse.SC_FORBIDDEN,
                        "Forbidden",
                        "Cross-origin request rejected.");
                return;
            }
        }

        chain.doFilter(request, response);
    }

    /**
     * Rejects encoded characters, matrix parameters, duplicate slashes, dot segments, backslashes,
     * and trailing slashes on {@code /api/v1/auth} routes so filter matching and MVC routing cannot diverge.
     */
    private static boolean isAmbiguousAuthPath(String appPath) {
        if (appPath == null || !appPath.toLowerCase(Locale.ROOT).startsWith("/api/v1/auth")) {
            return false;
        }
        // Only canonical paths under /api/v1/auth/ are valid.
        if (appPath.contains("%")
                || appPath.contains(";")
                || appPath.contains("//")
                || appPath.contains("..")
                || appPath.contains("\\")) {
            return true;
        }
        // Reject trailing slash on auth endpoints (e.g. /api/v1/auth/refresh/).
        return appPath.endsWith("/");
    }

    private static String extractOriginFromReferer(String referer) {
        try {
            URI uri = URI.create(referer.trim());
            if (uri.getScheme() == null || uri.getHost() == null) {
                return null;
            }
            return formatOrigin(uri.getScheme(), uri.getHost(), uri.getPort());
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    static String normalizeOrigin(String origin) {
        if (origin == null || origin.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(origin.trim());
            if (uri.getScheme() == null || uri.getHost() == null) {
                return null;
            }
            return formatOrigin(uri.getScheme(), uri.getHost(), uri.getPort());
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static String formatOrigin(String scheme, String host, int port) {
        String s = scheme.toLowerCase(Locale.ROOT);
        String h = host.toLowerCase(Locale.ROOT);
        boolean defaultPort = (port == -1)
                || ("http".equals(s) && port == 80)
                || ("https".equals(s) && port == 443);
        return defaultPort ? s + "://" + h : s + "://" + h + ":" + port;
    }
}
