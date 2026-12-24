package io.pickoff.app.feed.client;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.feed.FeedJob;
import io.pickoff.app.feed.FeedProperties;
import io.pickoff.app.feed.FeedScope;
import io.pickoff.app.feed.SeasonSchedule;
import io.pickoff.app.feed.SharedFeed;
import io.pickoff.app.feed.service.FeedService;
import io.pickoff.app.match.FeedObservation;
import io.pickoff.app.match.ObservedFixture;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.TournamentStage;
import io.pickoff.app.match.service.MatchService;
import io.pickoff.app.runtime.serve.ServeProperties;

import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.zip.GZIPOutputStream;

@ExtendWith(OutputCaptureExtension.class)
class StatPalScheduleHttpTest {
    private static final String KEY = "local+canary&only=x";
    private static final String PATH = "/api/v2/soccer/leagues/3037/matches";
    private static final String SEASON = "2026/2027";
    private static final Instant SLOT = Instant.parse("2026-12-06T10:00:00Z");
    private static final FeedScope.Schedule SCOPE = new FeedScope.Schedule("3037");
    private static final FeedJob JOB = new FeedJob(SCOPE, SLOT, List.of());
    private static final ObservedFixture.Request REQUEST = new ObservedFixture.Request(
            ObservedFixture.Endpoint.SCHEDULE, "original-get", "3037", null, SLOT, SLOT.plusSeconds(1), null);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final List<String> received = new CopyOnWriteArrayList<>();
    private final List<String> acceptedEncodings = new CopyOnWriteArrayList<>();
    private final List<String> observations = new CopyOnWriteArrayList<>();
    private final CountDownLatch releaseBody = new CountDownLatch(1);
    private final MatchService matches = mock(MatchService.class);
    private final ServeProperties settings = new ServeProperties("onprem", "local", 9, 3, 3);
    private HttpServer server;
    private CloseableHttpClient transport;
    private RestClient http;
    private StatPalClient client;

    @BeforeEach void start() throws IOException {
        doCallRealMethod().when(matches).publishScheduledFixture(any(), anySet());
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        var registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(new ObservationHandler<>() {
            @Override public boolean supportsContext(Observation.Context context) { return true; }
            @Override public void onStop(Observation.Context context) { observations.add(context.getAllKeyValues().toString()); }
        });
        var config = new StatPalHttpConfiguration();
        transport = config.statPalTransport(new FeedProperties("local", "test", KEY), settings, meters);
        http = config.statPalHttp(RestClient.builder().observationRegistry(registry), transport);
        client = clientAt("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach void stop() throws IOException {
        releaseBody.countDown();
        server.stop(0);
        transport.close();
        meters.close();
    }

    @Test void getsCurrentSeasonOnceAndKeepsBothFixturesWithTheSameMainId(CapturedOutput log) {
        var body = envelope("""
                "stage":{"stage_id":"cup","name":"Group","week":{"match":[
                 {"main_id":"2027030318459","fallback_id_1":"a","date":"07.12.2026","time":"00:00",
                  "home":{"id":"1","name":"홈팀"},"away":{"id":"2","name":"원정팀"}},
                 {"main_id":"2027030318459","fallback_id_2":"b","date":"07.12.2026","time":"TBD",
                  "home":{"id":"3"},"away":{"id":"4"}}]}}
                """);
        serve(exchange -> reply(exchange, 200, body));

        var response = client.fetch(SCOPE);
        var parsed = SeasonSchedule.read(JOB, shared(response));
        assertEquals(List.of("GET " + PATH + "?access_key=local%2Bcanary%26only%3Dx"), received);
        assertEquals(SEASON, parsed.season());
        assertEquals(2, parsed.entries().size());
        var first = parsed.entries().getFirst();
        var second = parsed.entries().getLast();
        assertEquals("2027030318459", first.fixture().sourceFixtureId());
        assertEquals(first.fixture().sourceFixtureId(), second.fixture().sourceFixtureId());
        assertEquals(new ObservedFixture.Identity("3037", SEASON, "1", "2"), first.fixture().identity());
        assertEquals(new ObservedFixture.Identity("3037", SEASON, "3", "4"), second.fixture().identity());
        assertEquals(new FeedObservation.Alias(FeedObservation.IdKind.FALLBACK_1, "a"), first.aliases().getLast());
        assertEquals(new FeedObservation.Alias(FeedObservation.IdKind.FALLBACK_2, "b"), second.aliases().getLast());
        assertEquals(List.of("홈팀", "원정팀"), List.of(first.homeTeamName(), first.awayTeamName()));
        assertEquals(new TournamentStage("cup", "Group"), second.tournamentStage());
        assertEquals(LocalDate.parse("2026-12-07"), second.fixture().sourceDate());
        assertEquals(Instant.parse("2026-12-07T00:00:00Z"), first.kickoffAt());
        assertNull(second.kickoffAt());
        apply(response);
        verify(matches).resolveScheduledFixture(first);
        verify(matches).resolveScheduledFixture(second);
        assertUsage(1, body.getBytes(UTF_8).length);
        assertTrue(observations.stream().anyMatch(tags -> tags.contains(PATH)));
        assertNoKey(log.getAll() + observations + meters.getMeters().stream().map(m -> m.getId().toString()).toList());
    }

    @Test void readsCompressedScheduleArrivingAfterThreeSecondsAndCountsTheWireBytes() throws IOException {
        byte[] wire = gzip(envelope("\"match\":[]"));
        serve(exchange -> {
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            exchange.sendResponseHeaders(200, wire.length);
            try { releaseBody.await(3400, TimeUnit.MILLISECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            exchange.getResponseBody().write(wire);
        });

        var response = client.fetch(SCOPE);
        assertEquals(200, response.status());
        assertTrue(SeasonSchedule.read(JOB, shared(response)).entries().isEmpty());
        assertEquals(List.of("gzip"), acceptedEncodings);
        assertUsage(1, wire.length);
    }

    @Test void invalidGzipSuccessCannotBeAppliedAsAnEmptySeason() {
        String body = envelope("\"match\":[]");
        serve(exchange -> {
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            reply(exchange, 200, body);
        });
        assertThrows(IllegalArgumentException.class, () -> apply(client.fetch(SCOPE)));
        verifyNoInteractions(matches);
        assertUsage(1, body.getBytes(UTF_8).length);
    }

    @Test void countsTheWholeResponseWhenJsonParsingFailsNearTheStart() {
        String body = "!" + "x".repeat(128 * 1024);
        serve(exchange -> reply(exchange, 200, body));
        assertThrows(IllegalArgumentException.class, () -> client.fetch(SCOPE));
        assertUsage(1, body.length());
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 429})
    void incompleteHttpBodyDiscardsEvenACompleteJsonValue(int status) {
        byte[] prefix = "{}".getBytes(UTF_8);
        serve(exchange -> {
            exchange.getResponseHeaders().set("Retry-After", "60");
            exchange.sendResponseHeaders(status, prefix.length + 32);
            exchange.getResponseBody().write(prefix);
        });

        if (status == 200) {
            var failure = assertThrows(ResourceAccessException.class, () -> client.fetch(SCOPE));
            assertNull(failure.getCause());
        } else {
            assertEquals(new StatPalClient.Response(status, "60", null), client.fetch(SCOPE));
        }
        assertUsage(1, prefix.length);
    }

    @Test void rejectsCorruptGzipTrailerEvenAfterACompleteJsonValue() throws IOException {
        byte[] wire = gzip(envelope("\"match\":[]"));
        wire[wire.length - 8] ^= 1;
        serve(exchange -> {
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            reply(exchange, 200, wire);
        });

        assertThrows(IllegalArgumentException.class, () -> client.fetch(SCOPE));
        assertUsage(1, wire.length);
    }

    @Test void validEmptyListStillAdvancesTheHourlyWaiter() {
        serve(exchange -> reply(exchange, 200, envelope("\"match\":[]")));
        var waiting = new RoundKey(new FixtureId(BigInteger.TEN), 1);
        when(matches.findHourlyWaiters("3037", SEASON, SLOT, BigInteger.ZERO)).thenReturn(List.of(waiting));
        apply(client.fetch(SCOPE));
        verify(matches).advanceHourlyWait(waiting, SEASON, SLOT, REQUEST);
        verify(matches, never()).resolveScheduledFixture(any());
    }

    @Test void missingTwentiethMainIdPreventsEveryMatchAndHourlyWaitWrite() {
        String good = IntStream.rangeClosed(1, 19).mapToObj(i -> "{\"main_id\":\"" + i + "\"}")
                .collect(Collectors.joining(","));
        var body = envelope("\"match\":[" + good + ",{\"home\":{\"id\":\"20\"}}]");
        serve(exchange -> reply(exchange, 200, body));
        assertThrows(IllegalArgumentException.class, () -> apply(client.fetch(SCOPE)));
        verifyNoInteractions(matches);
        assertUsage(1, body.getBytes(UTF_8).length);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{bad", "null", "{} trailing", "{}", "{\"matches\":{\"tournament\":{\"id\":\"3037\",\"season\":\"2026\"}}}",
            "{\"matches\":{\"tournament\":{\"id\":\"99\",\"season\":\"2026\",\"match\":[]}}}",
            "{\"matches\":{\"tournament\":{\"id\":\"3037\",\"match\":[]}}}"})
    void invalidSuccessCannotBeAppliedAsAnEmptySeason(String body) {
        serve(exchange -> reply(exchange, 200, body));
        assertThrows(IllegalArgumentException.class, () -> apply(client.fetch(SCOPE)));
        verifyNoInteractions(matches);
        assertUsage(1, body.getBytes(UTF_8).length);
    }

    @ParameterizedTest
    @CsvSource({"401,", "429,60", "429,'Sun, 06 Dec 2026 11:00:00 GMT'"})
    void malformedErrorBodyKeepsStatusAndRetryAfter(int status, String retryAfter) {
        String body = "<html>오류</html>";
        serve(exchange -> {
            exchange.getResponseHeaders().set("Content-Encoding", "gzip");
            if (retryAfter != null) exchange.getResponseHeaders().set("Retry-After", retryAfter);
            reply(exchange, status, body);
        });
        var response = client.fetch(SCOPE);
        assertEquals(status, response.status());
        assertEquals(retryAfter, response.retryAfter());
        assertNull(response.body());
        assertUsage(1, body.getBytes(UTF_8).length);
    }

    @ParameterizedTest @ValueSource(ints = {302, 503})
    void neitherRedirectsNorRetriesAndKeepsReadableErrorData(int status) {
        String body = "{\"error\":\"upstream\"}";
        serve(exchange -> {
            exchange.getResponseHeaders().set("Location", "/second");
            exchange.getResponseHeaders().set("Retry-After", "0");
            reply(exchange, status, body);
        });
        var response = client.fetch(SCOPE);
        assertEquals(status, response.status());
        assertEquals("upstream", response.body().path("error").asString());
        assertUsage(1, body.getBytes(UTF_8).length);
    }

    @Test void connectionClosedBeforeHeadersDoesNotResendTheGet(CapturedOutput log) {
        serve(HttpExchange::close);
        var failure = assertThrows(ResourceAccessException.class, () -> client.fetch(SCOPE));
        assertNoKey(failure.toString() + log.getAll());
        assertNull(failure.getCause());
        assertUsage(1, 0);
    }

    @Test void wholeCallDeadlineIncludesTheBodyAndCountsTheReceivedPrefix() {
        byte[] prefix = "{\"matches\":".getBytes(UTF_8);
        serve(exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(prefix);
            exchange.getResponseBody().flush();
            try { releaseBody.await(8, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        long started = System.nanoTime();
        var failure = assertThrows(ResourceAccessException.class, () -> client.fetch(SCOPE));
        assertInstanceOf(HttpTimeoutException.class, failure.getCause());
        var elapsed = Duration.ofNanos(System.nanoTime() - started);
        assertTrue(elapsed.compareTo(Duration.ofMillis(5750)) >= 0 && elapsed.compareTo(Duration.ofSeconds(8)) < 0,
                elapsed::toString);
        assertUsage(1, prefix.length);
    }

    @Test void invalidScopeAndFailureToConnectSendZeroGets() {
        assertThrows(
                IllegalArgumentException.class,
                () -> client.fetch(new FeedScope.Detail("3037/other", java.time.LocalDate.EPOCH)));
        assertThrows(IllegalArgumentException.class, () -> client.fetch(new FeedScope.Schedule("3037/other")));
        server.stop(0);
        assertThrows(ResourceAccessException.class, () -> client.fetch(SCOPE));
        assertUsage(0, 0);
    }

    @Test void liveFeedKeepsItsThreeSecondDeadlineWhileReceivingMoreBodyBytes() {
        serve(exchange -> {
            exchange.sendResponseHeaders(200, 0);
            try {
                for (int part = 0; part < 14; part++) {
                    exchange.getResponseBody().write(' ');
                    exchange.getResponseBody().flush();
                    if (releaseBody.await(500, TimeUnit.MILLISECONDS)) return;
                }
            } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        long started = System.nanoTime();
        var failure = assertThrows(ResourceAccessException.class, () -> client.fetch(new FeedScope.Live()));
        assertInstanceOf(HttpTimeoutException.class, failure.getCause());
        var elapsed = Duration.ofNanos(System.nanoTime() - started);
        assertTrue(elapsed.compareTo(Duration.ofMillis(2750)) >= 0 && elapsed.compareTo(Duration.ofSeconds(5)) < 0,
                elapsed::toString);
        assertEquals(List.of("identity"), acceptedEncodings);
        assertEquals(1, received.size());
        assertTrue(meters.get("pickoff.statpal.bytes").tag("endpoint", "live").counter().count() > 1);
    }

    @Test void stalledTlsHandshakeUsesTheOneSecondConnectionBudgetBeforeSendingAGet() throws IOException {
        try (var tls = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            var https = clientAt("https://127.0.0.1:" + tls.getLocalPort());
            long started = System.nanoTime();
            assertThrows(ResourceAccessException.class, () -> https.fetch(SCOPE));
            var elapsed = Duration.ofNanos(System.nanoTime() - started);
            assertTrue(elapsed.compareTo(Duration.ofMillis(800)) >= 0 && elapsed.compareTo(Duration.ofMillis(2500)) < 0,
                    elapsed::toString);
            tls.setSoTimeout(1000);
            try (var peer = tls.accept()) {
                peer.setSoTimeout(1000);
                assertEquals(22, peer.getInputStream().read()); // TLS handshake record
            }
        }
        assertUsage(0, 0);
    }

    @Test void rateLimitHeadersSurviveAStalledErrorBody() {
        serve(exchange -> {
            exchange.getResponseHeaders().set("Retry-After", "120");
            exchange.sendResponseHeaders(429, 0);
            exchange.getResponseBody().write('{');
            exchange.getResponseBody().flush();
            try { releaseBody.await(8, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        });
        assertEquals(new StatPalClient.Response(429, "120", null), client.fetch(SCOPE));
        assertUsage(1, 1);
    }

    @Test void sendsAllFourPreviewPathsWithTheirParametersAndCountsTheBytesPerEndpoint() {
        serve(exchange -> reply(exchange, 200, "{}"));
        var scopes = List.of(new FeedScope.Standings("3037", "2026-2027"),
                new FeedScope.HeadToHead("12", "9", 0), new FeedScope.Lineups("33"), new FeedScope.PrematchOdds("3037"));
        for (var scope : scopes) assertEquals(200, client.fetch(scope).status());
        var expected = List.of("/leagues/3037/standings?season=2026-2027&", "/head-to-head?team1_id=12&team2_id=9&",
                "/team-lineups?match_id=33&", "/leagues/3037/odds/prematch?");
        assertEquals(expected.stream().map(p -> "GET /api/v2/soccer" + p + "access_key=local%2Bcanary%26only%3Dx").toList(), received);
        for (String tag : List.of("standings", "head_to_head", "lineups", "prematch_odds")) {
            assertEquals(1, meters.get("pickoff.statpal.requests").tag("endpoint", tag).counter().count());
            assertEquals(2, meters.get("pickoff.statpal.bytes").tag("endpoint", tag).counter().count());
        }
        assertFalse(observations.toString().contains("canary"));
    }

    private StatPalClient clientAt(String origin) {
        return new StatPalClient(http.mutate().baseUrl(origin).build(), JsonMapper.builder().build(), settings, meters);
    }

    private void serve(HttpHandler handler) {
        server.createContext("/", exchange -> {
            try (exchange) {
                received.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
                acceptedEncodings.add(exchange.getRequestHeaders().getFirst("Accept-Encoding"));
                handler.handle(exchange);
            }
        });
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        reply(exchange, status, body.getBytes(UTF_8));
    }

    private static void reply(HttpExchange exchange, int status, byte[] bytes) throws IOException {
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static byte[] gzip(String body) throws IOException {
        var compressed = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(compressed)) {
            gzip.write(body.getBytes(UTF_8));
        }
        return compressed.toByteArray();
    }

    private static String envelope(String rows) {
        return "{\"matches\":{\"tournament\":{\"id\":\"3037\",\"season\":\"" + SEASON + "\"," + rows + "}}}";
    }

    private static SharedFeed shared(StatPalClient.Response response) {
        return new SharedFeed(SCOPE, SLOT, REQUEST, response.status(), response.body());
    }

    private void apply(StatPalClient.Response response) {
        new FeedService(client, null, matches).apply(JOB, shared(response));
    }

    private void assertUsage(int requests, int bytes) {
        assertEquals(requests, received.size());
        assertEquals(requests, meters.get("pickoff.statpal.requests").counter().count());
        assertEquals(bytes, meters.get("pickoff.statpal.bytes").counter().count());
    }

    private static void assertNoKey(String value) {
        assertFalse(value.contains("access_key"));
        assertFalse(value.contains("canary"));
    }
}
