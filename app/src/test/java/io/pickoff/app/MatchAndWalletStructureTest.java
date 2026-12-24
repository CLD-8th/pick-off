package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.pickoff.app.common.cache.CacheEpochProperties;
import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.common.web.ApiExceptionHandler;
import io.pickoff.app.common.web.PageResponse;
import io.pickoff.app.match.controller.LeagueController;
import io.pickoff.app.match.controller.MatchController;
import io.pickoff.app.match.dto.FixtureDetail;
import io.pickoff.app.match.dto.FixtureSummary;
import io.pickoff.app.match.dto.LeagueList;
import io.pickoff.app.match.service.MatchGate;
import io.pickoff.app.match.service.MatchService;
import io.pickoff.app.points.controller.WalletController;
import io.pickoff.app.points.dto.LedgerEntryView;
import io.pickoff.app.points.dto.WalletView;
import io.pickoff.app.points.service.WalletService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.ResolvableType;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.ObjectUtils;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

class MatchAndWalletStructureTest {
    private static AnnotationConfigApplicationContext context;
    private static final Map<String, Method> handlers = new HashMap<>();

    @BeforeAll
    static void registerControllersWithoutStartingExternalServices() {
        context = new AnnotationConfigApplicationContext();
        context.registerBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new);
        context.registerBean(CacheEpochProperties.class, () -> new CacheEpochProperties("test-public", "test-auth"));
        context.registerBean(JdbcClient.class, () -> JdbcClient.create(new DriverManagerDataSource()));
        context.getBeanFactory().registerSingleton("publicRedis", new StringRedisTemplate());
        context.scan("io.pickoff.app.common.web", "io.pickoff.app.match", "io.pickoff.app.points");
        context.refresh();

        var mvc = MockMvcBuilders.standaloneSetup(context.getBean(MatchController.class),
                        context.getBean(LeagueController.class), context.getBean(WalletController.class))
                .setControllerAdvice(context.getBean(ApiExceptionHandler.class))
                .build();
        var mappings = mvc.getDispatcherServlet().getWebApplicationContext().getBean(RequestMappingHandlerMapping.class);
        mappings.getHandlerMethods().forEach((mapping, handler) -> {
            assertEquals(1, mapping.getMethodsCondition().getMethods().size());
            var verb = mapping.getMethodsCondition().getMethods().iterator().next();
            for (String path : mapping.getPatternValues()) {
                assertNull(handlers.put(verb + " " + path, handler.getMethod()));
            }
        });
    }

    @AfterAll
    static void closeContext() {
        context.close();
    }

    @Test
    void collaboratorsAreResolvedByTheSpringContainer() {
        assertDependencies("matchController", "matchService");
        assertDependencies("leagueController", "matchService");
        assertDependencies("walletController", "walletService");
        assertDependencies("matchService", "matchRepository", "matchCacheRepository", "roundRepository",
                "fixtureReviewRepository", "matchGate", "manualFixtureRepository", ObjectUtils.identityToString(context));
        assertDependencies("matchCacheRepository", "publicRedis", "cacheEpochProperties", "simpleMeterRegistry");
        assertDependencies("matchGate", "matchRepository", "roundRepository");
        assertDependencies("walletService", "walletRepository");
        for (String name : List.of("matchRepository", "roundRepository", "fixtureReviewRepository",
                "manualFixtureRepository", "walletRepository")) {
            assertDependencies(name, "jdbcClient");
        }
    }

    private static void assertDependencies(String bean, String... expected) {
        assertEquals(Set.of(expected), Set.of(context.getBeanFactory().getDependenciesForBean(bean)), bean);
    }

    @Test
    void fixtureRoutesDeclareTheirFiltersAndResponseTypes() {
        Method list = handlers.get("GET /api/v1/fixtures");
        assertArrayEquals(new Class<?>[]{LocalDate.class, LocalDate.class, LocalDate.class,
                String.class, String.class, int.class}, list.getParameterTypes());
        var params = list.getParameters();
        assertQuery(params[0], "date", false);
        assertQuery(params[1], "fromDate", false);
        assertQuery(params[2], "toDate", false);
        assertQuery(params[3], "leagueId", false);
        assertQuery(params[4], "cursor", false);
        assertLimit(params[5]);
        var page = ResolvableType.forMethodReturnType(list);
        assertEquals(PageResponse.class, page.resolve());
        assertEquals(FixtureSummary.class, page.getGeneric(0).resolve());

        Method detail = handlers.get("GET /api/v1/fixtures/{fixtureId}");
        assertEquals("fixtureId", detail.getParameters()[0].getAnnotation(PathVariable.class).name());
        assertEquals(String.class, detail.getParameterTypes()[0]);
        assertEquals(FixtureDetail.class, detail.getReturnType());
        assertEquals(LeagueList.class, handlers.get("GET /api/v1/leagues").getReturnType());
    }

    @Test
    void walletRoutesTakeTheSessionMemberAndPreserveTheirResponseTypes() {
        Method wallet = handlers.get("GET /api/v1/me/wallet");
        Method ledger = handlers.get("GET /api/v1/me/ledger");
        assertArrayEquals(new Class<?>[]{SessionPrincipal.class}, wallet.getParameterTypes());
        assertArrayEquals(new Class<?>[]{SessionPrincipal.class, String.class, int.class}, ledger.getParameterTypes());
        for (Method method : List.of(wallet, ledger)) {
            assertNotNull(method.getParameters()[0].getAnnotation(AuthenticationPrincipal.class));
            assertEquals(ResponseEntity.class, method.getReturnType());
        }
        assertQuery(ledger.getParameters()[1], "cursor", false);
        assertLimit(ledger.getParameters()[2]);
        assertEquals(WalletView.class, ResolvableType.forMethodReturnType(wallet).getGeneric(0).resolve());
        var page = ResolvableType.forMethodReturnType(ledger).getGeneric(0);
        assertEquals(PageResponse.class, page.resolve());
        assertEquals(LedgerEntryView.class, page.getGeneric(0).resolve());
    }

    private static void assertQuery(Parameter parameter, String name, boolean required) {
        var binding = parameter.getAnnotation(RequestParam.class);
        assertNotNull(binding);
        assertEquals(name, binding.name());
        assertEquals(required, binding.required());
    }

    private static void assertLimit(Parameter parameter) {
        var binding = parameter.getAnnotation(RequestParam.class);
        assertEquals("limit", binding.name());
        assertEquals("20", binding.defaultValue());
        assertEquals(1, parameter.getAnnotation(Min.class).value());
        assertEquals(100, parameter.getAnnotation(Max.class).value());
    }

    @Test
    void matchWritesOwnTransactionsAndWalletWritesJoinTheirCaller() {
        assertTransactionMethods(MatchService.class, Propagation.REQUIRED, Isolation.READ_COMMITTED,
                Set.of("applySchedule", "closeMarket", "confirmResult"));
        assertTransactionMethods(MatchGate.class, Propagation.MANDATORY, Isolation.DEFAULT,
                Set.of("lockRequestedRound", "checkNewPrediction", "lockRoundForSettlement"));
        assertTransactionMethods(WalletService.class, Propagation.MANDATORY, Isolation.DEFAULT,
                Set.of("openWallet", "lockWallet", "debitStake", "creditReturn"));
    }

    private static void assertTransactionMethods(Class<?> type, Propagation propagation,
                                                 Isolation isolation, Set<String> expectedNames) {
        var names = new HashSet<String>();
        for (Method method : type.getDeclaredMethods()) {
            if (expectedNames.contains(method.getName())) {
                var boundary = method.getAnnotation(Transactional.class);
                assertNotNull(boundary, method.getName());
                assertEquals(propagation, boundary.propagation(), method.getName());
                assertEquals(isolation, boundary.isolation(), method.getName());
                assertTrue(names.add(method.getName()));
            }
        }
        assertEquals(expectedNames, names, type.getSimpleName());
    }
}
