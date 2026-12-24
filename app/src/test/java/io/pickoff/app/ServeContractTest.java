package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zaxxer.hikari.HikariDataSource;
import io.pickoff.app.common.cache.CacheEpochProperties;
import io.pickoff.app.feed.FeedProperties;
import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.identity.security.SessionSecurityFilter;
import io.pickoff.app.match.dto.ManualFixtureRequests;
import io.pickoff.app.operations.controller.OperationsController;
import io.pickoff.app.operations.dto.BigMatchReservationRequest;
import io.pickoff.app.operations.dto.HoldCommandRequest;
import io.pickoff.app.operations.dto.IdentityDecisionRequest;
import io.pickoff.app.prediction.service.SettlementService;
import io.pickoff.app.runtime.command.MigrationCommand;
import io.pickoff.app.runtime.health.WriterProbeRepository;
import io.pickoff.app.runtime.worker.SettlementWorker;
import io.pickoff.app.runtime.worker.WorkerSchedule;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.servlet.Filter;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Method;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.zip.GZIPInputStream;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.endpoint.web.WebEndpointsSupplier;
import org.springframework.boot.actuate.endpoint.web.WebEndpointHttpMethod;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.tomcat.autoconfigure.TomcatServerProperties;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.json.JsonMapper;

@ActiveProfiles("contract")
@SpringBootTest(classes = PickoffApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ServeContractTest {
    @Autowired ConfigurableApplicationContext context;
    @Autowired @Qualifier("requestMappingHandlerMapping") RequestMappingHandlerMapping mappings;
    @Autowired ServletContext servletContext;
    @Autowired List<SecurityFilterChain> securityChains;
    @Value("${local.server.port}") int apiPort;
    @Value("${local.management.port}") int managementPort;

    private Map<String, Method> apiRoutes() {
        var routes = new HashMap<String, Method>();
        mappings.getHandlerMethods().forEach((mapping, handler) -> {
            for (var path : mapping.getPatternValues()) {
                if (path.startsWith("/api/v1/")) {
                    for (var verb : mapping.getMethodsCondition().getMethods()) {
                        assertNull(routes.put(verb + " " + path.substring("/api/v1".length()), handler.getMethod()));
                    }
                }
            }
        });
        return routes;
    }

    @Test
    void allBusinessRoutesAreMappedOnce() {
        var expected = BusinessEndpoint.ALL.stream().collect(Collectors.toMap(BusinessEndpoint::route, BusinessEndpoint::controller));
        var actual = apiRoutes().entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey, e -> e.getValue().getDeclaringClass()));
        assertEquals(expected, actual);
    }

    @Test
    void homeAndItsResourcesArePublicWhileOtherRoutesStayProtected() throws Exception {
        try (var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
            var home = get(http, apiPort, "/");
            assertEquals(200, home.statusCode());
            assertTrue(home.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
            assertTrue(home.body().contains("/assets/pickoff/home.js"));
            assertTrue(home.body().contains("/api/v1/auth/kakao/authorize"));
            assertTrue(home.body().contains("/api/v1/auth/google/authorize"));
            assertTrue(home.body().contains("id=\"fixture-from\""));
            assertTrue(home.body().contains("id=\"fixture-to\""));
            var stylesheet = get(http, apiPort, "/assets/pickoff/home.css");
            assertEquals(200, stylesheet.statusCode());
            assertTrue(stylesheet.headers().firstValue("Content-Type").orElse("").startsWith("text/css"));
            assertEquals(200, get(http, apiPort, "/assets/pickoff/home.js").statusCode());
            assertEquals(401, get(http, apiPort, "/api/v1/me").statusCode());
            assertEquals(403, get(http, apiPort, "/unpublished").statusCode());
        }
    }

    @Test
    void homeTextUsesGzipWhenAcceptedAndKeepsTheOriginalBytes() throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            for (String path : List.of("/", "/assets/pickoff/home.css", "/assets/pickoff/home.js")) {
                var uri = URI.create("http://127.0.0.1:" + apiPort + path);
                var plain = http.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofByteArray());
                var gzip = http.send(HttpRequest.newBuilder(uri).header(HttpHeaders.ACCEPT_ENCODING, "gzip").build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                assertEquals(200, plain.statusCode(), path);
                assertEquals(200, gzip.statusCode(), path);
                assertTrue(plain.headers().firstValue(HttpHeaders.CONTENT_ENCODING).isEmpty(), path);
                assertEquals("gzip", gzip.headers().firstValue(HttpHeaders.CONTENT_ENCODING).orElse(""), path);
                assertTrue(gzip.headers().allValues(HttpHeaders.VARY).stream()
                        .flatMap(value -> Arrays.stream(value.split(",")))
                        .anyMatch(value -> HttpHeaders.ACCEPT_ENCODING.equalsIgnoreCase(value.trim())), path);
                assertEquals(plain.headers().firstValue(HttpHeaders.CACHE_CONTROL),
                        gzip.headers().firstValue(HttpHeaders.CACHE_CONTROL), path);
                assertTrue(gzip.body().length < plain.body().length, path);
                try (var decoded = new GZIPInputStream(new ByteArrayInputStream(gzip.body()))) {
                    assertArrayEquals(plain.body(), decoded.readAllBytes(), path);
                }
            }
            for (String path : List.of("/assets/pickoff/stadium.webp", "/assets/pickoff/api.js")) {
                var uri = URI.create("http://127.0.0.1:" + apiPort + path);
                var response = http.send(HttpRequest.newBuilder(uri).header(HttpHeaders.ACCEPT_ENCODING, "gzip").build(),
                        HttpResponse.BodyHandlers.discarding());
                assertEquals(200, response.statusCode(), path);
                assertTrue(response.headers().firstValue(HttpHeaders.CONTENT_ENCODING).isEmpty(), path);
            }
        }
    }

    @Test
    void browserLoginFailuresRecoverAtHomeWhileJsonRetainsTheProblemContract() throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            var invalid = URI.create("http://127.0.0.1:" + apiPort + "/api/v1/auth/kakao/callback?state=expired-ui&error=access_denied");
            var browser = http.send(HttpRequest.newBuilder(invalid).header("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(303, browser.statusCode());
            assertEquals("/?login=expired", browser.headers().firstValue("Location").orElseThrow());
            assertEquals("no-store", browser.headers().firstValue("Cache-Control").orElseThrow());
            assertTrue(browser.headers().allValues("Set-Cookie").isEmpty());

            var json = http.send(HttpRequest.newBuilder(invalid).header("Accept", "application/problem+json,text/html;q=0.1")
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, json.statusCode());
            assertTrue(json.body().contains("OAUTH_STATE_INVALID"));

            var missing = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + apiPort + "/api/v1/auth/google/callback"))
                    .header("Accept", "text/html").build();
            var refused = http.send(missing, HttpResponse.BodyHandlers.ofString());
            assertEquals(303, refused.statusCode());
            assertEquals("/?login=failed", refused.headers().firstValue("Location").orElseThrow());

            var missingJson = http.send(HttpRequest.newBuilder(missing.uri()).header("Accept", "application/json")
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, missingJson.statusCode());
            assertEquals("application/problem+json", missingJson.headers().firstValue("Content-Type").orElseThrow());
            var mapper = JsonMapper.builder().build();
            var missingProblem = mapper.readTree(missingJson.body());
            assertEquals("INVALID_REQUEST", missingProblem.path("code").asString());
            assertEquals(missingJson.headers().firstValue("X-Request-Id").orElseThrow(),
                    missingProblem.path("requestId").asString());

            var unsupported = URI.create("http://127.0.0.1:" + apiPort + "/api/v1/auth/unsupported/authorize");
            var unsupportedJson = http.send(HttpRequest.newBuilder(unsupported).header("Accept", "application/json")
                    .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(404, unsupportedJson.statusCode());
            assertEquals("application/problem+json", unsupportedJson.headers().firstValue("Content-Type").orElseThrow());
            assertEquals("PROVIDER_NOT_FOUND", mapper.readTree(unsupportedJson.body()).path("code").asString());
        }
    }

    @Test
    void serveBindsTheDatabaseHttpAndShutdownBudgets() {
        var pool = context.getBean(HikariDataSource.class);
        assertEquals(16, pool.getMaximumPoolSize());
        assertEquals(2, pool.getMinimumIdle());
        assertEquals(500L, pool.getConnectionTimeout());
        assertEquals("SET SESSION innodb_lock_wait_timeout=1", pool.getConnectionInitSql());
        assertEquals(64, context.getBean(TomcatServerProperties.class).getThreads().getMax());
        assertEquals(Duration.ofSeconds(20), context.getBean(LifecycleProperties.class).getTimeoutPerShutdownPhase());
    }

    @Test
    void publicSessionAndSourceCachesUseTheSeparateConfiguredEpochs() {
        var epochs = context.getBean(CacheEpochProperties.class);
        assertEquals("test-public", epochs.publicEpoch());
        assertEquals("test-auth", epochs.authEpoch());
        assertEquals("test", context.getBean(FeedProperties.class).sourceEpoch());
    }

    @Test
    void publicLeaderboardIsWiredFromTheHttpHandlerToTheWriter() {
        assertDependencies("leaderboardController", "leaderboardService");
        assertDependencies("leaderboardService", "leaderboardRepository", "leaderboardCacheRepository");
        assertDependencies("leaderboardCacheRepository", "stringRedisTemplate");
        assertDependencies("leaderboardRepository", "jdbcClient");
    }

    @Test
    void anonymousPublicGetsPassTheRealSecurityFiltersWithoutASession() throws Exception {
        var security = context.getBean("springSecurityFilterChain", Filter.class);
        for (var path : List.of("/leaderboard", "/leagues", "/fixtures", "/fixtures/42", "/fixtures/42/predictions",
                "/auth/google/authorize", "/auth/kakao/callback")) {
            var request = MockMvcRequestBuilders.get("/api/v1" + path).buildRequest(servletContext);
            var response = new MockHttpServletResponse();
            security.doFilter(request, response, (req, res) -> ((HttpServletResponse) res).setStatus(204));
            assertEquals(204, response.getStatus(), path);
        }
    }

    @Test
    void memberRoutesAndOtherVerbsStillSelectTheSessionFilter() {
        for (var route : List.of("GET /me", "GET /ops/holds", "PUT /fixtures/42/prediction",
                "POST /ops/fixtures", "GET /ops/fixtures/42", "PUT /ops/fixtures/42/odds",
                "PUT /ops/fixtures/42/schedule", "PUT /ops/fixtures/42/result", "PUT /ops/fixtures/42/big-match",
                "POST /auth/logout", "POST /leaderboard")) {
            var parts = route.split(" ");
            var request = MockMvcRequestBuilders.request(HttpMethod.valueOf(parts[0]), "/api/v1" + parts[1])
                    .buildRequest(servletContext);
            var selected = securityChains.stream().filter(chain -> chain.matches(request)).findFirst().orElseThrow();
            assertTrue(selected.getFilters().stream().anyMatch(SessionSecurityFilter.class::isInstance), route);
        }
    }

    @Test
    void operatorRoutesDeclareTheSessionOwnerAndTheCorrectSuccessResponses() {
        var operations = apiRoutes().entrySet().stream().filter(e -> e.getKey().contains(" /ops/")).toList();
        var expected = BusinessEndpoint.ALL.stream().filter(endpoint -> endpoint.access() == BusinessEndpoint.Access.OPERATOR)
                .map(BusinessEndpoint::route).collect(Collectors.toSet());
        assertEquals(expected, operations.stream().map(Map.Entry::getKey).collect(Collectors.toSet()));
        var bodies = Map.of(
                "POST /ops/fixtures", ManualFixtureRequests.Registration.class,
                "PUT /ops/fixtures/{fixtureId}/odds", ManualFixtureRequests.Odds.class,
                "PUT /ops/fixtures/{fixtureId}/schedule", ManualFixtureRequests.Schedule.class,
                "PUT /ops/fixtures/{fixtureId}/result", ManualFixtureRequests.Result.class,
                "PUT /ops/fixtures/{fixtureId}/big-match", BigMatchReservationRequest.class,
                "PUT /ops/identity-reviews/{reviewId}/decision", IdentityDecisionRequest.class,
                "PUT /ops/holds/{reviewId}/recheck", HoldCommandRequest.class,
                "PUT /ops/holds/{reviewId}/refund", HoldCommandRequest.class);
        operations.forEach(entry -> {
            var route = entry.getKey();
            var method = entry.getValue();
            assertEquals(OperationsController.class, method.getDeclaringClass());
            var owner = method.getParameters()[0];
            assertEquals(SessionPrincipal.class, owner.getType());
            assertTrue(owner.isAnnotationPresent(AuthenticationPrincipal.class));
            var code = switch (route) {
                case "POST /ops/fixtures" -> "201";
                case "PUT /ops/holds/{reviewId}/recheck", "PUT /ops/fixtures/{fixtureId}/big-match" -> "202";
                default -> "200";
            };
            var response = Arrays.stream(method.getAnnotationsByType(ApiResponse.class))
                    .filter(item -> item.responseCode().equals(code)).findFirst().orElseThrow();
            assertTrue(Arrays.stream(response.headers()).map(Header::name).anyMatch(HttpHeaders.CACHE_CONTROL::equals));
            if (bodies.containsKey(route)) {
                var body = method.getParameters()[method.getParameterCount() - 1];
                assertEquals(bodies.get(route), body.getType());
                assertTrue(body.isAnnotationPresent(Valid.class));
                assertTrue(body.isAnnotationPresent(RequestBody.class));
                var requiredHeaders = Arrays.stream(method.getAnnotationsByType(io.swagger.v3.oas.annotations.Parameter.class))
                        .filter(parameter -> parameter.required()).map(parameter -> parameter.name()).collect(Collectors.toSet());
                assertEquals(Set.of("Origin", "X-CSRF-Token"), requiredHeaders);
            }
        });
    }

    @Test
    void apiAndWorkersShareTheirServicesAndOnlyServeComponentsAreLoaded() {
        assertDependencies("feedWorker", "feedService");
        assertDependencies("feedService", "statPalClient", "feedCacheRepository", "matchService");
        assertDependencies("settlementWorker", "settlementService");
        assertDependencies("operationsController", "operationsService");
        assertDependencies("operationsService", "operatorAccessRepository", "reviewQueryRepository", "matchService",
                "bigMatchReservationRepository");
        assertDependencies("matchService", "manualFixtureRepository", "matchRepository", "roundRepository");
        assertDependencies("writeReadyEndpoint", "writeReadyService");
        assertTrue(AopUtils.isAopProxy(context.getBean(SettlementService.class)));
        assertFalse(AopUtils.isAopProxy(context.getBean(SettlementWorker.class)));
        for (Class<?> type : List.of(MigrationCommand.class,
                WorkerSchedule.class, ScheduledAnnotationBeanPostProcessor.class, SessionSecurityFilter.class)) {
            assertEquals(0, context.getBeanNamesForType(type).length, type.getSimpleName());
        }
        long sidFilters = context.getBeansOfType(SecurityFilterChain.class).values().stream()
                .flatMap(chain -> chain.getFilters().stream()).filter(SessionSecurityFilter.class::isInstance).count();
        assertEquals(1, sidFilters);
    }

    private void assertDependencies(String bean, String... expected) {
        var actual = context.getBeanFactory().getDependenciesForBean(bean);
        assertTrue(Arrays.asList(actual).containsAll(List.of(expected)), bean + " " + Arrays.toString(actual));
    }

    @Test
    void bothLoginRegistrationsUseTheFixedOriginAndOnlyOpenid() {
        var clients = context.getBean(ClientRegistrationRepository.class);
        var google = clients.findByRegistrationId("google");
        var kakao = clients.findByRegistrationId("kakao");
        assertEquals(ClientAuthenticationMethod.CLIENT_SECRET_BASIC, google.getClientAuthenticationMethod());
        assertEquals(ClientAuthenticationMethod.CLIENT_SECRET_POST, kakao.getClientAuthenticationMethod());
        for (var client : List.of(google, kakao)) {
            assertEquals(Set.of("openid"), client.getScopes());
            assertEquals("https://app.example.test/api/v1/auth/" + client.getRegistrationId() + "/callback", client.getRedirectUri());
        }
    }

    @Test
    void actuatorRegistersOnlyTheExpectedEndpointRootsAndAnIndependentWriterTransaction() throws Exception {
        var endpoints = context.getBean(WebEndpointsSupplier.class).getEndpoints();
        var roots = endpoints.stream()
                .map(endpoint -> endpoint.getRootPath()).collect(Collectors.toSet());
        assertEquals(Set.of("health", "prometheus", "write-ready"), roots);
        for (var endpoint : endpoints) {
            if (!endpoint.getRootPath().equals("health")) {
                var verbs = endpoint.getOperations().stream().map(operation -> operation.getRequestPredicate().getHttpMethod())
                        .collect(Collectors.toSet());
                assertEquals(Set.of(WebEndpointHttpMethod.GET), verbs, endpoint.getRootPath());
            }
        }
        assertEquals(Propagation.REQUIRES_NEW, WriterProbeRepository.class.getMethod("commitSiteProbe", String.class)
                .getAnnotation(Transactional.class).propagation());
        assertNull(SettlementWorker.class.getAnnotation(Transactional.class));
    }

    @Test
    void memberDeadlineStartsBeforeSessionLookupAndLeavesPublicAndOidcRoutesIndependent() {
        for (String path : List.of("/api/v1/me", "/api/v1/ops/holds", "/api/v1/leaderboard", "/api/v1/auth/google/callback")) {
            var request = MockMvcRequestBuilders.get(path).buildRequest(servletContext);
            var filters = securityChains.stream().filter(chain -> chain.matches(request)).findFirst().orElseThrow()
                    .getFilters().stream().map(filter -> filter.getClass().getSimpleName()).toList();
            int budget = filters.indexOf("MemberRequestBudgetFilter");
            if (path.equals("/api/v1/me") || path.startsWith("/api/v1/ops")) {
                assertTrue(budget >= 0 && budget < filters.indexOf("SessionSecurityFilter"), path);
            } else {
                assertEquals(-1, budget, path);
            }
        }
    }

    @Test
    void apiPortReportsReadinessAndManagementChecksStayProtected() throws Exception {
        assertNotEquals(apiPort, managementPort);
        try (var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
            var live = get(http, managementPort, "/actuator/health/liveness");
            assertEquals(200, live.statusCode());
            assertEquals("UP", JsonMapper.builder().build().readTree(live.body()).get("status").asString());
            assertEquals(503, get(http, managementPort, "/actuator/health/readiness").statusCode());
            assertEquals(503, get(http, apiPort, "/readyz").statusCode());
            for (String path : List.of("/actuator/write-ready", "/actuator/prometheus")) {
                assertEquals(401, get(http, managementPort, path).statusCode(), path);
                assertEquals(403, get(http, apiPort, path).statusCode(), path);
            }
            assertEquals(403, get(http, apiPort, "/actuator/health/liveness").statusCode());
        }
    }

    private static HttpResponse<String> get(HttpClient http, int port, String path) throws Exception {
        var url = URI.create("http://127.0.0.1:" + port + path);
        var request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(3)).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
