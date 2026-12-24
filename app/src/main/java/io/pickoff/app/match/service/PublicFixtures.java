package io.pickoff.app.match.service;

import io.pickoff.app.match.StatPalSport;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.web.PageResponse;
import io.pickoff.app.match.CalendarEntry;
import io.pickoff.app.match.FixtureResult;
import io.pickoff.app.match.MarketPrices;
import io.pickoff.app.match.MarketPrices.Side;
import io.pickoff.app.match.MarketState;
import io.pickoff.app.match.dto.FixtureDetail;
import io.pickoff.app.match.dto.FixtureListQuery;
import io.pickoff.app.match.dto.FixtureSummary;
import io.pickoff.app.match.dto.LeagueList;
import io.pickoff.app.match.repository.MatchCacheRepository;
import io.pickoff.app.match.repository.MatchCacheRepository.ActiveLeagues;
import io.pickoff.app.match.repository.MatchCacheRepository.Calendar;
import io.pickoff.app.match.repository.MatchCacheRepository.ClosedPreview;
import io.pickoff.app.match.repository.MatchCacheRepository.Key;
import io.pickoff.app.match.repository.MatchCacheRepository.LiveScore;
import io.pickoff.app.match.repository.MatchCacheRepository.ScoreWithPhase;
import io.pickoff.app.match.repository.MatchCacheRepository.TeamName;
import io.pickoff.app.match.repository.MatchRepository;
import io.pickoff.app.match.repository.MatchRepository.FixtureCursor;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Base64;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;

/** 공개 조회에서만 캐시를 사용한다. 상세의 현재 회차·접수 상태는 같은 writer 조회에서 가져온다. */
final class PublicFixtures {
    private static final Logger log = LoggerFactory.getLogger(PublicFixtures.class);
    static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final int CALENDAR_QUERY_BATCH = 256;
    private static final BigInteger MAX_ID = new BigInteger("18446744073709551615");
    private static final Comparator<FixtureCursor> ORDER = Comparator.comparing(FixtureCursor::startsAt)
            .thenComparing(cursor -> cursor.fixtureId().value());

    private final MatchRepository matches;
    private final MatchCacheRepository cache;
    private final MatchGate gate;
    private final InFlightReads<FixtureId, FixtureDetail> details = new InFlightReads<>();
    private final InFlightReads<FixtureListQuery, PageResponse<FixtureSummary>> pages = new InFlightReads<>();
    private final InFlightReads<Set<Calendar>, Map<Calendar, List<CalendarEntry>>> calendars = new InFlightReads<>();
    private final InFlightReads<List<FixtureId>, Map<FixtureId, MatchRepository.ListState>> listStates = new InFlightReads<>();

    PublicFixtures(MatchRepository matches, MatchCacheRepository cache, MatchGate gate) {
        this.matches = matches;
        this.cache = cache;
        this.gate = gate;
    }

    LeagueList leagues() {
        var key = new ActiveLeagues();
        var found = cached(key);
        if (found != null) {
            cache.recordHits(1);
            return found;
        }
        cache.recordWriterFallback();
        var fromWriter = new LeagueList(matches.findEnabledLeagues());
        store(key, fromWriter);
        return fromWriter;
    }

    PageResponse<FixtureSummary> list(FixtureListQuery query) {
        return pages.read(query, () -> readPage(query));
    }

    private PageResponse<FixtureSummary> readPage(FixtureListQuery query) {
        var date = query.fromDate();
        var lastDate = query.toDate();
        if (date == null || lastDate == null || date.getYear() < 1000 || lastDate.getYear() > 9999
                || lastDate.isBefore(date) || lastDate.isAfter(date.plusDays(30))
                || query.limit() < 1 || query.limit() > 100 || (query.leagueId() != null && !validId(query.leagueId()))) {
            throw invalidRequest();
        }
        var start = date.atStartOfDay(KST).toInstant();
        var end = lastDate.plusDays(1).atStartOfDay(KST).toInstant();
        var after = cursor(query, start, end);
        var leagueIds = leagues().items().stream().map(league -> new BigInteger(league.leagueId())).toList();
        if (query.leagueId() != null && !leagueIds.contains(query.leagueId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "LEAGUE_NOT_FOUND");
        }
        var today = LocalDate.now(KST);
        if (!date.equals(lastDate) || date.isBefore(today.minusDays(7)) || date.isAfter(today.plusDays(30))) {
            return writerPage(query, start, end, after);
        }

        var selected = query.leagueId() == null ? leagueIds : List.of(query.leagueId());
        var keys = selected.stream().map(id -> new Calendar(id, date)).collect(Collectors.toSet());
        Map<Calendar, List<CalendarEntry>> cached;
        try {
            cached = cache.findAll(keys);
        } catch (DataAccessException unavailable) {
            cache.recordWriterFallback();
            return writerPage(query, start, end, after);
        }

        cache.recordHits(cached.size());
        var days = new HashMap<>(cached);
        var missing = keys.stream().filter(key -> !cached.containsKey(key)).toList();
        for (int from = 0; from < missing.size(); from += CALENDAR_QUERY_BATCH) {
            var batch = Set.copyOf(missing.subList(from, Math.min(from + CALENDAR_QUERY_BATCH, missing.size())));
            days.putAll(calendars.read(batch, () -> refillCalendars(batch, start, end)));
        }

        var candidates = days.entrySet().stream().flatMap(day -> day.getValue().stream()
                        .map(entry -> new CalendarFixture(day.getKey().leagueId(), entry)))
                .filter(fixture -> after == null || ORDER.compare(fixture.cursor(), after) > 0)
                .sorted(Comparator.comparing(CalendarFixture::cursor, ORDER)).limit(query.limit() + 1L).toList();
        return finishPage(query, candidates, this::calendarSummaries);
    }

    private Map<Calendar, List<CalendarEntry>> refillCalendars(Set<Calendar> keys, Instant start, Instant end) {
        cache.recordWriterFallback();
        var loaded = matches.findLeagueDays(keys.stream().map(Calendar::leagueId).sorted().toList(), start, end);
        var days = new HashMap<Calendar, List<CalendarEntry>>();
        for (var key : keys) {
            var day = loaded.getOrDefault(key.leagueId(), List.of());
            days.put(key, day);
            store(key, day);
        }
        return Map.copyOf(days);
    }

    private List<FixtureSummary> calendarSummaries(List<CalendarFixture> page) {
        var names = teamNames(page);
        return page.stream().map(row -> {
            var entry = row.entry();
            return new FixtureSummary(entry.fixtureId().value().toString(), row.league().toString(),
                    team(entry.homeTeamId(), names), team(entry.awayTeamId(), names), entry.startsAt(), entry.phase());
        }).toList();
    }

    private PageResponse<FixtureSummary> writerPage(FixtureListQuery query, Instant start, Instant end,
                                                    @Nullable FixtureCursor after) {
        var candidates = matches.findFixtures(start, end, query.leagueId(), after, query.limit() + 1);
        return finishPage(query, candidates, Function.identity());
    }

    private <T> PageResponse<FixtureSummary> finishPage(FixtureListQuery query, List<T> candidates,
                                                        Function<List<T>, List<FixtureSummary>> summarize) {
        int limit = query.limit();
        boolean hasNext = candidates.size() > limit;
        var items = summarize.apply(hasNext ? candidates.subList(0, limit) : candidates);
        String nextCursor = null;
        if (hasNext) {
            var last = items.getLast();
            nextCursor = encode(query, new FixtureCursor(last.startsAt(), new FixtureId(new BigInteger(last.fixtureId()))));
        }
        return new PageResponse<>(withListStates(items), nextCursor);
    }

    private List<FixtureSummary> withListStates(List<FixtureSummary> items) {
        if (items.isEmpty()) return List.of();
        var ids = items.stream().map(item -> new FixtureId(new BigInteger(item.fixtureId()))).toList();
        Map<FixtureId, MatchRepository.ListState> states;
        try {
            states = listStates.read(ids, () -> matches.findFixtureListStates(ids));
        } catch (DataAccessResourceFailureException | TransientDataAccessException unavailable) {
            log.debug("경기 목록의 접수 상태와 스코어를 일시적으로 조회하지 못했습니다");
            return List.copyOf(items);
        }
        return items.stream().map(item -> {
            var row = states.get(new FixtureId(new BigInteger(item.fixtureId())));
            if (row == null) return item;
            var market = row.market();
            var state = gate.state(market, row.opensAt(), row.roundClosed(), row.earlierRefundsOpen(), row.writerNow());
            return new FixtureSummary(item.fixtureId(), item.leagueId(), item.home(), item.away(), item.startsAt(),
                    market.phase(), state, market.closesAt(), state == MarketState.OPEN, listScore(row));
        }).toList();
    }

    private static FixtureSummary.@Nullable Score listScore(MatchRepository.ListState row) {
        if (row.market().fixtureResult() instanceof FixtureResult.Final result) {
            return new FixtureSummary.Score(result.score().home(), result.score().away());
        }
        var score = row.score();
        return score == null || score.homeGoals() == null || score.awayGoals() == null
                ? null : new FixtureSummary.Score(score.homeGoals(), score.awayGoals());
    }

    private record CalendarFixture(BigInteger league, CalendarEntry entry) {
        FixtureCursor cursor() {
            return new FixtureCursor(entry.startsAt(), entry.fixtureId());
        }
    }

    private Map<BigInteger, String> teamNames(List<CalendarFixture> page) {
        var keys = new HashSet<TeamName>();
        for (var row : page) {
            if (row.entry().homeTeamId() != null) keys.add(new TeamName(row.entry().homeTeamId()));
            if (row.entry().awayTeamId() != null) keys.add(new TeamName(row.entry().awayTeamId()));
        }
        var names = new HashMap<BigInteger, String>();
        try {
            cache.findAll(keys).forEach((key, value) -> names.put(key.teamId(), value));
        } catch (DataAccessException unavailable) {
            // 참가자 이름은 반환할 경기에 등장한 ID만 writer에서 읽는다.
        }
        cache.recordHits(names.size());
        var missing = keys.stream().map(TeamName::teamId).filter(id -> !names.containsKey(id)).collect(Collectors.toSet());
        if (missing.isEmpty()) return names;
        cache.recordWriterFallback();
        var loaded = matches.findTeamNames(missing);
        names.putAll(loaded);
        loaded.forEach((id, name) -> store(new TeamName(id), name));
        return names;
    }

    private static FixtureSummary.@Nullable Team team(@Nullable BigInteger id, Map<BigInteger, String> names) {
        if (id == null) return null;
        var name = names.get(id);
        if (name == null) throw new IllegalStateException("경기에 저장된 참가자의 이름이 없습니다");
        return new FixtureSummary.Team(id.toString(), name);
    }

    FixtureDetail detail(FixtureId id) {
        return details.read(id, () -> readDetail(id));
    }

    private FixtureDetail readDetail(FixtureId id) {
        var row = matches.findFixtureDetail(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "FIXTURE_NOT_FOUND"));
        var current = row.currentRound();
        var market = row.market();
        var state = gate.state(market, current, row.earlierRefundsOpen(), row.writerNow());
        var snapshot = current.snapshot();
        if (snapshot != null) snapshot = immutable(new ClosedPreview(current.key()), snapshot);
        var preview = snapshot == null ? row.preview() : MatchRepository.fixturePreview(
                snapshot.standings(), snapshot.headToHead(), snapshot.lineups());
        var prices = snapshot == null ? market.prices() : snapshot.prices();
        var quote = prices.lastQuote();
        var statPal = quote != null && quote.source() instanceof MarketPrices.QuoteSource.StatPal observed ? observed : null;
        var view = new FixtureDetail.Market(current.key().roundNo(), state, prices.availability(),
                snapshot == null ? market.closesAt() : snapshot.closesAt(),
                snapshot == null ? market.closedAt() : snapshot.closedAt(), prices.basis(), odds(quote),
                statPal == null ? null : statPal.bookmakerName(), statPal == null ? null : statPal.quotedAt(),
                quote == null ? null : quote.checkedAt());
        var score = row.score();
        if (score != null) {
            var key = new LiveScore(id);
            var found = cached(key);
            if (found != null && found.phase() == market.phase()) {
                cache.recordHits(1);
                score = found.score();
            } else {
                store(key, new ScoreWithPhase(market.phase(), score));
            }
        }
        var result = market.fixtureResult();
        if (result != null) result = immutable(new MatchCacheRepository.Result(id), result);
        return new FixtureDetail(id.value().toString(), row.leagueId().toString(),
                StatPalSport.forTournament(market.identity() == null ? null : market.identity().tournamentId()).code(),
                row.home(), row.away(),
                market.kickoffAt(), market.phase(), view, preview, score, result(result));
    }

    private static Map<Side, String> odds(MarketPrices.@Nullable Quote quote) {
        if (quote == null) return Map.of();
        var values = new EnumMap<Side, String>(Side.class);
        values.put(Side.HOME, quote.home().stripTrailingZeros().toPlainString());
        if (quote.draw() != null) values.put(Side.DRAW, quote.draw().stripTrailingZeros().toPlainString());
        values.put(Side.AWAY, quote.away().stripTrailingZeros().toPlainString());
        return values;
    }

    private static FixtureDetail.@Nullable Result result(@Nullable FixtureResult result) {
        return switch (result) {
            case FixtureResult.Final f -> new FixtureDetail.Result(FixtureDetail.Decision.FINAL, FixtureDetail.Reason.NORMAL,
                    f.winner(), f.score().home(), f.score().away(), f.decidedAt());
            case FixtureResult.Voided v -> new FixtureDetail.Result(FixtureDetail.Decision.VOID,
                    FixtureDetail.Reason.valueOf(v.reason().name()), null, null, null, v.decidedAt());
            case null -> null;
        };
    }

    private <V> V immutable(Key<V> key, V fromWriter) {
        var found = cached(key);
        if (fromWriter.equals(found)) {
            cache.recordHits(1);
            return found;
        }
        store(key, fromWriter);
        return fromWriter;
    }

    private <V> @Nullable V cached(Key<V> key) {
        try {
            return cache.findAll(Set.of(key)).get(key);
        } catch (DataAccessException unavailable) {
            return null;
        }
    }

    private <V> void store(Key<V> key, V value) {
        try {
            cache.store(key, value);
        } catch (DataAccessException | JacksonException unavailable) {
            log.debug("공개 경기 캐시 저장 실패. keyType={}", key.getClass().getSimpleName());
        }
    }

    private static @Nullable FixtureCursor cursor(FixtureListQuery query, Instant start, Instant end) {
        var raw = query.cursor();
        if (raw == null) return null;
        if (raw.length() > 256 || !raw.matches("[A-Za-z0-9_-]+")) throw invalidRequest();
        try {
            var value = new String(Base64.getUrlDecoder().decode(raw), StandardCharsets.UTF_8).split("\\|", -1);
            if (value.length != 5 || !"1".equals(value[0]) || !cursorDateKey(query).equals(value[1])
                    || !Objects.toString(query.leagueId(), "").equals(value[2]) || !value[4].matches("[0-9]{1,20}")) {
                throw invalidRequest();
            }
            var time = Instant.parse(value[3]);
            var id = new BigInteger(value[4]);
            if (time.isBefore(start) || !time.isBefore(end) || time.getNano() % 1000 != 0 || !validId(id)) throw invalidRequest();
            return new FixtureCursor(time, new FixtureId(id));
        } catch (DateTimeException | IllegalArgumentException malformed) {
            throw invalidRequest();
        }
    }

    private static String encode(FixtureListQuery query, FixtureCursor cursor) {
        var value = String.join("|", "1", cursorDateKey(query), Objects.toString(query.leagueId(), ""),
                cursor.startsAt().toString(), cursor.fixtureId().value().toString());
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String cursorDateKey(FixtureListQuery query) {
        var first = query.fromDate();
        var last = query.toDate();
        return first.equals(last) ? first.toString() : first + "/" + last;
    }

    private static boolean validId(BigInteger id) {
        return id.signum() > 0 && id.compareTo(MAX_ID) <= 0;
    }

    private static ResponseStatusException invalidRequest() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
    }
}
