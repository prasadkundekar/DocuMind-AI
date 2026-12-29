package com.documind.config;

import com.documind.auth.ActiveUserCheckFilter;
import com.documind.auth.CsrfCookieFilter;
import com.documind.auth.OriginValidationFilter;
import com.documind.common.ProblemJsonWriter;
import com.documind.user.UserRepository;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CookieCsrfTokenRepository;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler;
import org.springframework.security.web.firewall.RequestRejectedHandler;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.OrRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
public class SecurityConfig {
    private static final PathPatternRequestMatcher.Builder PATH = PathPatternRequestMatcher.withDefaults();

    private static final RequestMatcher COOKIE_AUTH_MUTATIONS = new OrRequestMatcher(
            PATH.matcher(HttpMethod.POST, "/api/v1/auth/refresh"),
            PATH.matcher(HttpMethod.POST, "/api/v1/auth/logout"));

    private static final RequestMatcher PUBLIC_ENDPOINTS = new OrRequestMatcher(
            PATH.matcher(HttpMethod.GET, "/actuator/health/liveness"),
            PATH.matcher(HttpMethod.GET, "/actuator/health/readiness"),
            PATH.matcher(HttpMethod.GET, "/api/v1/system/status"),
            PATH.matcher(HttpMethod.GET, "/api/v1/auth/csrf"),
            PATH.matcher(HttpMethod.POST, "/api/v1/auth/register"),
            PATH.matcher(HttpMethod.POST, "/api/v1/auth/login"),
            PATH.matcher(HttpMethod.POST, "/api/v1/auth/refresh"),
            PATH.matcher(HttpMethod.POST, "/api/v1/auth/logout"));

    @Bean
    SecurityFilterChain securityFilterChain(
            HttpSecurity http,
            JwtDecoder jwtDecoder,
            AuthProperties authProperties,
            UserRepository userRepository) throws Exception {
        CookieCsrfTokenRepository csrfRepository = CookieCsrfTokenRepository.withHttpOnlyFalse();
        csrfRepository.setCookieCustomizer(cookie -> cookie
                .path("/")
                .sameSite(authProperties.cookie().sameSite())
                .secure(authProperties.cookie().secure()));

        CsrfTokenRequestAttributeHandler csrfHandler = new CsrfTokenRequestAttributeHandler();
        csrfHandler.setCsrfRequestAttributeName(null);

        OriginValidationFilter originFilter = new OriginValidationFilter(authProperties);
        ActiveUserCheckFilter activeUserFilter = new ActiveUserCheckFilter(userRepository, PUBLIC_ENDPOINTS);
        CsrfCookieFilter csrfCookieFilter = new CsrfCookieFilter();

        http
                .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .httpBasic(basic -> basic.disable())
                .formLogin(form -> form.disable())
                .logout(logout -> logout.disable())
                .csrf(csrf -> csrf
                        .csrfTokenRepository(csrfRepository)
                        .csrfTokenRequestHandler(csrfHandler)
                        .requireCsrfProtectionMatcher(COOKIE_AUTH_MUTATIONS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(PUBLIC_ENDPOINTS).permitAll()
                        .anyRequest().authenticated())
                .oauth2ResourceServer(oauth2 -> oauth2
                        .jwt(jwt -> jwt
                                .decoder(jwtDecoder)
                                .jwtAuthenticationConverter(jwtAuthenticationConverter()))
                        .authenticationEntryPoint((req, res, ex) -> ProblemJsonWriter.write(
                                res, HttpServletResponse.SC_UNAUTHORIZED, "Unauthorized", "Authentication required."))
                        .accessDeniedHandler((req, res, ex) -> ProblemJsonWriter.write(
                                res,
                                HttpServletResponse.SC_FORBIDDEN,
                                "Forbidden",
                                "You do not have permission to access this resource.")))
                .exceptionHandling(eh -> eh
                        .authenticationEntryPoint((req, res, ex) -> ProblemJsonWriter.write(
                                res, HttpServletResponse.SC_UNAUTHORIZED, "Unauthorized", "Authentication required."))
                        .accessDeniedHandler((req, res, ex) -> ProblemJsonWriter.write(
                                res,
                                HttpServletResponse.SC_FORBIDDEN,
                                "Forbidden",
                                "You do not have permission to access this resource.")))
                .addFilterBefore(originFilter, CsrfFilter.class)
                .addFilterAfter(csrfCookieFilter, CsrfFilter.class)
                .addFilterAfter(activeUserFilter, BearerTokenAuthenticationFilter.class);

        return http.build();
    }

    /** Ensures firewall rejections (e.g. encoded slashes, matrix params) return consistent problem+json. */
    @Bean
    RequestRejectedHandler requestRejectedHandler() {
        return (req, res, ex) -> ProblemJsonWriter.write(
                res, HttpServletResponse.SC_BAD_REQUEST, "Invalid request", "Non-canonical request path rejected.");
    }

    /**
     * Grants no roles from JWT claims alone. Authoritative {@code ROLE_*} authorities are always
     * loaded from PostgreSQL inside {@link ActiveUserCheckFilter} after verifying the account is ACTIVE.
     */
    private static JwtAuthenticationConverter jwtAuthenticationConverter() {
        JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
        converter.setJwtGrantedAuthoritiesConverter(jwt -> List.of());
        return converter;
    }
}
