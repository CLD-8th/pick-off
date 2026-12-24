package io.pickoff.app.runtime.worker;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.pickoff.app.feed.FeedJob;
import io.pickoff.app.feed.FeedScope;
import io.pickoff.app.feed.service.FeedService;
import io.pickoff.app.runtime.database.SettlementBacklogRepository;
import io.pickoff.app.runtime.health.ServiceInitializationHealthIndicator;
import io.pickoff.app.runtime.serve.ServeProperties;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.ContextClosedEvent;

class WorkerScheduleTest {
    @Test
    void slowDiscoveryCannotDelayTheFiveMinuteScanOrReplayExpiredLiveSlots() throws Exception {
        var first = Instant.parse("2026-12-02T12:04:30Z");
        var blocked = first.plusSeconds(15);
        var boundary = first.plusSeconds(30);
        var current = boundary.plusSeconds(15);
        var now = new AtomicReference<>(first);
        var clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(call -> now.get());
        var feed = mock(FeedService.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var expired = new FeedJob(new FeedScope.Live(), blocked, List.of());
        var live = new FeedJob(new FeedScope.Live(), current, List.of());
        when(feed.findDue(blocked)).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(15, TimeUnit.SECONDS));
            return List.of(expired);
        });
        when(feed.findDue(current)).thenReturn(List.of(live));
        var settlements = mock(SettlementWorker.class);
        var availability = mock(ApplicationAvailability.class);
        var initialization = mock(ServiceInitializationHealthIndicator.class);
        when(availability.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
        when(initialization.isReady()).thenReturn(true);
        var pools = new WorkerExecutors(availability, initialization);
        var backlog = mock(SettlementBacklogRepository.class);
        var sampling = new CountDownLatch(1);
        when(backlog.read()).thenAnswer(call -> {
            sampling.countDown();
            assertTrue(release.await(15, TimeUnit.SECONDS));
            return new SettlementBacklogRepository.Sample(0, 0);
        });
        var metrics = new WorkerMetrics(pools, backlog, new ServeProperties("onprem", "test", 9, 3, 3), Optional.empty());
        var schedule = new WorkerSchedule(new FeedWorker(feed, pools, clock), settlements, pools, metrics,
                clock, mock(ApplicationContext.class), Duration.ofSeconds(3), null, mock(TeamEmblemWorker.class));
        try {
            schedule.start();
            verify(feed, timeout(4000)).findDue(first);
            verify(feed, timeout(4000)).recoverDueHolds();
            assertTrue(sampling.await(4, TimeUnit.SECONDS));
            now.set(blocked);
            assertTrue(entered.await(4, TimeUnit.SECONDS));
            now.set(boundary);
            verify(settlements, timeout(4000)).recover(SettlementWorker.Trigger.FIVE_MINUTE_SCAN);
            verify(feed, timeout(4000).times(2)).recoverDueHolds();
            verify(backlog, times(1)).read();
            now.set(current);
            release.countDown();
            verify(feed, timeout(4000)).collectDue(live);
            verify(feed, never()).findDue(boundary);
            verify(feed, never()).collectDue(expired);
        } finally {
            release.countDown();
            schedule.stop();
        }
    }

    @Test
    void regularBacklogSamplingStaysFiveSecondsBehindTheMinuteBoundary() {
        var feed = mock(FeedWorker.class);
        var settlements = mock(SettlementWorker.class);
        var pools = mock(WorkerExecutors.class);
        var metrics = mock(WorkerMetrics.class);
        var clock = mock(Clock.class);
        var boundary = Instant.parse("2026-12-02T12:05:00Z");
        when(pools.accepting()).thenReturn(true);
        when(clock.instant()).thenReturn(boundary.minusSeconds(1), boundary,
                boundary.plusSeconds(4), boundary.plusSeconds(5), boundary.plusSeconds(5),
                boundary.plusSeconds(64), boundary.plusSeconds(65));
        var schedule = new WorkerSchedule(feed, settlements, pools, metrics,
                clock, mock(ApplicationContext.class), Duration.ZERO, null, mock(TeamEmblemWorker.class));

        schedule.tick();
        verify(metrics).requestRefresh();
        schedule.tick();
        verify(settlements).recover(SettlementWorker.Trigger.FIVE_MINUTE_SCAN);
        verify(feed).checkDueHolds();
        verify(feed).tick(boundary);
        schedule.tick();
        verify(metrics).requestRefresh();

        schedule.tick();
        schedule.tick();
        schedule.tick();
        verify(metrics, times(2)).requestRefresh();
        schedule.tick();
        verify(metrics, times(3)).requestRefresh();
    }

    @Test
    void startupRunsOnceAndAMissedFiveMinuteBoundaryOnlyScansTheCurrentSlot() {
        var feed = mock(FeedWorker.class);
        var settlements = mock(SettlementWorker.class);
        var pools = mock(WorkerExecutors.class);
        var clock = mock(Clock.class);
        var start = Instant.parse("2026-12-02T12:04:59Z");
        var metrics = mock(WorkerMetrics.class);
        var schedule = new WorkerSchedule(feed, settlements, pools, metrics, clock, mock(ApplicationContext.class), Duration.ZERO, null, mock(TeamEmblemWorker.class));
        schedule.tick();
        verifyNoInteractions(feed, settlements, clock, metrics);

        when(pools.accepting()).thenReturn(true);
        when(clock.instant()).thenReturn(start, start, start.plusSeconds(47), start.plusSeconds(54),
                start.plusSeconds(61), start.plusSeconds(66));
        doThrow(new IllegalStateException()).when(feed).checkDueHolds();
        schedule.tick();
        schedule.tick();
        schedule.tick();
        verify(metrics).requestRefresh();
        schedule.tick();
        schedule.tick();
        verify(metrics, times(2)).requestRefresh();
        schedule.tick();

        verify(feed).recover(start);
        verify(settlements).recover(SettlementWorker.Trigger.STARTUP);
        verify(settlements).recover(SettlementWorker.Trigger.FIVE_MINUTE_SCAN);
        verify(feed).checkDueHolds();
        verify(feed).tick(Instant.parse("2026-12-02T12:04:45Z"));
        verify(feed, times(2)).tick(Instant.parse("2026-12-02T12:05:45Z"));
        verify(feed, times(2)).tick(Instant.parse("2026-12-02T12:06:00Z"));
        verify(metrics, times(3)).requestRefresh();
        verifyNoMoreInteractions(feed, settlements);
    }

    @Test
    void schemaAndTrafficReadinessAreRequiredAndOnlyClosingThisContextStopsSubmissions() {
        var initialization = mock(ServiceInitializationHealthIndicator.class);
        var availability = mock(ApplicationAvailability.class);
        var context = mock(ApplicationContext.class);
        var pools = new WorkerExecutors(availability, initialization);
        var schedule = new WorkerSchedule(mock(FeedWorker.class), mock(SettlementWorker.class), pools, mock(WorkerMetrics.class),
                Clock.systemUTC(), context, Duration.ofSeconds(2), null, mock(TeamEmblemWorker.class));
        try {
            assertFalse(pools.submitCollection(() -> {}));
            pools.start(() -> {});
            when(availability.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
            assertFalse(pools.accepting());
            when(initialization.isReady()).thenReturn(true);
            schedule.onApplicationEvent(new ContextClosedEvent(mock(ApplicationContext.class)));
            assertTrue(pools.accepting());
            when(availability.getReadinessState()).thenReturn(ReadinessState.REFUSING_TRAFFIC);
            assertFalse(pools.accepting());
            when(availability.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
            schedule.onApplicationEvent(new ContextClosedEvent(context));
            assertFalse(pools.submitSettlement(() -> {}));
            assertFalse(pools.submitCollection(() -> {}));
        } finally {
            schedule.stop();
        }
    }
}
