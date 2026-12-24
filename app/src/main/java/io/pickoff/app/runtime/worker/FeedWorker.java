package io.pickoff.app.runtime.worker;

import io.pickoff.app.feed.FeedJob;
import io.pickoff.app.feed.FeedScope;
import io.pickoff.app.feed.service.FeedService;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class FeedWorker {
    private static final Logger log = LoggerFactory.getLogger(FeedWorker.class);
    private final FeedService feed;
    private final WorkerExecutors executors;
    private final Clock clock;
    private final LinkedHashSet<FeedJob> pending = new LinkedHashSet<>();
    private final Set<FeedJob> active = new HashSet<>();
    private final Map<FeedScope.Schedule, Instant> publishedHours = new HashMap<>();
    private @Nullable Instant lastSubmittedSlot;

    public FeedWorker(FeedService feed, WorkerExecutors executors, Clock clock) {
        this.feed = feed;
        this.executors = executors;
        this.clock = clock;
    }

    public synchronized void tick(Instant slotUtc) {
        if (lastSubmittedSlot != null && !slotUtc.isAfter(lastSubmittedSlot)) return;
        if (executors.submitLookup(WorkerExecutors.Lookup.FEED_DISCOVERY, () -> {
            if (slotUtc.equals(WorkerSchedule.liveSlot(clock.instant()))) replacePending(feed.findDue(slotUtc));
        })) {
            lastSubmittedSlot = slotUtc;
        }
    }

    public void recover(Instant now) {
        checkDueHolds();
        tick(WorkerSchedule.liveSlot(now));
    }

    public void checkDueHolds() {
        executors.submitLookup(WorkerExecutors.Lookup.DUE_HOLDS, feed::recoverDueHolds);
    }

    private synchronized void replacePending(List<FeedJob> due) {
        if (!executors.accepting()) return;
        Instant hour = clock.instant().truncatedTo(ChronoUnit.HOURS);
        publishedHours.values().removeIf(published -> !published.equals(hour));
        var ready = due.stream().filter(this::needsCollection).toList();
        var discovered = new LinkedHashMap<FeedScope.Schedule, FeedJob>();
        for (var job : ready) {
            if (job.scope() instanceof FeedScope.Schedule scope) discovered.put(scope, job);
        }
        // 이번에도 활성인 대회만 기존 순서에 남기고, 새로 발견한 대회는 뒤에 붙인다.
        var schedules = new ArrayDeque<FeedJob>();
        for (var waiting : pending) {
            if (waiting.scope() instanceof FeedScope.Schedule scope && waiting.slotUtc().equals(hour)) {
                var latest = discovered.remove(scope);
                if (latest != null) schedules.add(latest);
            }
        }
        schedules.addAll(discovered.values());
        pending.clear();
        for (var job : ready) {
            if (job.scope() instanceof FeedScope.Schedule) {
                var waiting = schedules.pollFirst();
                if (waiting != null) pending.add(waiting);
            } else {
                pending.add(job);
            }
        }
        dispatch();
    }

    private boolean needsCollection(FeedJob job) {
        if (!isCurrent(job)) return false;
        if (job.scope() instanceof FeedScope.Schedule scope) {
            return !job.slotUtc().equals(publishedHours.get(scope))
                    && active.stream().noneMatch(running -> running.scope().equals(scope)
                            && running.slotUtc().equals(job.slotUtc()));
        }
        return !active.contains(job);
    }

    private synchronized void dispatch() {
        while (executors.accepting() && active.size() < WorkerExecutors.COLLECTION_THREADS && !pending.isEmpty()) {
            var job = nextJob();
            if (!needsCollection(job)) continue;
            active.add(job);
            if (!executors.submitCollection(() -> collect(job))) {
                active.remove(job);
                return;
            }
        }
    }

    private FeedJob nextJob() {
        // 일정 한 건을 실행할 자리를 확보한다. 다른 수집기는 기존 우선순위로 처리한다.
        if (active.stream().noneMatch(job -> job.scope() instanceof FeedScope.Schedule)) {
            var waiting = pending.iterator();
            while (waiting.hasNext()) {
                var job = waiting.next();
                if (job.scope() instanceof FeedScope.Schedule) {
                    waiting.remove();
                    return job;
                }
            }
        }
        return pending.removeFirst();
    }

    private void collect(FeedJob job) {
        FeedService.Outcome outcome = FeedService.Outcome.DEFERRED;
        try {
            if (executors.accepting() && isCurrent(job)) outcome = feed.collectDue(job);
        } catch (RuntimeException failure) {
            log.warn("{} 수집 실패 ({})", job.scope().getClass().getSimpleName(), failure.getClass().getSimpleName());
        } finally {
            synchronized (this) {
                if (job.scope() instanceof FeedScope.Schedule scope && isCurrent(job)
                        && (outcome == FeedService.Outcome.APPLIED || outcome == FeedService.Outcome.REUSED)) {
                    publishedHours.put(scope, job.slotUtc());
                }
                active.remove(job);
                dispatch();
            }
        }
    }

    private boolean isCurrent(FeedJob job) {
        return switch (job.scope()) {
            case FeedScope.Live ignored -> job.slotUtc().equals(WorkerSchedule.liveSlot(clock.instant()));
            case FeedScope.Schedule ignored -> job.slotUtc().equals(clock.instant().truncatedTo(ChronoUnit.HOURS));
            default -> true;
        };
    }
}
