package io.pickoff.app.feed.client;

import io.pickoff.app.match.StatPalSport;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.pickoff.app.feed.FeedProperties;
import io.pickoff.app.feed.FeedScope;
import io.pickoff.app.runtime.serve.ServeProperties;

import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

@Component
public class StatPalClient {
    private final RestClient http;
    private final ObjectReader json;
    private final MeterRegistry meters;
    private final String site;

    public StatPalClient(@Qualifier("statPalHttp") RestClient http, JsonMapper json, ServeProperties serve, MeterRegistry meters) {
        this.http = http;
        this.json = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        this.meters = meters;
        this.site = serve.site();
        meters.counter("pickoff.statpal.bytes", "site", site, "endpoint", "schedule");
    }

    public Response fetch(FeedScope scope) {
        String path = path(scope);
        boolean acceptGzip = scope instanceof FeedScope.Schedule || scope.sport() != StatPalSport.SOCCER;
        var timeout = FeedProperties.requestTimeout(scope);
        var receivedBytes = meters.counter("pickoff.statpal.bytes", "site", site, "endpoint", metricEndpoint(path));
        var errorHeaders = new AtomicReference<Response>();
        var call = new FutureTask<>(() -> http.get()
                .uri(path)
                .accept(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.ACCEPT_ENCODING, acceptGzip ? "gzip" : "identity")
                .exchange((request, response) -> readResponse(response, errorHeaders, receivedBytes, acceptGzip)));
        // 가상 스레드의 소켓 읽기도 함께 중단하여 헤더 뒤에 지연되는 본문까지 한 번의 예산에 넣는다.
        Thread.startVirtualThread(call);
        try {
            return call.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException expired) {
            call.cancel(true);
            var known = errorHeaders.get();
            if (known != null) return known;
            throw new ResourceAccessException("StatPal GET 시간 초과", new HttpTimeoutException(timeout.toSeconds() + "초 초과"));
        } catch (InterruptedException interrupted) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            throw new ResourceAccessException("StatPal GET 중단");
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof RestClientException) {
                throw new ResourceAccessException("StatPal GET 전송 실패");
            }
            if (failed.getCause() instanceof RuntimeException failure) throw failure;
            if (failed.getCause() instanceof Error error) throw error;
            throw new IllegalStateException(failed.getCause());
        }
    }

    private static String path(FeedScope scope) {
        if (scope.sport() != StatPalSport.SOCCER) {
            String resource = switch (scope) {
                case FeedScope.Schedule ignored -> "season-schedule";
                case FeedScope.PrematchOdds ignored -> "odds";
                case FeedScope.Live ignored -> "livescores";
                case FeedScope.Detail detail -> detail.seasonSchedule() ? "season-schedule" : "live-plays";
                default -> throw new IllegalArgumentException("지원하지 않는 StatPal v1 경로");
            };
            return "/api/v1/" + scope.tournamentId() + "/" + resource;
        }
        String suffix =
                switch (scope) {
                    case FeedScope.Schedule s ->
                            "/leagues/" + numeric(s.tournamentId()) + "/matches";
                    case FeedScope.Standings s -> {
                        if (s.querySeason() == null
                                || !s.querySeason().matches("[0-9]{4}(-[0-9]{4})?")) {
                            throw new IllegalArgumentException("StatPal 순위 시즌 형식 오류");
                        }
                        yield "/leagues/"
                                + numeric(s.tournamentId())
                                + "/standings?season="
                                + s.querySeason();
                    }
                    case FeedScope.HeadToHead s ->
                            "/head-to-head?team1_id="
                                    + numeric(s.firstTeamId())
                                    + "&team2_id="
                                    + numeric(s.secondTeamId());
                    case FeedScope.Lineups s ->
                            "/team-lineups?match_id=" + numeric(s.sourceFixtureId());
                    case FeedScope.PrematchOdds s ->
                            "/leagues/" + numeric(s.tournamentId()) + "/odds/prematch";
                    case FeedScope.Live ignored -> "/matches/live";
                    case FeedScope.Detail s ->
                            "/leagues/"
                                    + numeric(s.tournamentId())
                                    + "/matches/stats?date="
                                    + java.time.format.DateTimeFormatter.ofPattern("dd.MM.uuuu")
                                            .format(s.sourceDate());
                };
        return "/api/v2/soccer" + suffix;
    }

    private static String numeric(String id) {
        if (id == null || !id.matches("[0-9]+")) throw new IllegalArgumentException("StatPal 외부 번호 형식 오류");
        return id;
    }

    static String metricEndpoint(String uri) {
        int query = uri.indexOf('?');
        String path = query < 0 ? uri : uri.substring(0, query);
        if (path.equals("/api/v2/soccer/images/")) return "team_emblem";
        return switch (path.substring(path.lastIndexOf('/') + 1)) {
            case "matches", "season-schedule" -> "schedule";
            case "live", "livescores" -> "live";
            case "stats", "live-plays" -> "detail";
            case "standings" -> "standings";
            case "head-to-head" -> "head_to_head";
            case "team-lineups" -> "lineups";
            case "prematch", "odds" -> "prematch_odds";
            default -> "unknown";
        };
    }

    private Response readResponse(ClientHttpResponse response, AtomicReference<Response> errorHeaders,
                                  Counter receivedBytes, boolean acceptGzip) throws IOException {
        int status = response.getStatusCode().value();
        String retryAfter = response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER);
        var headers = new Response(status, retryAfter, null);
        if (status != 200) errorHeaders.set(headers);

        var input = new MeteredBody(response.getBody(), receivedBytes);
        boolean compressed = acceptGzip && "gzip".equalsIgnoreCase(response.getHeaders().getFirst(HttpHeaders.CONTENT_ENCODING));
        JsonNode data = null;
        try {
            data = compressed ? readGzip(input) : json.readTree(input);
        } catch (JacksonException | IOException invalid) {
            // 공급자가 돌려준 본문이나 인증 정보를 파서 예외로 노출하지 않는다.
        }
        try {
            input.finish();
        } catch (IOException incomplete) {
            if (status != 200) return headers;
            throw incomplete;
        }
        if (data != null && !data.isMissingNode() && !data.isNull()) return new Response(status, retryAfter, data);
        if (status != 200) return headers;
        throw new IllegalArgumentException("StatPal 응답의 JSON 본문 오류");
    }

    private JsonNode readGzip(InputStream input) throws IOException {
        try (var decoded = new GZIPInputStream(input, 8192)) {
            return json.readTree(decoded);
        }
    }

    // RestClient가 원본을 닫는다. 파싱이 끝난 뒤에도 남은 전송을 읽고 계측한다.
    private static final class MeteredBody extends InputStream {
        private final InputStream input;
        private final Counter receivedBytes;
        private boolean eof;
        private @Nullable IOException readFailure;

        private MeteredBody(InputStream input, Counter receivedBytes) {
            this.input = input;
            this.receivedBytes = receivedBytes;
        }

        @Override public int read() throws IOException {
            try {
                int value = input.read();
                received(value < 0 ? -1 : 1);
                return value;
            } catch (IOException failed) {
                readFailure = failed;
                throw failed;
            }
        }

        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            try {
                int count = input.read(bytes, offset, length);
                received(count);
                return count;
            } catch (IOException failed) {
                readFailure = failed;
                throw failed;
            }
        }

        private void received(int count) {
            if (count < 0) eof = true;
            else if (count > 0) receivedBytes.increment(count);
        }

        private void finish() throws IOException {
            // Jackson과 gzip이 파싱 중 감싼 읽기 예외를 전송 실패로 분류한다.
            if (readFailure != null) throw readFailure;
            if (!eof) transferTo(OutputStream.nullOutputStream());
        }
    }

    public record Response(int status, @Nullable String retryAfter, @Nullable JsonNode body) {}
}
