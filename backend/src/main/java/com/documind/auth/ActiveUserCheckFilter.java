package com.documind.auth;

import com.documind.common.ProblemJsonWriter;
import com.documind.user.UserEntity;
import com.documind.user.UserRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Ensures disabled, locked, or deleted accounts cannot continue using existing JWTs,
 * and replaces token authorities with the user's current role from PostgreSQL.
 * Skips configured public endpoints so stale bearer tokens cannot block health checks,
 * CSRF bootstrap, or logout.
 */
public class ActiveUserCheckFilter extends OncePerRequestFilter {
    private final UserRepository users;
    private final RequestMatcher publicEndpoints;

    public ActiveUserCheckFilter(UserRepository users, RequestMatcher publicEndpoints) {
        this.users = users;
        this.publicEndpoints = publicEndpoints;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return publicEndpoints.matches(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication instanceof JwtAuthenticationToken jwtAuth) {
            UUID userId;
            try {
                userId = UUID.fromString(jwtAuth.getToken().getSubject());
            } catch (IllegalArgumentException | NullPointerException ex) {
                SecurityContextHolder.clearContext();
                ProblemJsonWriter.write(
                        response, HttpServletResponse.SC_UNAUTHORIZED, "Unauthorized", "Authentication required.");
                return;
            }

            UserEntity user = users.findById(userId).orElse(null);
            if (user == null) {
                SecurityContextHolder.clearContext();
                ProblemJsonWriter.write(
                        response, HttpServletResponse.SC_UNAUTHORIZED, "Unauthorized", "Authentication required.");
                return;
            }

            if (!user.isActive()) {
                SecurityContextHolder.clearContext();
                ProblemJsonWriter.write(
                        response,
                        HttpServletResponse.SC_FORBIDDEN,
                        "Account unavailable",
                        "Account is disabled or locked.",
                        ProblemJsonWriter.CODE_ACCOUNT_UNAVAILABLE);
                return;
            }

            var authorities = List.of(new SimpleGrantedAuthority("ROLE_" + user.getRole().name()));
            var refreshed = new JwtAuthenticationToken(jwtAuth.getToken(), authorities, jwtAuth.getName());
            SecurityContextHolder.getContext().setAuthentication(refreshed);
        }

        chain.doFilter(request, response);
    }
}
