package io.pickoff.app.feed.repository;

import io.pickoff.app.feed.FeedJob;
import io.pickoff.app.feed.FeedProperties;
import io.pickoff.app.feed.FeedScope;
import io.pickoff.app.match.CollectionTargets.PreviewReservation;
import io.pickoff.app.feed.SharedFeed;
import io.pickoff.app.match.ObservedFixture;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Repository;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class FeedCacheRepository {
    private static final JsonMapper JSON = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private static final RedisScript<String> CLAIM = script("claim", String.class);
    private static final RedisScript<Long> MAY_SEND = script("may-send", Long.class);
    private static final RedisScript<Long> FINISH = script("finish", Long.class);
    private static final RedisScript<Long> RELEASE = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
            return 0
            """, Long.class);
    private static final RedisScript<List> READ = new DefaultRedisScript<>("""
            local body = nil
            if redis.call('PTTL',KEYS[2]) > 0 then body = redis.call('GET',KEYS[2]) end
            if not body or string.sub(body,1,1) ~= '{' then
                if redis.call('PTTL',KEYS[1]) <= 0 then return {} end
                body = redis.call('GET',KEYS[1])
            end
            if not body then return {} end
            local t = redis.call('TIME')
            return {body, t[1] * 1000 + math.floor(t[2] / 1000)}
            """, List.class);
    private static final RedisScript<Long> EMBLEM_START = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end
            if redis.call('SET', KEYS[2], '1', 'NX', 'EX', '2') then return 1 end
            return 0
            """, Long.class);
    private static final RedisScript<Long> EMBLEM_DEFER = new DefaultRedisScript<>("""
            if redis.call('PTTL', KEYS[1]) < tonumber(ARGV[1]) then
                redis.call('SET', KEYS[1], '1', 'PX', ARGV[1])
            end
            return 1
            """, Long.class);
    private final StringRedisTemplate redis;
    private final String prefix;
    private final FeedAccountLimits account;
    private final String emblemRate;

    public FeedCacheRepository(StringRedisTemplate redis, FeedProperties settings, @Value("${pickoff.serve.site}") String site) {
        this.redis = redis;
        String accountPrefix = "src:{" + FeedCacheKeys.part(settings.accountAlias()) + "}:";
        prefix = accountPrefix + FeedCacheKeys.part(settings.sourceEpoch()) + ":";
        account = new FeedAccountLimits(redis, accountPrefix, site);
        emblemRate = accountPrefix + "team-emblem:rate";
    }

    public boolean tryStartTeamEmblemDownload() {
        return Long.valueOf(1).equals(redis.execute(EMBLEM_START, List.of(account.authBlock, emblemRate)));
    }

    public void deferTeamEmblemDownloads(Duration wait) {
        redis.execute(EMBLEM_DEFER, List.of(emblemRate), Long.toString(wait.toMillis()));
    }

    public boolean reserveLeagueEmblem(String league, BigInteger teamId, Duration delay) {
        return Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(leagueEmblemKey(league, teamId), "1", delay));
    }

    public void deferLeagueEmblem(String league, BigInteger teamId, Duration delay) {
        redis.expire(leagueEmblemKey(league, teamId), delay);
    }

    private String leagueEmblemKey(String league, BigInteger teamId) {
        return prefix + "team-emblem:" + league + ":" + teamId;
    }

    static <T> RedisScript<T> script(String name, Class<T> type) {
        return RedisScript.of(new ClassPathResource("feed/" + name + ".lua"), type);
    }

    public Optional<SharedFeed> findReusable(FeedJob job) {
        var keys = FeedCacheKeys.of(prefix, job);
        List<?> pair = redis.execute(READ, List.of(keys.raw(),keys.done()));
        if (pair.isEmpty()) return Optional.empty();
        Stored stored;
        try {
            stored = JSON.readValue((String) pair.getFirst(), Stored.class);
        } catch (JacksonException unreadable) {
            return Optional.empty();
        }
        if (stored == null || !keys.raw().equals(stored.key())) return Optional.empty();
        var data = stored.data();
        var raw = new SharedFeed(job.scope(), stored.slot(), stored.request(), stored.status(),
                data == null || data.isNull() ? null : data);
        Instant now = Instant.ofEpochMilli((Long) pair.getLast());
        return keys.reusable(job, raw, now) ? Optional.of(raw) : Optional.empty();
    }

    public Claim acquire(FeedJob job, String token) {
        if (account.locallyBlocked()) return Claim.AUTH_BLOCKED;
        var keys = FeedCacheKeys.of(prefix, job);
        String result = redis.execute(CLAIM, gateKeys(keys), token, millis(keys.slot()), millis(keys.slotEnd()),
                job.scope().bulk() ? "100000" : "10000");
        return Claim.valueOf(result);
    }

    public SendPermission sendPermission(FeedJob job, String token) {
        if (account.locallyBlocked()) return SendPermission.DEFERRED;
        var keys = FeedCacheKeys.of(prefix, job);
        var result = redis.execute(MAY_SEND, gateKeys(keys), token, millis(keys.slot()), millis(keys.slotEnd()),
                Long.toString(FeedProperties.requestTimeout(job.scope()).toMillis()));
        if (Long.valueOf(1).equals(result)) return SendPermission.ALLOWED;
        if (Long.valueOf(2).equals(result)) return SendPermission.INSUFFICIENT_TIME;
        return SendPermission.DEFERRED;
    }

    private List<String> gateKeys(FeedCacheKeys keys) {
        return List.of(keys.lease(), keys.done(), account.authBlock, account.cooldown);
    }

    public boolean completeIfOwned(FeedJob job, String token, SharedFeed raw) {
        var keys = FeedCacheKeys.of(prefix, job);
        if (!job.scope().equals(raw.scope()) || !job.slotUtc().equals(raw.slotUtc()) || !keys.matchesOrigin(raw)) {
            throw new IllegalArgumentException("원 GET의 범위·슬롯·상태가 수집 작업과 다릅니다");
        }
        String encoded = JSON.writeValueAsString(new Stored(keys.raw(), raw.slotUtc(), raw.request(), raw.sourceStatus(), raw.data()));
        String status = raw.sourceStatus()!=404 ? "ok" : job.scope() instanceof FeedScope.Detail ? "detail_404" : "preview_404";
        String receipt = JSON.writeValueAsString(new Stored(keys.raw(),raw.slotUtc(),raw.request(),raw.sourceStatus(),null));
        return finish(keys, token, status, millis(keys.rawUntil(raw)), encoded, millis(raw.request().startedAt()), receipt, proofUntil(job));
    }

    public boolean failIfOwned(FeedJob job, String token) {
        return finish(FeedCacheKeys.of(prefix, job), token, "error", "0", "", "0", "error", proofUntil(job));
    }

    private boolean finish(FeedCacheKeys keys, String token, String status, String expires, String data, String started,
                           String receipt, Instant proofUntil) {
        return redis.execute(FINISH, List.of(keys.lease(), keys.done(), keys.raw(), account.rateState, account.cooldown,
                        keys.done()+":received"), token, status, millis(keys.slotEnd()), expires, data,
                keys.retainForPublication() ? "1" : "0", started, millis(keys.slot()), receipt, millis(proofUntil)) == 1;
    }

    private static Instant proofUntil(FeedJob job) {
        if (!(job.scope() instanceof FeedScope.Lineups)) return Instant.EPOCH;
        return job.targets().stream().map(t -> (PreviewReservation)t.reservation()).map(r -> {
            long end = switch (r.stage()) {
                case PREVIEW_2H -> 3600;
                case PREVIEW_1H -> 1800;
                default -> 300;
            };
            return r.kickoffAt().minusSeconds(end);
        }).max(Instant::compareTo).orElse(Instant.EPOCH);
    }

    public record LineupReceipt(int status, ObservedFixture.@Nullable Request request) {}

    public Optional<LineupReceipt> lineupReceipt(FeedJob original) {
        var keys = FeedCacheKeys.of(prefix,original);
        String encoded = redis.opsForValue().get(keys.done()+":received");
        if (encoded==null) return Optional.empty();
        if ("error".equals(encoded)) return Optional.of(new LineupReceipt(0,null));
        var record = JSON.readValue(encoded,Stored.class);
        if (!keys.raw().equals(record.key()) || !keys.slot().equals(record.slot()) || record.request()==null
                || record.request().endpoint()!=ObservedFixture.Endpoint.LINEUPS || record.request().requestId()==null
                || record.request().startedAt()==null || record.request().checkedAt()==null
                || record.request().startedAt().isBefore(keys.slot()) || record.request().checkedAt().isBefore(record.request().startedAt())
                || !record.request().checkedAt().isBefore(keys.slotEnd()) || (record.status()!=200 && record.status()!=404))
            throw new IllegalStateException("선발 원 GET 수신 기록 불일치");
        return Optional.of(new LineupReceipt(record.status(),record.request()));
    }

    public void releaseIfOwned(FeedJob job, String token) {
        redis.execute(RELEASE, List.of(FeedCacheKeys.of(prefix, job).lease()), token);
    }

    public boolean hasCompletion(FeedJob job) {
        return redis.hasKey(FeedCacheKeys.of(prefix, job).done());
    }

    public void extendAccountCooldown(Instant retryAt) {
        account.extend(retryAt);
    }

    public void recordRateLimit(String requestId, Instant receivedAt, @Nullable String retryAfter) {
        account.rateLimited(requestId, receivedAt, retryAfter);
    }

    public void blockUnauthorizedSoccer() {
        account.blockUnauthorized();
    }

    private static String millis(Instant time) { return Long.toString(time.toEpochMilli()); }

    private record Stored(String key, Instant slot, ObservedFixture.Request request, int status, @Nullable JsonNode data) {}
    public enum Claim { ACQUIRED, DONE, COOLDOWN, BUSY, AUTH_BLOCKED, EXPIRED }
    public enum SendPermission { ALLOWED, DEFERRED, INSUFFICIENT_TIME }
}
