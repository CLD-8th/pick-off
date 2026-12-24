package io.pickoff.app.runtime.worker;

import io.pickoff.app.operations.repository.BigMatchScheduleQueue;
import io.pickoff.app.operations.scheduler.BigMatchRoutingStore;
import io.pickoff.app.operations.scheduler.BigMatchScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class BigMatchDispatch {
    private static final Logger log = LoggerFactory.getLogger(BigMatchDispatch.class);
    private final BigMatchScheduleQueue queue;
    private final BigMatchScheduler scheduler;
    private final BigMatchRoutingStore routing;

    public BigMatchDispatch(BigMatchScheduleQueue queue, BigMatchScheduler scheduler, BigMatchRoutingStore routing) {
        this.queue = queue;
        this.scheduler = scheduler;
        this.routing = routing;
    }

    public void runOne() {
        queue.claimPublication().ifPresent(publication -> {
            try {
                routing.publish(publication);
            } catch (RuntimeException failure) {
                log.warn("빅매치 개정 반영 재시도 fixture={} revision={} error={}",
                        publication.fixture(), publication.revision(), failure.getClass().getSimpleName());
                queue.finishPublication(publication, false);
                return;
            }
            queue.finishPublication(publication, true);
        });
        queue.claim().ifPresent(task -> {
            try {
                scheduler.deliver(task);
            } catch (RuntimeException failure) {
                log.warn("빅매치 일정 재시도 name={} operation={} error={}", task.name(), task.operation(), failure.getClass().getSimpleName());
                queue.finish(task, false);
                return;
            }
            queue.finish(task, true);
        });
    }
}
