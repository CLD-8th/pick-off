package io.pickoff.app.runtime.serve;

import io.pickoff.app.identity.repository.SessionRepository;
import io.pickoff.app.identity.security.SessionSecurityErrors;
import io.pickoff.app.identity.security.SessionSecurityFilter;
import org.springframework.boot.actuate.endpoint.web.WebServerNamespace;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;

@Configuration(proxyBeanMethods = false)
public class WebSecurityConfiguration {
    @Bean
    @Order(1)
    SecurityFilterChain managementSecurity(HttpSecurity http, InternalProbeAuthorization internal) {
        return http.securityMatchers(routes -> routes.requestMatchers(
                        EndpointRequest.toAnyEndpoint(), EndpointRequest.toAdditionalPaths(WebServerNamespace.SERVER, "health")))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(AbstractHttpConfigurer::disable)
                .exceptionHandling(errors -> errors.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)))
                .authorizeHttpRequests(access -> access
                        .requestMatchers(HttpMethod.GET, "/actuator/health/liveness", "/actuator/health/readiness", "/readyz").permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/write-ready", "/actuator/prometheus").access(internal)
                        .anyRequest().denyAll()).build();
    }

    @Bean
    @Order(2)
    SecurityFilterChain publicGetSecurity(HttpSecurity http) {
        return http.securityMatchers(routes -> routes.requestMatchers(HttpMethod.GET,
                        "/api/v1/leagues", "/api/v1/fixtures", "/api/v1/fixtures/*", "/api/v1/fixtures/*/predictions",
                        "/api/v1/teams/*/emblem", "/api/v1/leaderboard", "/api/v1/auth/*/authorize", "/api/v1/auth/*/callback")
                        .requestMatchers(HttpMethod.GET, "/", "/index.html", "/ops", "/my-predictions", "/leaderboard", "/assets/pickoff/**")
                        .requestMatchers(HttpMethod.HEAD, "/", "/index.html", "/ops", "/my-predictions", "/leaderboard", "/assets/pickoff/**"))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(access -> access.anyRequest().permitAll()).build();
    }

    @Bean
    @Order(3)
    SecurityFilterChain memberSecurity(HttpSecurity http, SessionRepository sessions, SessionSecurityErrors errors,
                                       OidcProperties oidc) {
        return http.securityMatcher("/api/v1/**")
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(AbstractHttpConfigurer::disable)
                .csrf(AbstractHttpConfigurer::disable) // 자체 SID 필터가 Origin·세션 CSRF를 본문 판독 전에 검사한다.
                .logout(AbstractHttpConfigurer::disable)
                .exceptionHandling(config -> config.authenticationEntryPoint(errors).accessDeniedHandler(errors))
                .addFilterBefore(new SessionSecurityFilter(sessions, errors, oidc.publicOrigin()), AnonymousAuthenticationFilter.class)
                .addFilterBefore(new MemberRequestBudgetFilter(), SessionSecurityFilter.class)
                .authorizeHttpRequests(access -> access
                        .requestMatchers(HttpMethod.POST, "/api/v1/auth/logout").permitAll()
                        .anyRequest().authenticated()).build();
    }

    @Bean
    @Order(4)
    SecurityFilterChain remainingPaths(HttpSecurity http) {
        return http.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(AbstractHttpConfigurer::disable)
                .authorizeHttpRequests(access -> access.anyRequest().denyAll()).build();
    }
}
