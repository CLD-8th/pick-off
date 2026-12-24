package io.pickoff.app.runtime.worker;

import static org.mockito.Mockito.*;

import io.pickoff.app.feed.service.FeedService;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.Phaser;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/** 실제 워커 풀에서 한 탐색과 그 탐색이 제출한 모든 수집이 끝날 때까지 기다리는 시험 Pod. */
public final class TrackedFeedPod implements AutoCloseable {
    private final ReadyWorkerPools pools = new ReadyWorkerPools();
    private final Phaser tasks = new Phaser(1);
    private final AtomicReference<Instant> now = new AtomicReference<>();
    private final FeedWorker worker;

    public TrackedFeedPod(FeedService service) {
        var clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(call -> now.get());
        var observed = mock(WorkerExecutors.class);
        when(observed.accepting()).thenAnswer(call -> pools.executors.accepting());
        when(observed.submitLookup(any(), any())).thenAnswer(call ->
                track(call.getArgument(1), task -> pools.executors.submitLookup(call.getArgument(0), task)));
        when(observed.submitCollection(any())).thenAnswer(call ->
                track(call.getArgument(0), pools.executors::submitCollection));
        worker = new FeedWorker(service, observed, clock);
    }

    private boolean track(Runnable task, Predicate<Runnable> submit) {
        tasks.register();
        boolean accepted = false;
        try {
            accepted = submit.test(() -> {
                try {
                    task.run();
                } finally {
                    tasks.arriveAndDeregister();
                }
            });
            return accepted;
        } finally {
            if (!accepted) tasks.arriveAndDeregister();
        }
    }

    public void tick(Instant time) {
        now.set(time);
        worker.tick(WorkerSchedule.liveSlot(time));
    }

    public void recoverSettlements(io.pickoff.app.prediction.service.SettlementService service) {
        new SettlementWorker(service, pools.executors).recover(SettlementWorker.Trigger.STARTUP);
    }

    public void recover(Instant time) {
        now.set(time);
        worker.recover(time);
    }

    public void awaitIdle() throws InterruptedException, TimeoutException {
        tasks.awaitAdvanceInterruptibly(tasks.arrive(), 20, TimeUnit.SECONDS);
    }

    @Override
    public void close() {
        pools.close();
    }
}
