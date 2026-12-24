package io.pickoff.app.feed.client;

import static io.pickoff.app.feed.repository.FeedCacheRepository.Claim.*;
import static io.pickoff.app.feed.service.FeedService.Outcome.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpServer;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.feed.*;
import io.pickoff.app.feed.repository.FeedCacheRepository;
import io.pickoff.app.feed.repository.FeedCacheRepository.SendPermission;
import io.pickoff.app.feed.service.FeedService;
import io.pickoff.app.match.*;
import io.pickoff.app.match.ObservedFixture.Endpoint;
import io.pickoff.app.match.service.MatchService;
import io.pickoff.app.runtime.serve.ServeProperties;

import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.web.client.RestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Function;

@Tag("mysql")
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class FeedSharingIntegrationTest {
    @Container static final GenericContainer<?> valkey = new GenericContainer<>("valkey/valkey:8.1").withExposedPorts(6379);
    static final JsonMapper JSON = JsonMapper.builder().build();
    static LettuceConnectionFactory first, second;
    static StringRedisTemplate onprem, eks;
    static final String KEY = "local-feed-sharing-only";
    private static final Duration SCHEDULE_SLOT_MARGIN = Duration.ofSeconds(25);
    final String alias = UUID.randomUUID().toString();
    final String account = "src:{" + alias + "}:";
    final String epoch = account + "v1:";
    final AtomicInteger gets = new AtomicInteger();
    final MatchService matches = mock(MatchService.class);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final CountDownLatch release = new CountDownLatch(1);
    final List<CloseableHttpClient> transports = new ArrayList<>();
    volatile Function<String, Reply> provider = league -> new Reply(200, body(league), null);
    HttpServer server;
    FeedCacheRepository a, b;
    Instant hour;

    @BeforeAll static void connect() {
        first = connection();
        second = connection();
        onprem = new StringRedisTemplate(first);
        eks = new StringRedisTemplate(second);
    }

    static LettuceConnectionFactory connection() {
        var factory = new LettuceConnectionFactory(valkey.getHost(), valkey.getMappedPort(6379));
        factory.afterPropertiesSet();
        return factory;
    }

    @AfterAll static void disconnect() {
        first.destroy();
        second.destroy();
    }

    private static Instant awaitScheduleHour(Duration requiredTime) throws InterruptedException {
        Instant now = Instant.now();
        Instant nextHour = now.truncatedTo(ChronoUnit.HOURS).plus(1, ChronoUnit.HOURS);
        if (!now.plus(requiredTime).isBefore(nextHour)) {
            Thread.sleep(Duration.between(now, nextHour).plusMillis(20));
        }
        return Instant.now().truncatedTo(ChronoUnit.HOURS);
    }

    @BeforeEach void start() throws Exception {
        hour = awaitScheduleHour(SCHEDULE_SLOT_MARGIN);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                gets.incrementAndGet();
                var route = exchange.getRequestURI().getPath().split("/");
                String league = route[2].equals("v1") ? route[3] : route[5];
                var result = provider.apply(league);
                if (result.status() == 0) return; // 헤더를 보내기 전에 연결을 닫는다.
                if (result.header() != null) exchange.getResponseHeaders().add("Retry-After", result.header());
                byte[] bytes = result.body().getBytes(UTF_8);
                exchange.sendResponseHeaders(result.status(), bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        a = cache(onprem, "v1", "onprem");
        b = cache(eks, "v1", "eks");
        when(matches.readWriterTime()).thenAnswer(invocation -> Instant.now().truncatedTo(ChronoUnit.MICROS));
        doCallRealMethod().when(matches).publishScheduledFixture(any(), anySet());
    }

    @AfterEach void stop() throws IOException {
        release.countDown();
        server.stop(0);
        for (var transport : transports) transport.close();
        meters.close();
    }

    FeedCacheRepository cache(StringRedisTemplate redis, String version, String site) {
        return new FeedCacheRepository(redis, new FeedProperties(alias, version, KEY), site);
    }

    FeedService worker(FeedCacheRepository cache, String site) {
        var config = new StatPalHttpConfiguration();
        var settings = new ServeProperties(site, "local", 9, 3, 3);
        var transport = config.statPalTransport(new FeedProperties(alias, "v1", KEY), settings, meters);
        transports.add(transport);
        var http = config.statPalHttp(RestClient.builder(), transport).mutate()
                .baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).build();
        return new FeedService(new StatPalClient(http, JSON, settings, meters), cache, matches);
    }

    record Reply(int status, String body, String header) {}
    static String body(String league) {
        return """
                {"matches":{"tournament":{"id":"%s","season":"2026","match":[{"main_id":"11"},{"main_id":"12"}]}}}
                """.formatted(league);
    }

    FeedJob schedule(String league) { return new FeedJob(new FeedScope.Schedule(league), hour, List.of()); }
    String done(String league) { return epoch + "done:schedule:soccer:" + league + ":" + hour.getEpochSecond(); }
    String lease(String league) { return epoch + "lease:schedule:soccer:" + league; }
    String rawKey(String league) { return epoch + "raw:schedule:soccer:" + league; }
    static long expiry(StringRedisTemplate redis, String key) {
        var result = redis.execute(new DefaultRedisScript<>(
                "return redis.call('PEXPIRETIME', KEYS[1])", Long.class), List.of(key));
        return result;
    }

    @Test void sameLeagueSharesOneGetAcrossSitesAndDifferentSportsHaveIndependentLeases() throws InterruptedException {
        var schedules = List.of(new FeedScope.Schedule("nba"), new FeedScope.Schedule("nfl"));
        Duration requestBudget = schedules.stream()
                .map(FeedProperties::requestTimeout)
                .max(Duration::compareTo)
                .orElseThrow();
        hour = awaitScheduleHour(requestBudget.plus(SCHEDULE_SLOT_MARGIN));
        provider = league -> {
            var scope = new FeedScope.Schedule(league);
            var game = io.pickoff.app.feed.LeagueSample.game(league, "55", hour.plusSeconds(7200), "Not Started", "", "");
            return new Reply(200, io.pickoff.app.feed.LeagueSample.envelope(scope, game, "1500").toString(), null);
        };
        for (var schedule : schedules) {
            var job = new FeedJob(schedule, hour, List.of());
            assertEquals(FeedService.Outcome.APPLIED, worker(a, "onprem").collectDue(job));
            assertEquals(FeedService.Outcome.REUSED, worker(b, "eks").collectDue(job));
            assertEquals(schedule.tournamentId(), b.findReusable(job).orElseThrow().data().path("league").asString());
        }
        assertEquals(2, gets.get());
        var slot = io.pickoff.app.common.time.CollectionSlot.at(Instant.now());
        var nba = new FeedJob(new FeedScope.PrematchOdds("nba"), slot, List.of());
        var nfl = new FeedJob(new FeedScope.PrematchOdds("nfl"), slot, List.of());
        assertEquals(FeedCacheRepository.Claim.ACQUIRED, a.acquire(nba, "a"));
        assertEquals(FeedCacheRepository.Claim.BUSY, b.acquire(nba, "b"));
        assertEquals(FeedCacheRepository.Claim.ACQUIRED, b.acquire(nfl, "c"));
        a.recordRateLimit("same-account", Instant.now(), "15");
        assertEquals(FeedCacheRepository.SendPermission.DEFERRED, b.sendPermission(nfl, "c"));
    }

    @Test void twoCollectorsSendOneGetAndRepublishTheOriginalEvenWhenTheAccountIsBlocked() throws Exception {
        var entered = new CountDownLatch(1);
        provider = league -> {
            entered.countDown();
            try { assertTrue(release.await(2, TimeUnit.SECONDS)); }
            catch (InterruptedException stopped) { throw new IllegalStateException(stopped); }
            return new Reply(200, body(league), null);
        };
        var w1 = worker(a, "onprem");
        var w2 = worker(b, "eks");
        var job = schedule("3037");
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var winner = pool.submit(() -> w1.collectDue(job));
            assertTrue(entered.await(4, TimeUnit.SECONDS));
            assertEquals(DEFERRED, w2.collectDue(job));
            release.countDown();
            assertEquals(APPLIED, winner.get(4, TimeUnit.SECONDS));
        }
        var original = a.findReusable(job).orElseThrow();
        var deadline = expiry(onprem, rawKey("3037"));
        assertEquals(hour.plusSeconds(3600).toEpochMilli(), deadline);
        assertEquals(deadline, expiry(eks, done("3037")));
        assertEquals(original, b.findReusable(job).orElseThrow());
        b.blockUnauthorizedSoccer();
        assertEquals(REUSED, w2.collectDue(job));
        assertEquals(1, gets.get());
        assertFalse(onprem.hasKey(lease("3037")));
        assertEquals(deadline, expiry(eks, rawKey("3037")));
        var entries = ArgumentCaptor.forClass(FeedObservation.ScheduleEntry.class);
        verify(matches, times(4)).resolveScheduledFixture(entries.capture());
        assertTrue(entries.getAllValues().stream().allMatch(e -> e.fixture().request().equals(original.request())));
        assertFalse(onprem.opsForValue().get(rawKey("3037")).contains(KEY));
    }

    @Test void expiredOwnerCannotPublishOrUnlockTheNewOwner() throws Exception {
        var job = schedule("3037");
        assertEquals(ACQUIRED, a.acquire(job, "old"));
        long initial = onprem.getExpire(lease("3037"), TimeUnit.MILLISECONDS);
        assertTrue(initial > 9000 && initial <= 10000);
        Thread.sleep(initial - 2500);
        assertNotEquals(SendPermission.ALLOWED, a.sendPermission(job, "old"));
        long remaining = onprem.getExpire(lease("3037"), TimeUnit.MILLISECONDS);
        if (remaining > 0) Thread.sleep(remaining + 35);
        assertEquals(ACQUIRED, b.acquire(job, "new"));
        var raw = raw(job, Endpoint.SCHEDULE, "3037", null, 200, Instant.now());
        assertFalse(a.completeIfOwned(job, "old", raw));
        assertFalse(a.failIfOwned(job, "old"));
        a.releaseIfOwned(job, "old");
        assertEquals("new", onprem.opsForValue().get(lease("3037")));
        assertFalse(onprem.hasKey(rawKey("3037")));
        assertTrue(b.completeIfOwned(job, "new", raw));
        assertFalse(a.completeIfOwned(job, "old", raw));
        assertEquals(raw, a.findReusable(job).orElseThrow());
        assertEquals(EXPIRED, b.acquire(new FeedJob(job.scope(), hour.minusSeconds(3600), List.of()), "expired"));
    }

    @Test void scheduleRequiresSixSecondsOfTheCurrentOwnersLease() {
        var job = schedule("3037");
        assertEquals(ACQUIRED, a.acquire(job, "sender"));
        assertEquals(SendPermission.ALLOWED, b.sendPermission(job, "sender"));
        assertTrue(onprem.expire(lease("3037"), Duration.ofSeconds(5)));
        assertEquals(SendPermission.INSUFFICIENT_TIME, b.sendPermission(job, "sender"));
        assertEquals(SendPermission.DEFERRED, b.sendPermission(job, "other"));
    }

    @Test void lostSaveReplyAndMissingRawNeverCauseAnExtraGet() {
        var uncertain = spy(a);
        doAnswer(invocation -> {
            assertEquals(true, invocation.callRealMethod());
            throw new RedisConnectionFailureException("lost acknowledgement");
        }).when(uncertain).completeIfOwned(any(), anyString(), any());
        var job = schedule("3037");
        assertEquals(REUSED, worker(uncertain, "onprem").collectDue(job));
        verify(uncertain, atLeast(3)).findReusable(job);
        var saved = b.findReusable(job).orElseThrow();
        assertEquals(REUSED, worker(b, "eks").collectDue(job));
        assertEquals(saved, b.findReusable(job).orElseThrow());
        String damaged = rawKey("3037");
        eks.opsForValue().set(damaged, "{", Duration.ofSeconds(60));
        assertEquals(FAILED, worker(b, "eks").collectDue(job));
        eks.delete(damaged);
        assertEquals(FAILED, worker(b, "eks").collectDue(job));
        assertEquals(1, gets.get());
    }

    @Test void failedFixtureRollsForwardFromTheSharedRawWhileOtherFixturesContinue() {
        var committed = new HashSet<FixtureId>();
        var tries = new ArrayList<String>();
        when(matches.resolveScheduledFixture(any())).thenAnswer(call -> {
            FeedObservation.ScheduleEntry e = call.getArgument(0);
            return Optional.of(new RoundKey(new FixtureId(new BigInteger(e.fixture().sourceFixtureId())), 1));
        });
        when(matches.applySchedule(any())).thenAnswer(call -> {
            ScheduleObservation obs = call.getArgument(0);
            String id = obs.fixture().sourceFixtureId();
            tries.add(id);
            if (id.equals("11") && tries.size() == 1) throw new DataAccessResourceFailureException("row");
            committed.add(obs.expectedRound().fixtureId());
            return null;
        });
        when(matches.findAppliedScheduleFixtures(anyString(), anyString(), any())).thenAnswer(call -> Set.copyOf(committed));
        var job = schedule("3037");
        assertEquals(FAILED, worker(a, "onprem").collectDue(job));
        assertEquals(List.of("11", "12"), tries);
        var original = a.findReusable(job).orElseThrow();
        b.recordRateLimit("other-get", Instant.now(), "600");
        assertEquals(REUSED, worker(b, "eks").collectDue(job));
        assertEquals(List.of("11", "12", "11"), tries);
        assertEquals(1, gets.get());
        assertEquals(original, b.findReusable(job).orElseThrow());
        verify(matches).findAppliedScheduleFixtures("3037", "2026", original.request().startedAt());
    }

    @Test void authBlockSurvivesEpochAndLostLease() {
        provider = league -> {
            eks.delete(lease(league));
            return new Reply(401, "?", null);
        };
        assertEquals(DEFERRED, worker(a, "onprem").collectDue(schedule("3037")));
        assertEquals(-1, onprem.getExpire(account + "auth-block:soccer"));
        assertEquals(DEFERRED, worker(b, "eks").collectDue(schedule("3115")));
        assertEquals(DEFERRED, worker(cache(eks, "v2", "eks"), "eks").collectDue(schedule("461")));
        assertEquals(1, gets.get());
    }

    @Test void missing401MarkerStopsLocalWorkerAndOperatorStopsTheOtherSite(CapturedOutput log) {
        var damaged = spy(onprem);
        var values = spy(onprem.opsForValue());
        doReturn(values).when(damaged).opsForValue();
        doThrow(new RedisConnectionFailureException("lost write")).when(values).set(account + "auth-block:soccer", "1");
        var local = worker(cache(damaged, "v1", "onprem"), "onprem");
        var other = worker(b, "eks");
        provider = league -> league.equals("3037") ? new Reply(401, "", null) : new Reply(200, body(league), null);
        assertEquals(DEFERRED, local.collectDue(schedule("3037")));
        assertEquals(DEFERRED, local.collectDue(schedule("3115")));
        assertEquals(1, gets.get());
        assertFalse(eks.hasKey(account + "auth-block:soccer"));
        assertTrue(log.getAll().contains("site=onprem") && log.getAll().contains(alias));
        assertFalse(log.getAll().contains(KEY));
        assertEquals(APPLIED, other.collectDue(schedule("3115")));
        assertEquals(2, gets.get());
        eks.opsForValue().set(account + "auth-block:soccer", "1"); // 별도 경로의 운영자 조치
        assertEquals(DEFERRED, local.collectDue(schedule("222")));
        assertEquals(DEFERRED, other.collectDue(schedule("333")));
        assertEquals(REUSED, local.collectDue(schedule("3115")));
        assertEquals(2, gets.get());
        eks.delete(account + "auth-block:soccer");
        assertEquals(APPLIED, local.collectDue(schedule("222")));
    }

    @Test void twoWorkersWaitForTheFirstFifteenSecondsAndTheNext429GetsThirty() throws Exception {
        provider = league -> {
            eks.delete(lease(league)); // 429를 받기 전 소유권을 잃어도 계정 기한은 기록한다.
            return new Reply(429, "", null);
        };
        var w1 = worker(a, "onprem");
        var w2 = worker(cache(eks, "v2", "eks"), "eks");
        assertEquals(DEFERRED, w1.collectDue(schedule("3037")));
        long deadline = Long.parseLong(onprem.opsForValue().get(account + "cooldown"));
        long wait = deadline - Instant.now().toEpochMilli();
        assertTrue(wait > 14000 && wait <= 15100);
        assertFalse(onprem.hasKey(done("3037")));
        assertEquals(DEFERRED, w2.collectDue(schedule("3115")));
        Thread.sleep(Math.max(1, wait - 600));
        assertEquals(DEFERRED, w1.collectDue(schedule("3037")));
        assertEquals(1, gets.get());
        Thread.sleep(Duration.ofMillis(Math.max(1, deadline - Instant.now().toEpochMilli() + 40)));
        assertEquals(DEFERRED, w2.collectDue(schedule("3037")));
        assertEquals(2, gets.get());
        long next = eks.getExpire(account + "cooldown", TimeUnit.MILLISECONDS);
        assertTrue(next > 29000 && next <= 30000, "second wait=" + next);
    }

    @Test void repeated429IsCountedOnceAndLongerServerDeadlinesSurvive() {
        Instant receipt = Instant.now();
        a.recordRateLimit("one", receipt, null);
        var cooldown = account + "cooldown";
        long original = expiry(onprem, cooldown);
        b.recordRateLimit("one", receipt, null);
        assertEquals(original, expiry(eks, cooldown));
        assertEquals("1", onprem.opsForHash().get(account + "rate-state", "count"));
        for (int seconds : List.of(30, 60, 120, 240, 300, 300)) {
            b.recordRateLimit(UUID.randomUUID().toString(), Instant.now(), "bad-header");
            long ttl = eks.getExpire(cooldown, TimeUnit.MILLISECONDS);
            assertTrue(ttl > seconds * 1000L - 1000 && ttl <= seconds * 1000L + 10, "ttl=" + ttl);
        }
        a.recordRateLimit("long", Instant.now(), "600");
        long tenMinutes = expiry(eks, cooldown);
        assertTrue(tenMinutes >= Instant.now().plusSeconds(599).toEpochMilli());
        b.recordRateLimit("short", Instant.now(), "1");
        assertEquals(tenMinutes, expiry(eks, cooldown));
        Instant date = Instant.now().plusSeconds(900).truncatedTo(ChronoUnit.SECONDS);
        String header = DateTimeFormatter.RFC_1123_DATE_TIME.format(date.atZone(ZoneOffset.UTC));
        b.recordRateLimit("date", Instant.now(), header);
        assertEquals(date.toEpochMilli(), expiry(eks, cooldown));
        a.extendAccountCooldown(receipt.plusSeconds(7));
        assertEquals(date.toEpochMilli(), expiry(eks, cooldown));
    }

    @Test void onlyNewValidatedGetAfterTheWaitResetsTheStreak() throws Exception {
        var oldJob = schedule("3037");
        assertEquals(ACQUIRED, a.acquire(oldJob, "old"));
        var old = raw(oldJob, Endpoint.SCHEDULE, "3037", null, 200, oldJob.slotUtc());
        b.recordRateLimit("limit", Instant.now(), "0");
        assertTrue(a.completeIfOwned(oldJob, "old", old));
        assertTrue(a.findReusable(oldJob).isPresent());
        assertEquals("1", eks.opsForHash().get(account + "rate-state", "count"));
        long fence = Long.parseLong((String) eks.opsForHash().get(account + "rate-state", "until"));
        assertTrue(old.request().startedAt().toEpochMilli() < fence);
        // writer와 Docker의 Valkey 시계 오차에 무관하게 새 원 GET이 저장된 경계를 지난 조건을 재현한다.
        when(matches.readWriterTime()).thenReturn(Instant.ofEpochMilli(fence + 1));
        var job = schedule("3115");
        assertEquals(APPLIED, worker(b, "eks").collectDue(job));
        assertFalse(eks.hasKey(account + "rate-state"));
        a.recordRateLimit("next", Instant.now(), null);
        assertEquals("1", eks.opsForHash().get(account + "rate-state", "count"));
    }

    @ParameterizedTest @ValueSource(strings = {"disconnect", "5xx", "bad-json", "bad-row", "400"})
    void actualHttpRequestsMatchRetryPolicy(String fault) {
        provider = league -> switch (fault) {
            case "disconnect" -> new Reply(0, "", null);
            case "5xx" -> new Reply(503, "", null);
            case "bad-json" -> new Reply(200, "{", null);
            case "bad-row" -> new Reply(200, body(league).replace("{\"main_id\":\"12\"}", "{}"), null);
            default -> new Reply(400, "", null);
        };
        assertEquals(FAILED, worker(a, "onprem").collectDue(schedule("3037")));
        assertEquals(fault.equals("400") ? 1 : 2, gets.get());
        assertFalse(eks.hasKey(rawKey("3037")));
        assertEquals("error", eks.opsForValue().get(done("3037")));
        verify(matches, never()).publishScheduledFixture(any(), anySet());
        verify(matches, never()).findHourlyWaiters(anyString(), anyString(), any(), any());
    }

    @Test void lost429AcknowledgementReplaysTheSameReceiptBeforeFurtherSends() {
        var damaged = spy(onprem);
        var local = worker(cache(damaged, "v1", "onprem"), "onprem");
        var lost = new AtomicBoolean();
        doAnswer(call -> {
            Object result = call.callRealMethod();
            if (lost.compareAndSet(false, true)) throw new RedisConnectionFailureException("lost rate write result");
            return result;
        }).when(damaged).execute(ArgumentMatchers.<RedisScript<Long>>any(),
                argThat((List<String> keys) -> keys.size() == 3 && keys.getFirst().equals(account + "cooldown")), any(Object[].class));
        provider = league -> new Reply(429, "", "600");
        assertEquals(DEFERRED, local.collectDue(schedule("3037")));
        assertTrue(lost.get());
        long deadline = expiry(eks, account + "cooldown");
        assertEquals(DEFERRED, local.collectDue(schedule("3115")));
        assertEquals(DEFERRED, worker(b, "eks").collectDue(schedule("461")));
        assertEquals("1", eks.opsForHash().get(account + "rate-state", "count"));
        assertEquals(deadline, expiry(eks, account + "cooldown"));
        assertEquals(1, gets.get());
    }

    record Example(FeedScope scope, Endpoint endpoint, String league, LocalDate day, String name,
                   String version, int seconds, boolean keepSlot, int status) {}

    @Test void sevenScopesUseTheirOwnDeadlinesAndKeepTheOriginalRequest() throws Exception {
        LocalDate day = LocalDate.of(2026, 12, 6);
        var examples = List.of(
                new Example(new FeedScope.Schedule("3037"), Endpoint.SCHEDULE, "3037", null, "schedule:soccer:3037", "", 0, false, 200),
                new Example(new FeedScope.Live(), Endpoint.LIVE, null, null, "live:soccer", "", 0, false, 200),
                new Example(new FeedScope.Standings("3037", "26/27"), Endpoint.STANDINGS, "3037", null, "standings:soccer:3037:26%2F27", "", 3600, false, 200),
                new Example(new FeedScope.PrematchOdds("3037"), Endpoint.PREMATCH_ODDS, "3037", null, "odds:soccer:3037", "", 1800, false, 200),
                new Example(new FeedScope.HeadToHead("b", "a", 0), Endpoint.HEAD_TO_HEAD, null, null, "h2h:soccer:a:b", ":v0", 86400, false, 200),
                new Example(new FeedScope.Lineups("11"), Endpoint.LINEUPS, null, null, "lineups:soccer:11", "", 300, true, 200),
                new Example(new FeedScope.Detail("3037", day), Endpoint.DETAIL, "3037", day, "detail:soccer:3037:2026-12-06", "", 300, true, 404));
        for (var e : examples) {
            boolean hourly = e.scope() instanceof FeedScope.Schedule;
            Instant slot = hourly ? hour : currentSlot();
            String suffix = ":" + slot.getEpochSecond();
            var job = new FeedJob(e.scope(), slot, List.of());
            var source = raw(job, e.endpoint(), e.league(), e.day(), e.status(), Instant.now());
            assertEquals(ACQUIRED, a.acquire(job, "sender"), e.name());
            assertEquals(SendPermission.ALLOWED, b.sendPermission(job, "sender"));
            assertTrue(a.completeIfOwned(job, "sender", source));
            String rawKey = epoch + "raw:" + e.name() + (e.keepSlot() ? suffix : e.version());
            String doneKey = epoch + "done:" + e.name() + suffix + e.version();
            long end = slot.plusSeconds(hourly ? 3600 : 15).toEpochMilli();
            long rawExpiry = e.seconds() == 0 ? end : source.request().checkedAt().plusSeconds(e.seconds()).toEpochMilli();
            assertEquals(rawExpiry, expiry(eks, rawKey), e.name());
            assertEquals(e.keepSlot() ? rawExpiry : end, expiry(eks, doneKey), e.name());
            assertEquals(e.status() == 404 ? "detail_404" : "ok", eks.opsForValue().get(doneKey));
            assertEquals(source, b.findReusable(job).orElseThrow());
            if (e.scope() instanceof FeedScope.Detail) {
                var target = new CollectionTargets.Target(null, null, null, "11", day, null, slot,
                        source.request().startedAt().plusNanos(1000), false);
                assertTrue(b.findReusable(new FeedJob(e.scope(), slot, List.of(target))).isEmpty());
                assertTrue(b.findReusable(new FeedJob(new FeedScope.Detail("3037", day.plusDays(1)), slot, List.of())).isEmpty());
                assertTrue(b.findReusable(new FeedJob(e.scope(), slot.plusSeconds(15), List.of())).isEmpty());
            }
        }
    }

    static Instant currentSlot() throws InterruptedException {
        long now = Instant.now().toEpochMilli();
        long end = (Math.floorDiv(now, 15000) + 1) * 15000;
        if (end - now < 4500) {
            Thread.sleep(end - now + 30);
            return Instant.ofEpochMilli(end);
        }
        return Instant.ofEpochMilli(end - 15000);
    }

    @Test void reversedH2hTeamsShareOneLeaseAcrossVersionsAndFailurePreservesRaw() throws Exception {
        Instant slot = currentSlot();
        String lower = Character.toString(0xe000), higher = Character.toString(0x10000);
        var job = new FeedJob(new FeedScope.HeadToHead(higher, lower, 0), slot, List.of());
        var reversed = new FeedJob(new FeedScope.HeadToHead(lower, higher, 0), slot, List.of());
        var next = new FeedJob(new FeedScope.HeadToHead(lower, higher, 1), slot, List.of());
        assertEquals(ACQUIRED, a.acquire(job, "v0"));
        assertEquals(BUSY, b.acquire(next, "v1"));
        var original = raw(job, Endpoint.HEAD_TO_HEAD, null, null, 200, Instant.now());
        assertTrue(a.completeIfOwned(job, "v0", original));
        assertEquals(original.request(), b.findReusable(reversed).orElseThrow().request());
        assertTrue(b.findReusable(next).isEmpty());
        assertEquals(ACQUIRED, b.acquire(next, "v1"));
        assertTrue(b.failIfOwned(next, "v1"));
        String name = "h2h:soccer:%EE%80%80:%F0%90%80%80";
        String rawKey = epoch + "raw:" + name + ":v0";
        long deadline = expiry(eks, rawKey);
        assertTrue(deadline > 0);
        eks.delete(epoch + "done:" + name + ":" + slot.getEpochSecond() + ":v0");
        assertEquals(ACQUIRED, b.acquire(reversed, "failure"));
        assertTrue(b.failIfOwned(reversed, "failure"));
        assertEquals(deadline, expiry(eks, rawKey));
        assertEquals(original.request(), a.findReusable(job).orElseThrow().request());
    }

    static SharedFeed raw(FeedJob job, Endpoint endpoint, String league, LocalDate date, int status, Instant at) {
        var req = new ObservedFixture.Request(endpoint, UUID.randomUUID().toString(), league, date, at, at, null);
        return new SharedFeed(job.scope(), job.slotUtc(), req, status, status == 404 ? null : JSON.readTree("{}"));
    }
}
