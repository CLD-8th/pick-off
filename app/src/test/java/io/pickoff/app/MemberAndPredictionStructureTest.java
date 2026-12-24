package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.pickoff.app.common.cache.CacheEpochProperties;
import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.id.PredictionId;
import io.pickoff.app.common.web.ApiExceptionHandler;
import io.pickoff.app.common.web.PageResponse;
import io.pickoff.app.identity.OidcProvider;
import io.pickoff.app.identity.VerifiedSubject;
import io.pickoff.app.identity.dto.CurrentMemberView;
import io.pickoff.app.identity.dto.MemberProfile;
import io.pickoff.app.identity.dto.NicknamePatchRequest;
import io.pickoff.app.identity.security.SessionSecurityErrors;
import io.pickoff.app.identity.security.SessionSecurityFilter;
import io.pickoff.app.identity.service.AuthService;
import io.pickoff.app.identity.service.MemberService;
import io.pickoff.app.match.MarketPrices.SelectionRule;
import io.pickoff.app.match.MarketPrices.Side;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.service.MatchGate;
import io.pickoff.app.prediction.SettlementCandidate;
import io.pickoff.app.prediction.dto.PlaceCommand;
import io.pickoff.app.prediction.dto.PlacePredictionRequest;
import io.pickoff.app.prediction.dto.PlaceResult;
import io.pickoff.app.prediction.dto.PredictionReceipt;
import io.pickoff.app.prediction.dto.PredictionReceiptDetail;
import io.pickoff.app.prediction.dto.PublicPredictionView;
import io.pickoff.app.prediction.repository.PredictionRepository;
import io.pickoff.app.prediction.service.PredictionService;
import io.pickoff.app.prediction.service.SettlementService;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.math.BigInteger;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.ResolvableType;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.json.JsonMapper;

class MemberAndPredictionStructureTest {
    private static AnnotationConfigApplicationContext context;
    private static final Map<String, Method> routes = new HashMap<>();

    @BeforeAll
    static void loadFeatureBeansAndMvcMappings() {
        context = new AnnotationConfigApplicationContext();
        context.registerBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new);
        context.registerBean(CacheEpochProperties.class, () -> new CacheEpochProperties("test-public", "test-auth"));
        context.registerBean(JdbcClient.class, () -> JdbcClient.create(new DriverManagerDataSource()));
        context.getBeanFactory().registerSingleton("sessionRedis", new StringRedisTemplate());
        context.registerBean(ClientRegistrationRepository.class, () -> provider -> {
            throw new AssertionError("구조 검증 중 공급자 등록 조회");
        });
        context.registerBean(JsonMapper.class, () -> JsonMapper.builder().build());
        // 운영 시 SecurityFilterChain이 소유하는 필터도 같은 생성자 의존성으로 조립한다.
        context.registerBean("publicOrigin", java.net.URI.class, () -> java.net.URI.create("https://pickoff.test"));
        context.registerBean(SessionSecurityFilter.class);
        context.scan("io.pickoff.app.common.web", "io.pickoff.app.match", "io.pickoff.app.points",
                "io.pickoff.app.identity", "io.pickoff.app.prediction");
        context.refresh();

        var controllers = context.getBeansWithAnnotation(RestController.class).values().toArray();
        var mvc = MockMvcBuilders.standaloneSetup(controllers)
                .setControllerAdvice(context.getBean(ApiExceptionHandler.class)).build();
        var mappings = mvc.getDispatcherServlet().getWebApplicationContext().getBean(RequestMappingHandlerMapping.class);
        mappings.getHandlerMethods().forEach((mapping, handler) -> {
            for (var verb : mapping.getMethodsCondition().getMethods()) {
                for (var path : mapping.getPatternValues()) {
                    assertNull(routes.put(verb + " " + path, handler.getMethod()));
                }
            }
        });
    }

    @AfterAll
    static void closeContext() {
        context.close();
    }

    @Test
    void featureConstructorsResolveWithOnlyLocalInfrastructureDoubles() {
        assertDependencies("authController", "authService");
        assertDependencies("memberController", "memberService");
        assertDependencies("memberService", "memberRepository", "walletService");
        assertDependencies("authService", "memberService", "oidcClient", "sessionRepository");
        assertDependencies("memberRepository", "jdbcClient");
        assertDependencies("oidcClient", "clientRegistrationRepository");
        assertDependencies("sessionRepository", "sessionRedis", "cacheEpochProperties");
        assertDependencies("sessionSecurityFilter", "sessionRepository", "sessionSecurityErrors", "publicOrigin");
        assertInstanceOf(AuthenticationEntryPoint.class, context.getBean(SessionSecurityErrors.class));
        assertInstanceOf(AccessDeniedHandler.class, context.getBean(SessionSecurityErrors.class));
        assertDependencies("predictionController", "predictionService", "simpleMeterRegistry");
        assertDependencies("predictionService", "matchGate", "walletService", "predictionRepository");
        assertDependencies("settlementService", "matchGate", "walletService", "predictionRepository");
        assertDependencies("predictionRepository", "jdbcClient");
    }

    private static void assertDependencies(String bean, String... expected) {
        assertEquals(Set.of(expected), Set.of(context.getBeanFactory().getDependenciesForBean(bean)), bean);
    }

    @Test
    void loginRoutesBindStateAndCookiesAndDeclareRedirectAndLogoutHeaders() {
        var start = routes.get("GET /api/v1/auth/{provider}/authorize");
        var callback = routes.get("GET /api/v1/auth/{provider}/callback");
        var logout = routes.get("POST /api/v1/auth/logout");
        assertCookie(start.getParameters()[1], "__Host-oauth");
        var args = callback.getParameters();
        assertQuery(args[1], "state", false);
        assertTrue(args[1].getAnnotation(io.swagger.v3.oas.annotations.Parameter.class).required());
        assertQuery(args[2], "code", false);
        assertQuery(args[3], "error", false);
        assertCookie(args[4], "__Host-oauth");
        assertCookie(args[5], "__Host-session");
        assertCookie(logout.getParameters()[0], "__Host-session");
        for (var headers : List.of(headers(start, "302"), headers(callback, "303"))) {
            assertEquals(Set.of(HttpHeaders.LOCATION, HttpHeaders.SET_COOKIE, HttpHeaders.CACHE_CONTROL), headers);
        }
        assertEquals(Set.of(HttpHeaders.SET_COOKIE, HttpHeaders.CACHE_CONTROL), headers(logout, "204"));
    }

    private static void assertCookie(Parameter parameter, String name) {
        var cookie = parameter.getAnnotation(CookieValue.class);
        assertEquals(name, cookie.name());
        assertFalse(cookie.required());
    }

    private static Set<String> headers(Method method, String status) {
        var response = Arrays.stream(method.getAnnotationsByType(ApiResponse.class))
                .filter(item -> status.equals(item.responseCode())).findFirst().orElseThrow();
        return Arrays.stream(response.headers()).map(Header::name).collect(Collectors.toSet());
    }

    @Test
    void protectedRoutesUseTheSessionOwnerAndDedicatedRequestAndResponseTypes() {
        var profile = routes.get("GET /api/v1/me");
        var patch = routes.get("PATCH /api/v1/me");
        var place = routes.get("PUT /api/v1/fixtures/{fixtureId}/prediction");
        var mine = routes.get("GET /api/v1/me/predictions");
        var receipt = routes.get("GET /api/v1/me/predictions/{predictionId}");
        for (var method : List.of(profile, patch, place, mine, receipt)) {
            var principal = method.getParameters()[0];
            assertEquals(SessionPrincipal.class, principal.getType());
            assertTrue(principal.isAnnotationPresent(AuthenticationPrincipal.class));
        }
        assertBody(patch.getParameters()[1], NicknamePatchRequest.class);
        assertBody(place.getParameters()[2], PlacePredictionRequest.class);
        assertEquals(CurrentMemberView.class, responseBody(profile).resolve());
        assertEquals(MemberProfile.class, responseBody(patch).resolve());
        assertEquals(PredictionReceipt.class, responseBody(place).resolve());
        assertEquals(PredictionReceiptDetail.class, responseBody(receipt).resolve());
        assertEquals(PageResponse.class, responseBody(mine).resolve());
        assertEquals(PredictionReceipt.class, responseBody(mine).getGeneric(0).resolve());
        assertEquals(Set.of(HttpHeaders.LOCATION, HttpHeaders.CACHE_CONTROL), headers(place, "201"));
        assertEquals(Set.of(HttpHeaders.CACHE_CONTROL), headers(place, "200"));
        assertPage(mine.getParameters()[1], mine.getParameters()[2]);
    }

    private static void assertBody(Parameter parameter, Class<?> type) {
        assertEquals(type, parameter.getType());
        assertTrue(parameter.isAnnotationPresent(Valid.class));
        assertTrue(parameter.isAnnotationPresent(RequestBody.class));
    }

    private static ResolvableType responseBody(Method method) {
        return ResolvableType.forMethodReturnType(method).getGeneric(0);
    }

    @Test
    void receiptDetailLookupRequiresBothOwnerAndPredictionId() throws Exception {
        var detail = PredictionRepository.class.getMethod("findReceiptDetail", MemberId.class, PredictionId.class);
        assertEquals(java.util.Optional.class, detail.getReturnType());
        assertEquals(PredictionReceiptDetail.class, ResolvableType.forMethodReturnType(detail).getGeneric(0).resolve());
        assertEquals(PredictionReceiptDetail.class,
                PredictionService.class.getMethod("getReceipt", MemberId.class, PredictionId.class).getReturnType());
        var route = routes.get("GET /api/v1/me/predictions/{predictionId}");
        assertTrue(route.getParameters()[0].isAnnotationPresent(AuthenticationPrincipal.class));
    }

    @Test
    void publicListAcceptsARoundAndCursorAndReturnsOnlyPublicViews() {
        var list = routes.get("GET /api/v1/fixtures/{fixtureId}/predictions");
        assertArrayEquals(new Class<?>[]{String.class, Long.class, String.class, int.class}, list.getParameterTypes());
        var args = list.getParameters();
        assertQuery(args[1], "roundNo", false);
        assertEquals(1, args[1].getAnnotation(Min.class).value());
        assertEquals(4_294_967_295L, args[1].getAnnotation(Max.class).value());
        assertPage(args[2], args[3]);
        assertEquals(PageResponse.class, list.getReturnType());
        assertEquals(PublicPredictionView.class, ResolvableType.forMethodReturnType(list).getGeneric(0).resolve());
    }

    private static void assertPage(Parameter cursor, Parameter limit) {
        assertQuery(cursor, "cursor", false);
        assertEquals("limit", limit.getAnnotation(RequestParam.class).name());
        assertEquals("20", limit.getAnnotation(RequestParam.class).defaultValue());
        assertEquals(1, limit.getAnnotation(Min.class).value());
        assertEquals(100, limit.getAnnotation(Max.class).value());
    }

    private static void assertQuery(Parameter parameter, String name, boolean required) {
        var query = parameter.getAnnotation(RequestParam.class);
        assertEquals(name, query.name());
        assertEquals(required, query.required());
    }

    @Test
    void registrationAdmissionAndSinglePayoutOwnTheWriteTransactions() throws Exception {
        var register = MemberService.class.getMethod("register", VerifiedSubject.class);
        var place = PredictionService.class.getMethod("place", MemberId.class, FixtureId.class, PlaceCommand.class);
        var settle = SettlementService.class.getMethod("settleOne", SettlementCandidate.class);
        for (var method : List.of(register, place, settle)) {
            var tx = method.getAnnotation(Transactional.class);
            assertNotNull(tx);
            assertEquals(Propagation.REQUIRED, tx.propagation());
            assertEquals(Isolation.READ_COMMITTED, tx.isolation());
            assertFalse(tx.readOnly());
        }
        assertEquals(PlaceResult.class, place.getReturnType());
        assertEquals(Instant.class, MatchGate.NewAdmission.Current.class.getMethod("checkedAt").getReturnType());
        assertEquals(PredictionId.class, PredictionRepository.class.getMethod("insertOpen", MemberId.class, RoundKey.class,
                SelectionRule.class, Side.class, BigInteger.class, Instant.class).getReturnType());
        var lookup = MemberService.class.getMethod("findBySubject", VerifiedSubject.class).getAnnotation(Transactional.class);
        assertEquals(Propagation.REQUIRES_NEW, lookup.propagation());
        assertTrue(lookup.readOnly());
        assertNull(AuthService.class.getAnnotation(Transactional.class));
        assertNull(AuthService.class.getMethod("callback", OidcProvider.class, String.class,
                String.class, String.class, String.class, String.class).getAnnotation(Transactional.class));
        var scan = SettlementService.class.getMethod("findCandidates", RoundKey.class, SettlementCandidate.Position.class, int.class);
        assertNull(SettlementService.class.getAnnotation(Transactional.class));
        assertNull(scan.getAnnotation(Transactional.class));
        assertEquals(100, scan.getParameters()[2].getAnnotation(Max.class).value());
        var publicRead = PredictionService.class.getMethod("listPublic", FixtureId.class, Long.class, String.class, int.class)
                .getAnnotation(Transactional.class);
        assertTrue(publicRead.readOnly());
        assertEquals(Isolation.REPEATABLE_READ, publicRead.isolation());
    }
}
