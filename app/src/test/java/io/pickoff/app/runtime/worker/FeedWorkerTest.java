package io.pickoff.app.runtime.worker;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.pickoff.app.feed.FeedJob;
import io.pickoff.app.feed.FeedScope;
import io.pickoff.app.feed.service.FeedService;
import io.pickoff.app.match.CollectionTargets;
import io.pickoff.app.match.service.MatchService;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

class FeedWorkerTest {
    private static final Instant HOUR = Instant.parse("2026-12-02T12:00:00Z");

    @Test
    void sixSchedulesSurviveSaturationAndDueHoldsRunWhileBothCollectorsWait() throws Exception {
        var feed = mock(FeedService.class);
        var schedules = IntStream.rangeClosed(1, 6).mapToObj(n -> schedule(n, HOUR)).toList();
        var nextSlot = HOUR.plusSeconds(15);
        var live = new FeedJob(new FeedScope.Live(), nextSlot, List.of());
        var peak = new AtomicInteger();
        var inflight = new AtomicInteger();
        var called = new ConcurrentLinkedQueue<FeedJob>();
        var twoRunning = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(7);
        var now = new AtomicReference<>(HOUR);
        var clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(call -> now.get());
        when(feed.findDue(HOUR)).thenReturn(schedules);
        when(feed.findDue(nextSlot)).thenReturn(Stream.concat(Stream.of(live), schedules.stream()).toList());
        when(feed.collectDue(any())).thenAnswer(call -> {
            FeedJob job = call.getArgument(0);
            called.add(job);
            peak.accumulateAndGet(inflight.incrementAndGet(), Math::max);
            twoRunning.countDown();
            try {
                assertTrue(release.await(5, SECONDS));
                if (job.equals(schedules.get(0))) throw new IllegalStateException("수집 한 건 실패");
                return FeedService.Outcome.APPLIED;
            } finally {
                inflight.decrementAndGet();
                finished.countDown();
            }
        });
        try (var pools = new ReadyWorkerPools()) {
            var worker = new FeedWorker(feed, pools.executors, clock);
            try {
                worker.tick(HOUR);
                assertTrue(twoRunning.await(5, SECONDS));
                now.set(nextSlot);
                worker.checkDueHolds();
                verify(feed, timeout(3000)).recoverDueHolds();
                await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
                    worker.tick(nextSlot);
                    verify(feed).findDue(nextSlot);
                });
                assertEquals(2, called.size());
            } finally {
                release.countDown();
            }
            assertTrue(finished.await(5, SECONDS));
            assertEquals(2, peak.get());
            var expected = new HashSet<>(schedules);
            expected.add(live);
            assertEquals(expected, new HashSet<>(called));
            assertEquals(expected.size(), called.size());
        }
    }

    @Test
    void waitingLiveAndHourlyWorkExpiresEvenWhenTheNextDiscoveryHasNotRun() throws Exception {
        var feed = mock(FeedService.class);
        var first = HOUR.plusSeconds(3585);
        var now = new AtomicReference<>(first);
        var clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(call -> now.get());
        var expiredLive = new FeedJob(new FeedScope.Live(), first, List.of());
        var expiredSchedule = schedule(3, HOUR);
        var after = new FeedJob(new FeedScope.Lineups("still-due"), first, List.of());
        when(feed.findDue(first)).thenReturn(List.of(schedule(1, HOUR), schedule(2, HOUR), expiredLive, expiredSchedule, after));
        var started = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var done = new CountDownLatch(1);
        when(feed.collectDue(any())).thenAnswer(call -> {
            started.countDown();
            assertTrue(release.await(5, SECONDS));
            if (after.equals(call.getArgument(0))) done.countDown();
            return FeedService.Outcome.APPLIED;
        });
        try (var pools = new ReadyWorkerPools()) {
            var worker = new FeedWorker(feed, pools.executors, clock);
            try {
                worker.tick(first);
                assertTrue(started.await(5, SECONDS));
                now.set(HOUR.plusSeconds(3600));
            } finally {
                release.countDown();
            }
            assertTrue(done.await(5, SECONDS));
            verify(feed, never()).collectDue(expiredLive);
            verify(feed, never()).collectDue(expiredSchedule);
        }
    }

    @Test
    void twoPodsRecoverTheSameCurrentSlotWithoutReplayingPastLiveSlots() throws Exception {
        var clock = Clock.fixed(HOUR.plusSeconds(14), ZoneOffset.UTC);
        var job = new FeedJob(new FeedScope.Live(), HOUR, List.of());
        var called = new CountDownLatch(2);
        var feed = mock(FeedService.class);
        doThrow(new IllegalStateException("보류 조회 실패")).when(feed).recoverDueHolds();
        when(feed.findDue(HOUR)).thenReturn(List.of(job));
        when(feed.collectDue(job)).thenAnswer(call -> {
            called.countDown();
            return FeedService.Outcome.REUSED;
        });
        try (var first = new ReadyWorkerPools(); var second = new ReadyWorkerPools()) {
            new FeedWorker(feed, first.executors, clock).recover(clock.instant());
            new FeedWorker(feed, second.executors, clock).recover(clock.instant());
            assertTrue(called.await(5, SECONDS));
            verify(feed, timeout(3000).times(2)).recoverDueHolds();
            verify(feed, times(2)).findDue(HOUR);
            verify(feed, times(2)).collectDue(job);
        }
    }

    @Test
    void rediscoveredSchedulesCannotKeepUnstartedTournamentsAtTheBackOfTheQueue() {
        var feed = mock(FeedService.class);
        var schedules = IntStream.rangeClosed(1, 6).mapToObj(id -> schedule(id, HOUR)).toList();
        when(feed.findDue(any())).thenReturn(schedules);
        when(feed.collectDue(any())).thenReturn(FeedService.Outcome.DEFERRED);
        var pod = new ManualPod(feed);
        for (int tick = 0; tick < 12; tick++) {
            pod.tick(HOUR.plusSeconds(15L * tick));
            pod.submitted.removeFirst().run();
        }
        for (var job : schedules) verify(feed, atLeastOnce()).collectDue(job);
    }

    @Test
    void leagueSchedulesAndLiveCollectionStartBeforeHistoricalDetailsDrain() {
        var feed = mock(FeedService.class);
        var live = new FeedJob(new FeedScope.Live(), HOUR, List.of());
        var nba = new FeedJob(new FeedScope.Schedule("nba"), HOUR, List.of());
        var nfl = new FeedJob(new FeedScope.Schedule("nfl"), HOUR, List.of());
        var pending = new ArrayList<>(List.of(live));
        for (int day = 1; day <= 6; day++) {
            var detail = new FeedScope.Detail("3037", LocalDate.of(2026, 10, day));
            pending.add(new FeedJob(detail, HOUR, List.of()));
        }
        pending.addAll(List.of(nba, nfl));
        when(feed.findDue(HOUR)).thenReturn(pending);
        when(feed.collectDue(any())).thenReturn(FeedService.Outcome.APPLIED);

        var pod = new ManualPod(feed);
        pod.tick(HOUR);
        pod.submitted.removeFirst().run();
        pod.submitted.removeFirst().run();
        verify(feed).collectDue(live);
        verify(feed).collectDue(nba);
        pod.submitted.removeFirst().run();
        verify(feed).collectDue(nfl);
        verify(feed, never()).collectDue(argThat(job -> job.scope() instanceof FeedScope.Detail));
    }

    @Test
    void sixLeaguesAcrossTwentyFourHoursProduce144JobsEvenWithRepeatedDiscovery() {
        var leagues = List.of("3037", "3232", "3062", "3102", "3115", "2838");
        var matches = mock(MatchService.class);
        when(matches.findCollectionTargets(any())).thenReturn(new CollectionTargets(leagues, List.of()));
        var feed = spy(new FeedService(null, null, matches));
        var collected = new ArrayList<FeedJob>();
        doAnswer(call -> {
            collected.add(call.getArgument(0));
            return FeedService.Outcome.REUSED;
        }).when(feed).collectDue(any());
        var pod = new ManualPod(feed);
        for (int hour = 0; hour < 24; hour++) {
            var slot = HOUR.plusSeconds(3600L * hour);
            pod.tick(slot);
            pod.drain();
            pod.tick(slot.plusSeconds(15));
            pod.drain();
        }
        assertEquals(144, collected.size());
        assertEquals(144, new HashSet<>(collected).size());
        for (int hour = 0; hour < 24; hour++) {
            Instant slot = HOUR.plusSeconds(3600L * hour);
            assertEquals(leagues, collected.stream().filter(job -> job.slotUtc().equals(slot))
                    .map(job -> ((FeedScope.Schedule) job.scope()).tournamentId()).toList());
        }

        var replacement = new ManualPod(feed);
        Instant afterOutage = HOUR.plusSeconds(27 * 3600L + 900);
        replacement.tick(afterOutage);
        replacement.drain();
        var recovered = collected.subList(144, collected.size());
        assertEquals(6, recovered.size());
        assertTrue(recovered.stream().allMatch(job -> job.slotUtc().equals(HOUR.plusSeconds(27 * 3600L))));
    }

    @Test
    void lateCompletionCannotOverwriteSuccessForTheNewHour() {
        var first = schedule(1, HOUR);
        var next = schedule(1, HOUR.plusSeconds(3600));
        var feed = mock(FeedService.class);
        var pod = new ManualPod(feed);
        when(feed.findDue(HOUR)).thenReturn(List.of(first));
        when(feed.findDue(next.slotUtc())).thenReturn(List.of(next));
        when(feed.findDue(next.slotUtc().plusSeconds(15))).thenReturn(List.of(next));
        when(feed.collectDue(next)).thenReturn(FeedService.Outcome.REUSED);
        when(feed.collectDue(first)).thenAnswer(call -> {
            pod.tick(next.slotUtc());
            pod.drain();
            return FeedService.Outcome.APPLIED;
        });
        pod.tick(HOUR);
        pod.drain();
        pod.tick(next.slotUtc().plusSeconds(15));
        pod.drain();
        verify(feed).collectDue(first);
        verify(feed).collectDue(next);
    }

    @Test
    void aLeagueDisabledWhileQueuedIsRemovedAtTheNextDiscovery() {
        var feed = mock(FeedService.class);
        var pod = new ManualPod(feed);
        var first = schedule(1, HOUR);
        var second = schedule(2, HOUR);
        var disabled = schedule(3, HOUR);
        when(feed.findDue(HOUR)).thenReturn(List.of(first, second, disabled));
        when(feed.findDue(HOUR.plusSeconds(15))).thenReturn(List.of(first, second));
        when(feed.collectDue(any())).thenReturn(FeedService.Outcome.APPLIED);
        pod.tick(HOUR);
        pod.tick(HOUR.plusSeconds(15));
        pod.drain();
        verify(feed).collectDue(first);
        verify(feed).collectDue(second);
        verify(feed, never()).collectDue(disabled);
    }

    private static final class ManualPod {
        final Clock clock = mock(Clock.class);
        final ArrayDeque<Runnable> submitted = new ArrayDeque<>();
        final FeedWorker worker;

        ManualPod(FeedService feed) {
            var pools = mock(WorkerExecutors.class);
            when(pools.accepting()).thenReturn(true);
            when(pools.submitLookup(any(), any())).thenAnswer(call -> {
                call.getArgument(1, Runnable.class).run();
                return true;
            });
            when(pools.submitCollection(any())).thenAnswer(call -> submitted.add(call.getArgument(0)));
            worker = new FeedWorker(feed, pools, clock);
        }

        void tick(Instant now) {
            when(clock.instant()).thenReturn(now);
            worker.tick(now);
        }

        void drain() {
            while (!submitted.isEmpty()) submitted.removeFirst().run();
        }
    }

    private static FeedJob schedule(int id, Instant hour) {
        return new FeedJob(new FeedScope.Schedule(Integer.toString(id)), hour, List.of());
    }
}
