package io.pickoff.app.match.repository;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.pickoff.app.common.cache.CacheEpochProperties;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.match.CalendarEntry;
import io.pickoff.app.match.FixtureResult;
import io.pickoff.app.match.ManualFixtureRegistered;
import io.pickoff.app.match.MarketPrices.QuoteSource;
import io.pickoff.app.match.ObservedFixture.Phase;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.RoundSnapshot;
import io.pickoff.app.match.dto.FixtureDetail.Score;
import io.pickoff.app.match.dto.LeagueList;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class MatchCacheRepository {
    private static final Logger log = LoggerFactory.getLogger(MatchCacheRepository.class);
    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    private static final BigInteger MAX_ID = new BigInteger("18446744073709551615");
    private static final JsonMapper JSON = JsonMapper.builder()
            .addMixIn(QuoteSource.class, CachedQuoteSource.class)
            .addMixIn(FixtureResult.class, CachedResult.class)
            .build();

    private final StringRedisTemplate redis;
    private final CacheEpochProperties epochs;
    private final Counter cacheHits;
    private final Counter writerFallbacks;

    public MatchCacheRepository(StringRedisTemplate redis, CacheEpochProperties epochs, MeterRegistry meters) {
        this.redis = redis;
        this.epochs = epochs;
        this.cacheHits = meters.counter("pickoff.fixture.cache.hits");
        this.writerFallbacks = meters.counter("pickoff.fixture.db.fallbacks");
    }

    public void recordHits(int keys) {
        if (keys > 0) cacheHits.increment(keys);
    }

    public void recordWriterFallback() {
        writerFallbacks.increment();
    }

    public sealed interface Key<V> {}
    public record ActiveLeagues() implements Key<LeagueList> {}
    public record Calendar(BigInteger leagueId, LocalDate kstDate) implements Key<List<CalendarEntry>> {
        public static Calendar of(BigInteger leagueId, Instant startsAt) {
            return new Calendar(leagueId, startsAt.atZone(KST).toLocalDate());
        }
    }
    public record LeagueName(BigInteger leagueId) implements Key<String> {}
    public record TeamName(BigInteger teamId) implements Key<String> {}
    public record LiveScore(FixtureId fixtureId) implements Key<ScoreWithPhase> {}
    public record ClosedPreview(RoundKey round) implements Key<RoundSnapshot> {}
    public record Result(FixtureId fixtureId) implements Key<FixtureResult> {}
    public record ScoreWithPhase(Phase phase, Score score) {}

    @TransactionalEventListener
    public void evictManualRegistration(ManualFixtureRegistered registered) {
        var calendar = Calendar.of(registered.leagueId(), registered.startsAt());
        evictPublicKeys(registered.leagueCreated() ? Set.of(calendar, new ActiveLeagues()) : Set.of(calendar));
    }

    public <V, K extends Key<V>> Map<K, V> findAll(Set<K> keys) {
        if (keys.isEmpty()) return Map.of();
        var ordered = List.copyOf(keys);
        var values = redis.opsForValue().multiGet(ordered.stream().map(this::name).toList());
        if (values == null) return Map.of();
        var found = new HashMap<K, V>();
        for (int i = 0; i < values.size(); i++) {
            var raw = values.get(i);
            if (raw == null) continue;
            var key = ordered.get(i);
            var value = decode(key, raw);
            if (value != null) found.put(key, value);
        }
        return Map.copyOf(found);
    }

    public <V> void store(Key<V> key, V value) {
        int ttl = switch (key) {
            case ActiveLeagues ignored -> 60;
            case Calendar ignored -> ((List<?>) value).isEmpty() ? 15 : 60;
            case LeagueName ignored -> 120;
            case TeamName ignored -> 120;
            case LiveScore ignored -> 15;
            case ClosedPreview ignored -> 21600;
            case Result ignored -> 21600;
        };
        redis.opsForValue().set(name(key), JSON.writeValueAsString(value), Duration.ofSeconds(ttl));
    }

    public void evict(Set<? extends Key<?>> keys) {
        if (!keys.isEmpty()) redis.delete(keys.stream().map(this::name).toList());
    }

    public void evictAfterCommit(Set<? extends Key<?>> keys) {
        if (keys.isEmpty()) return;
        var committedKeys = Set.copyOf(keys);
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    evictPublicKeys(committedKeys);
                }
            });
        } else {
            evictPublicKeys(committedKeys);
        }
    }

    private void evictPublicKeys(Set<? extends Key<?>> keys) {
        try {
            evict(keys);
        } catch (DataAccessException unavailable) {
            log.warn("공개 경기 캐시 삭제 실패. keyCount={}", keys.size());
        }
    }

    private String name(Key<?> key) {
        var tail = switch (key) {
            case ActiveLeagues ignored -> "leagues:active";
            case Calendar c -> "calendar:" + c.leagueId() + ":" + c.kstDate();
            case LeagueName l -> "league:" + l.leagueId();
            case TeamName t -> "team:" + t.teamId();
            case LiveScore s -> "score:" + s.fixtureId().value();
            case ClosedPreview p -> "closed-preview:" + p.round().fixtureId().value() + ":" + p.round().roundNo();
            case Result r -> "result:" + r.fixtureId().value();
        };
        return "public:" + epochs.publicEpoch() + ":" + tail;
    }

    @SuppressWarnings("unchecked")
    private static <V> @Nullable V decode(Key<V> key, String raw) {
        try {
            return (V) switch (key) {
                case ActiveLeagues ignored -> activeLeagues(raw);
                case Calendar c -> calendar(c, raw);
                case LeagueName ignored -> cachedName(raw);
                case TeamName ignored -> cachedName(raw);
                case LiveScore ignored -> liveScore(raw);
                case ClosedPreview p -> closedPreview(p, raw);
                case Result ignored -> result(raw);
            };
        } catch (JacksonException | IllegalArgumentException invalid) {
            return null;
        }
    }

    private static @Nullable LeagueList activeLeagues(String raw) {
        var list = JSON.readValue(raw, LeagueList.class);
        if (list == null || list.items() == null) return null;
        var previous = BigInteger.ZERO;
        for (var league : list.items()) {
            if (league == null || league.leagueId() == null || !league.leagueId().matches("[0-9]{1,20}")
                    || league.name() == null || league.name().isBlank() || league.sportCode() == null) return null;
            var id = new BigInteger(league.leagueId());
            if (id.compareTo(previous) <= 0 || id.compareTo(MAX_ID) > 0) return null;
            previous = id;
        }
        return list;
    }

    private static @Nullable List<CalendarEntry> calendar(Calendar key, String raw) {
        var entries = JSON.readValue(raw, new TypeReference<List<CalendarEntry>>() {});
        if (entries == null) return null;
        var ids = new HashSet<FixtureId>();
        for (var entry : entries) {
            if (entry == null || entry.fixtureId() == null || !validId(entry.fixtureId().value())
                    || !ids.add(entry.fixtureId()) || entry.phase() == null || entry.startsAt() == null
                    || !entry.startsAt().atZone(KST).toLocalDate().equals(key.kstDate())
                    || entry.homeTeamId() != null && !validId(entry.homeTeamId())
                    || entry.awayTeamId() != null && !validId(entry.awayTeamId())) return null;
        }
        return List.copyOf(entries);
    }

    private static @Nullable String cachedName(String raw) {
        var value = JSON.readTree(raw);
        return value.isString() && !value.asString().isBlank() ? value.asString() : null;
    }

    private static @Nullable ScoreWithPhase liveScore(String raw) {
        var score = JSON.readValue(raw, ScoreWithPhase.class);
        return score != null && score.phase() != null && score.score() != null
                && (score.score().homeGoals() != null || score.score().awayGoals() != null)
                && goalsValid(score.score().homeGoals()) && goalsValid(score.score().awayGoals()) ? score : null;
    }

    private static @Nullable RoundSnapshot closedPreview(ClosedPreview key, String raw) {
        var snapshot = JSON.readValue(raw, RoundSnapshot.class);
        return snapshot != null && key.round().equals(snapshot.round()) && snapshot.closedAt() != null
                && snapshot.prices() != null && snapshot.prices().availability() != null && snapshot.prices().basis() != null
                ? snapshot : null;
    }

    private static @Nullable FixtureResult result(String raw) {
        return switch (JSON.readValue(raw, FixtureResult.class)) {
            case FixtureResult.Final f -> f.decidedAt() != null && f.score() != null && f.winner() != null ? f : null;
            case FixtureResult.Voided v -> v.decidedAt() != null && v.reason() != null ? v : null;
            case null -> null;
        };
    }

    private static boolean goalsValid(@Nullable Integer goals) {
        return goals == null || (goals >= 0 && goals <= 65535);
    }

    private static boolean validId(@Nullable BigInteger id) {
        return id != null && id.signum() > 0 && id.compareTo(MAX_ID) <= 0;
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "source")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = QuoteSource.StatPal.class, name = "STATPAL"),
            @JsonSubTypes.Type(value = QuoteSource.Manual.class, name = "MANUAL")
    })
    private interface CachedQuoteSource {}

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "decision")
    @JsonSubTypes({
            @JsonSubTypes.Type(value = FixtureResult.Final.class, name = "FINAL"),
            @JsonSubTypes.Type(value = FixtureResult.Voided.class, name = "VOID")
    })
    private interface CachedResult {}
}
