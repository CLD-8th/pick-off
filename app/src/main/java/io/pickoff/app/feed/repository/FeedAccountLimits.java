package io.pickoff.app.feed.repository;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;

/** 계정 차단과 대기는 호출 세대 및 개별 요청의 전송 권한과 독립적이다. */
final class FeedAccountLimits {
    private static final Logger log = LoggerFactory.getLogger(FeedAccountLimits.class);
    private static final RedisScript<Long> RATE = FeedCacheRepository.script("rate-limit", Long.class);
    private static final long LAST_MILLIS = Instant.parse("9999-12-31T23:59:59.999Z").toEpochMilli();
    final String authBlock;
    final String cooldown;
    final String rateState;
    private final String account;
    private final String site;
    private final StringRedisTemplate redis;
    private boolean authUnconfirmed;
    private final Map<String, RateLimit> pending = new LinkedHashMap<>();

    FeedAccountLimits(StringRedisTemplate redis, String account, String site) {
        this.redis = redis;
        this.account = account;
        this.site = site;
        // 구버전 축구 워커와도 같은 계정의 401 차단을 공유한다.
        authBlock = account + "auth-block:soccer";
        cooldown = account + "cooldown";
        rateState = account + "rate-state";
    }

    synchronized void blockUnauthorized() {
        authUnconfirmed = true;
        try {
            redis.opsForValue().set(authBlock, "1");
            authUnconfirmed = false;
        } catch (DataAccessException uncertain) {
            try {
                if ("1".equals(redis.opsForValue().get(authBlock))) {
                    authUnconfirmed = false;
                    return;
                }
            } catch (DataAccessException unavailable) {
                // 접근 복구 뒤에도 운영자가 남긴 표식을 실제 확인할 때까지 로컬 보류를 유지한다.
            }
            log.error("StatPal 401 차단 공유 미확인. 다른 환경의 신규 StatPal GET을 중단하고 양쪽을 확인하세요. site={} account={} at={}",
                    site, account, Instant.now());
        }
    }

    synchronized boolean locallyBlocked() {
        if (authUnconfirmed) {
            if ("1".equals(redis.opsForValue().get(authBlock))) authUnconfirmed = false;
            return true;
        }
        // 쓰기 응답을 잃은 429는 같은 GET ID로 확인한 뒤에만 신규 전송을 허용한다.
        var events = pending.values().iterator();
        while (events.hasNext()) {
            store(events.next());
            events.remove();
        }
        return false;
    }

    synchronized void rateLimited(String requestId, Instant receivedAt, @Nullable String header) {
        RateLimit event = RateLimit.from(requestId, receivedAt, header);
        pending.putIfAbsent(requestId, event);
        store(pending.get(requestId));
        pending.remove(requestId);
    }

    void extend(Instant deadline) {
        redis.execute(RATE, List.of(cooldown, rateState, rateState), "extend",
                Long.toString(deadline.toEpochMilli()), "0");
    }

    private void store(RateLimit event) {
        long elapsed = Math.max(0, Duration.between(event.receivedAt(), Instant.now()).toMillis());
        redis.execute(RATE, List.of(cooldown, rateState, account + "rate-event:" + FeedCacheKeys.part(event.id())),
                event.kind(), Long.toString(event.value()), Long.toString(elapsed));
    }

    private record RateLimit(String id, Instant receivedAt, String kind, long value) {
        static RateLimit from(String id, Instant at, @Nullable String header) {
            if (header != null) {
                String value = header.strip();
                if (value.matches("[0-9]+")) {
                    try {
                        long seconds = Long.parseLong(value);
                        return new RateLimit(id, at, "delay", Math.min(seconds, LAST_MILLIS / 1000) * 1000);
                    } catch (NumberFormatException overflow) {
                        return new RateLimit(id, at, "absolute", LAST_MILLIS);
                    }
                }
                var headers = new HttpHeaders();
                headers.set(HttpHeaders.RETRY_AFTER, value);
                try {
                    long deadline = headers.getFirstDate(HttpHeaders.RETRY_AFTER);
                    if (deadline >= 0) return new RateLimit(id, at, "absolute", deadline);
                } catch (IllegalArgumentException invalidDate) {
                    // 해석할 수 없는 헤더도 누락된 경우와 같은 대기 정책을 쓴다.
                }
            }
            return new RateLimit(id, at, "fallback", 0);
        }
    }
}
