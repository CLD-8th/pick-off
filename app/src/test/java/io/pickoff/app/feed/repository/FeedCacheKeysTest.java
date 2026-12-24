package io.pickoff.app.feed.repository;

import static org.junit.jupiter.api.Assertions.*;

import io.pickoff.app.feed.*;
import io.pickoff.app.match.ObservedFixture;
import java.time.*;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.json.JsonMapper;

class FeedCacheKeysTest {
    static final Instant SLOT = Instant.parse("2026-12-06T10:00:00Z");
    static final LocalDate DAY = LocalDate.of(2026, 12, 6);
    static final JsonMapper JSON = JsonMapper.builder().build();

    static Stream<Arguments> scopes() {
        return Stream.of(
                Arguments.of(new FeedScope.Schedule("3037"), ObservedFixture.Endpoint.SCHEDULE, "3037", null, 3600, false),
                Arguments.of(new FeedScope.Live(), ObservedFixture.Endpoint.LIVE, null, null, 15, false),
                Arguments.of(new FeedScope.Standings("3037", "2026"), ObservedFixture.Endpoint.STANDINGS, "3037", null, 3602, true),
                Arguments.of(new FeedScope.PrematchOdds("3037"), ObservedFixture.Endpoint.PREMATCH_ODDS, "3037", null, 1802, true),
                Arguments.of(new FeedScope.HeadToHead("a", "b", 2), ObservedFixture.Endpoint.HEAD_TO_HEAD, null, null, 86402, true),
                Arguments.of(new FeedScope.Lineups("11"), ObservedFixture.Endpoint.LINEUPS, null, null, 302, false),
                Arguments.of(new FeedScope.Detail("3037", DAY), ObservedFixture.Endpoint.DETAIL, "3037", DAY, 302, false));
    }

    @ParameterizedTest @MethodSource("scopes")
    void originalCheckedTimeAndSlotControlExpiry(FeedScope scope, ObservedFixture.Endpoint endpoint, String league,
                                                  LocalDate day, int seconds, boolean acrossSlots) {
        var job = new FeedJob(scope, SLOT, List.of());
        var keys = FeedCacheKeys.of("src:{demo}:v1:", job);
        var req = new ObservedFixture.Request(endpoint, "original", league, day, SLOT.plusSeconds(1), SLOT.plusSeconds(2), null);
        var source = new SharedFeed(scope, SLOT, req, 200, JSON.readTree("{}"));
        Instant end = SLOT.plusSeconds(seconds);
        assertEquals(end, keys.rawUntil(source));
        assertTrue(keys.reusable(job, source, end.minusNanos(1)));
        assertFalse(keys.reusable(job, source, end));
        var next = new FeedJob(scope, keys.slotEnd(), List.of());
        var nextKeys = FeedCacheKeys.of("src:{demo}:v1:", next);
        assertEquals(acrossSlots, nextKeys.reusable(next, source, next.slotUtc()));
        assertFalse(nextKeys.reusable(next, source, next.slotUtc().minusNanos(1)));
    }

    @Test void onlyDetail404ForTheRequestedCompetitionAndDayCanLackBody() {
        var scope = new FeedScope.Detail("3037", DAY);
        var job = new FeedJob(scope, SLOT, List.of());
        var keys = FeedCacheKeys.of("p:", job);
        var valid = new ObservedFixture.Request(ObservedFixture.Endpoint.DETAIL, "abc", "3037", DAY, SLOT, SLOT.plusSeconds(1), null);
        assertTrue(keys.matchesOrigin(new SharedFeed(scope, SLOT, valid, 404, null)));
        assertFalse(keys.matchesOrigin(new SharedFeed(scope, SLOT, valid, 404, JSON.readTree("{}"))));
        assertFalse(keys.matchesOrigin(new SharedFeed(scope, SLOT, valid, 200, null)));
        for (var invalid : List.of(
                new ObservedFixture.Request(ObservedFixture.Endpoint.DETAIL, "x", "3115", DAY, SLOT, SLOT, null),
                new ObservedFixture.Request(ObservedFixture.Endpoint.DETAIL, "x", "3037", DAY.plusDays(1), SLOT, SLOT, null),
                new ObservedFixture.Request(ObservedFixture.Endpoint.DETAIL, "x", "3037", DAY, SLOT.minusNanos(1), SLOT, null),
                new ObservedFixture.Request(ObservedFixture.Endpoint.DETAIL, "x", "3037", DAY, SLOT, SLOT.plusSeconds(15), null))) {
            assertFalse(keys.matchesOrigin(new SharedFeed(scope, SLOT, invalid, 404, null)));
        }
        assertThrows(IllegalArgumentException.class, () -> FeedCacheKeys.of("p:", new FeedJob(scope, SLOT.plusNanos(1), List.of())));
    }
}
