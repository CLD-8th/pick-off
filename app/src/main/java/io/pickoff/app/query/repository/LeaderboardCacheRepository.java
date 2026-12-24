package io.pickoff.app.query.repository;

import io.pickoff.app.common.cache.CacheEpochProperties;
import io.pickoff.app.query.dto.LeaderboardView;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class LeaderboardCacheRepository {
    private static final Duration TTL = Duration.ofSeconds(30);
    private static final Pattern SCORE = Pattern.compile("0|[1-9][0-9]*");
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .build();

    private final StringRedisTemplate redis;
    private final String key;

    public LeaderboardCacheRepository(StringRedisTemplate redis, CacheEpochProperties epochs) {
        this.redis = redis;
        this.key = "public:" + epochs.publicEpoch() + ":rank:score:100";
    }

    public Optional<LeaderboardView> findTop100() {
        try {
            String encoded = redis.opsForValue().get(key);
            if (encoded == null) return Optional.empty();
            return decode(JSON.readTree(encoded));
        } catch (DataAccessException | JacksonException | DateTimeParseException unreadable) {
            return Optional.empty();
        }
    }

    public void store(LeaderboardView snapshot) {
        try {
            redis.opsForValue().set(key, JSON.writeValueAsString(snapshot), TTL);
        } catch (DataAccessException | JacksonException unavailable) {
            // The writer snapshot remains usable.
        }
    }

    private static Optional<LeaderboardView> decode(@Nullable JsonNode value) {
        if (value == null || !value.isObject() || value.size() != 2) return Optional.empty();
        var asOf = value.path("asOf");
        var items = value.path("items");
        if (!asOf.isString() || !items.isArray() || items.size() > 100) return Optional.empty();

        var entries = new ArrayList<LeaderboardView.Entry>(items.size());
        for (int index = 0; index < items.size(); index++) {
            var entry = items.get(index);
            var rank = entry.path("rank");
            var nickname = entry.path("nickname");
            var score = entry.path("score");
            int expectedRank = index + 1;
            if (!entry.isObject() || entry.size() != 3 || !rank.isInt() || rank.asInt() != expectedRank
                    || !nickname.isString() || !score.isString()
                    || !SCORE.matcher(score.asString()).matches()) {
                return Optional.empty();
            }
            entries.add(new LeaderboardView.Entry(expectedRank, nickname.asString(), score.asString()));
        }
        return Optional.of(new LeaderboardView(Instant.parse(asOf.asString()), List.copyOf(entries)));
    }
}
