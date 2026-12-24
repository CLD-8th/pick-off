package io.pickoff.app.runtime.worker;

import io.pickoff.app.runtime.health.ServiceInitializationHealthIndicator;
import java.time.Duration;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.stereotype.Component;

@Component
public final class WorkerExecutors {
    static final int COLLECTION_THREADS = 2;
    private static final Logger log = LoggerFactory.getLogger(WorkerExecutors.class);
    private final ApplicationAvailability availability;
    private final ServiceInitializationHealthIndicator initialization;
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("worker-schedule").factory());
    private final ThreadPoolExecutor collection = pool("feed-worker-", COLLECTION_THREADS);
    private final ThreadPoolExecutor settlement = pool("settlement-worker-", 1);
    private final ExecutorService lookups = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("worker-lookup-", 1).factory());
    private final EnumSet<Lookup> activeLookups = EnumSet.noneOf(Lookup.class);
    private volatile boolean started;
    private volatile boolean closing;

    public WorkerExecutors(ApplicationAvailability availability, ServiceInitializationHealthIndicator initialization) {
        this.availability = availability;
        this.initialization = initialization;
    }

    private static ThreadPoolExecutor pool(String name, int size) {
        return new ThreadPoolExecutor(size, size, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(size),
                Thread.ofPlatform().daemon().name(name, 1).factory());
    }

    synchronized void start(Runnable tick) {
        if (started || closing) return;
        started = true;
        timer.scheduleWithFixedDelay(tick, 0, 1, TimeUnit.SECONDS);
    }

    boolean accepting() {
        return started && !closing && initialization.isReady()
                && availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC;
    }

    boolean submitCollection(Runnable task) {
        return submit(collection, task);
    }

    boolean submitSettlement(Runnable task) {
        return submit(settlement, task);
    }

    int activeCollectors() {
        return collection.getActiveCount();
    }

    int activeSettlers() {
        return settlement.getActiveCount();
    }

    enum Lookup { FEED_DISCOVERY, DUE_HOLDS, SETTLEMENT_BACKLOG, BIG_MATCH_SCHEDULE, TEAM_EMBLEMS }

    // 각 조회는 한 건만 실행한다. 바쁜 조회의 다음 기회는 일정 스레드가 현재 시각으로 정한다.
    synchronized boolean submitLookup(Lookup kind, Runnable work) {
        if (!accepting() || !activeLookups.add(kind)) return false;
        boolean submitted = submit(lookups, () -> {
            try {
                if (accepting()) work.run();
            } catch (RuntimeException failure) {
                log.warn("{} 조회 실패 ({})", kind, failure.getClass().getSimpleName());
            } finally {
                synchronized (this) {
                    activeLookups.remove(kind);
                }
            }
        });
        if (!submitted) activeLookups.remove(kind);
        return submitted;
    }

    private boolean submit(ExecutorService executor, Runnable task) {
        if (!accepting()) return false;
        try {
            executor.execute(task);
            return true;
        } catch (RejectedExecutionException rejected) {
            return false;
        }
    }

    synchronized void stopAccepting() {
        closing = true;
        timer.shutdown();
        lookups.shutdown();
        collection.shutdown();
        settlement.shutdown();
    }

    void awaitTermination(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        var executors = List.of(timer, lookups, collection, settlement);
        try {
            for (var executor : executors) {
                executor.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            for (var executor : executors) {
                if (!executor.isTerminated()) {
                    log.warn("워커 종료 대기가 끝나 남은 작업을 중단합니다.");
                    executor.shutdownNow();
                }
            }
        }
    }
}
