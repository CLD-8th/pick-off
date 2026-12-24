package io.pickoff.app.match.service;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.pickoff.app.common.db.DatabaseBusyException;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.match.CalendarEntry;
import io.pickoff.app.match.FixtureMarket;
import io.pickoff.app.match.MarketPrices;
import io.pickoff.app.match.MarketState;
import io.pickoff.app.match.ObservedFixture.Phase;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.RoundState;
import io.pickoff.app.match.dto.FixtureListQuery;
import io.pickoff.app.match.dto.FixtureSummary;
import io.pickoff.app.match.dto.LeagueList;
import io.pickoff.app.match.repository.MatchCacheRepository;
import io.pickoff.app.match.repository.MatchCacheRepository.ActiveLeagues;
import io.pickoff.app.match.repository.MatchRepository;
import io.pickoff.app.match.repository.RoundRepository;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class PublicFixtureReadsTest {
    private static final FixtureId FIRST = new FixtureId(BigInteger.ONE);
    private final MatchRepository writer = mock(MatchRepository.class);
    private final MatchCacheRepository cache = mock(MatchCacheRepository.class);
    private final PublicFixtures fixtures = new PublicFixtures(writer, cache, new MatchGate(writer, mock(RoundRepository.class)));

    @Test
    void overlappingDetailsShareOneReadAndLaterRequestsCheckTheWriterAgain() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(writer.findFixtureDetail(FIRST)).thenAnswer(call -> {
            started.countDown();
            assertTrue(release.await(5, SECONDS));
            return Optional.of(detail(Phase.SCHEDULED, 1));
        });
        var first = start(() -> fixtures.detail(FIRST));
        try {
            assertTrue(started.await(3, SECONDS));
            var second = start(() -> fixtures.detail(FIRST));
            awaitBlocked(second);
            verify(writer).findFixtureDetail(FIRST);
            release.countDown();
            assertEquals(first.task().get(3, SECONDS), second.task().get(3, SECONDS));
            assertEquals(MarketState.WAITING, first.task().get().market().state());
        } finally {
            release.countDown();
        }
        doReturn(Optional.of(detail(Phase.LIVE, 2))).when(writer).findFixtureDetail(FIRST);
        var updated = fixtures.detail(FIRST);
        assertEquals(2, updated.market().roundNo());
        assertEquals(MarketState.CLOSED, updated.market().state());
        verify(writer, times(2)).findFixtureDetail(FIRST);
    }

    @Test
    void aBusyDetailReadIsSharedOnlyUntilItFails() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(writer.findFixtureDetail(FIRST)).thenAnswer(call -> {
            started.countDown();
            assertTrue(release.await(5, SECONDS));
            throw new DatabaseBusyException();
        });
        var first = start(() -> fixtures.detail(FIRST));
        try {
            assertTrue(started.await(3, SECONDS));
            var second = start(() -> fixtures.detail(FIRST));
            awaitBlocked(second);
            verify(writer).findFixtureDetail(FIRST);
            release.countDown();
            for (var read : List.of(first, second)) {
                assertInstanceOf(DatabaseBusyException.class,
                        assertThrows(ExecutionException.class, () -> read.task().get(3, SECONDS)).getCause());
            }
        } finally {
            release.countDown();
        }
        doReturn(Optional.of(detail(Phase.SCHEDULED, 1))).when(writer).findFixtureDetail(FIRST);
        assertEquals("1", fixtures.detail(FIRST).fixtureId());
        verify(writer, times(2)).findFixtureDetail(FIRST);
    }

    @Test
    void overlappingPagesWithTheSameQueryShareTheDatabaseRead() throws Exception {
        cachedLeague();
        var day = LocalDate.of(2026, 12, 17);
        var query = new FixtureListQuery(day, day.plusDays(1), null, null, 20);
        var summary = new FixtureSummary("1", "1", null, null, Instant.parse("2026-12-17T11:00:00Z"), Phase.SCHEDULED);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(writer.findFixtures(any(), any(), isNull(), isNull(), eq(21))).thenAnswer(call -> {
            started.countDown();
            assertTrue(release.await(5, SECONDS));
            return List.of(summary);
        });
        var first = start(() -> fixtures.list(query));
        try {
            assertTrue(started.await(3, SECONDS));
            var second = start(() -> fixtures.list(query));
            awaitBlocked(second);
            verify(writer).findFixtures(any(), any(), isNull(), isNull(), eq(21));
            release.countDown();
            assertEquals(first.task().get(3, SECONDS), second.task().get(3, SECONDS));
            assertEquals(List.of(summary), first.task().get().items());
        } finally {
            release.countDown();
        }
    }

    @Test
    void differentPageSizesShareOneMissingCalendarAndKeepTheirOwnCursors() throws Exception {
        cachedLeague();
        var day = LocalDate.now(PublicFixtures.KST).plusDays(2);
        var kickoff = day.atTime(10, 0).atZone(PublicFixtures.KST).toInstant();
        var entries = List.of(new CalendarEntry(FIRST, kickoff, null, null, Phase.SCHEDULED),
                new CalendarEntry(new FixtureId(BigInteger.TWO), kickoff.plusSeconds(60), null, null, Phase.SCHEDULED));
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(writer.findLeagueDays(eq(List.of(BigInteger.ONE)), any(), any())).thenAnswer(call -> {
            started.countDown();
            assertTrue(release.await(5, SECONDS));
            return Map.of(BigInteger.ONE, entries);
        });
        var first = start(() -> fixtures.list(new FixtureListQuery(day, null, null, 1)));
        try {
            assertTrue(started.await(3, SECONDS));
            var second = start(() -> fixtures.list(new FixtureListQuery(day, BigInteger.ONE, null, 2)));
            awaitBlocked(second);
            verify(writer).findLeagueDays(eq(List.of(BigInteger.ONE)), any(), any());
            release.countDown();
            var shortPage = first.task().get(3, SECONDS);
            var longPage = second.task().get(3, SECONDS);
            assertEquals(List.of("1"), shortPage.items().stream().map(FixtureSummary::fixtureId).toList());
            assertNotNull(shortPage.nextCursor());
            assertEquals(List.of("1", "2"), longPage.items().stream().map(FixtureSummary::fixtureId).toList());
            assertNull(longPage.nextCursor());
        } finally {
            release.countDown();
        }
    }

    @Test
    void differentDateRangesShareLiveStateWhenTheirPagesContainTheSameGames() throws Exception {
        cachedLeague();
        var day = LocalDate.of(2026, 12, 17);
        var summary = new FixtureSummary("1", "1", null, null, Instant.parse("2026-12-17T11:00:00Z"), Phase.SCHEDULED);
        when(writer.findFixtures(any(), any(), isNull(), isNull(), eq(21))).thenReturn(List.of(summary));
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(writer.findFixtureListStates(List.of(FIRST))).thenAnswer(call -> {
            started.countDown();
            assertTrue(release.await(5, SECONDS));
            return Map.of();
        });
        var first = start(() -> fixtures.list(new FixtureListQuery(day, day.plusDays(1), null, null, 20)));
        try {
            assertTrue(started.await(3, SECONDS));
            var second = start(() -> fixtures.list(new FixtureListQuery(day, day.plusDays(2), null, null, 20)));
            awaitBlocked(second);
            verify(writer).findFixtureListStates(List.of(FIRST));
            release.countDown();
            assertEquals(first.task().get(3, SECONDS), second.task().get(3, SECONDS));
        } finally {
            release.countDown();
        }
        verify(writer, times(2)).findFixtures(any(), any(), isNull(), isNull(), eq(21));
    }

    private void cachedLeague() {
        var key = new ActiveLeagues();
        when(cache.findAll(Set.of(key))).thenReturn(Map.of(key,
                new LeagueList(List.of(new LeagueList.League("1", "Premier League", "soccer")))));
    }

    private static MatchRepository.DetailRow detail(Phase phase, long roundNo) {
        var round = new RoundKey(FIRST, roundNo);
        var now = Instant.parse("2026-12-17T00:00:00Z");
        var kickoff = now.plusSeconds(3600);
        var prices = new MarketPrices(MarketPrices.SelectionRule.THREE_WAY, MarketPrices.Basis.REGULATION,
                MarketPrices.Availability.WAITING, null, null);
        var market = new FixtureMarket(round, FixtureMarket.Origin.MANUAL, null, true, null, phase, now,
                null, kickoff, kickoff.minusSeconds(300), null, null, null, null, prices);
        var state = new RoundState(round, kickoff, now, null, null, null, null, null);
        return new MatchRepository.DetailRow(BigInteger.ONE, null, null, market, state, false, now,
                MatchRepository.fixturePreview(null, null, null), null);
    }

    private record Read<T>(FutureTask<T> task, Thread thread) {}

    private static <T> Read<T> start(Supplier<T> operation) {
        var task = new FutureTask<>(operation::get);
        return new Read<>(task, Thread.ofVirtual().start(task));
    }

    private static void awaitBlocked(Read<?> read) {
        await().atMost(Duration.ofSeconds(3)).until(() -> {
            var state = read.thread().getState();
            return state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING;
        });
    }
}
