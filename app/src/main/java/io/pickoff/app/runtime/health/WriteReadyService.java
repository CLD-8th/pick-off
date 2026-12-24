package io.pickoff.app.runtime.health;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

@Service
public class WriteReadyService {
    private static final Logger log = LoggerFactory.getLogger(WriteReadyService.class);
    private static final long CHECK_NANOS = Duration.ofSeconds(3).toNanos();
    private static final long REUSE_NANOS = Duration.ofSeconds(2).toNanos();
    private static final Report UP = new Report(Status.UP);
    private static final Report DOWN = new Report(Status.DOWN);

    private final StorageWriteProbe storage;
    private final ApplicationContext context;
    private final BooleanSupplier ready;
    private final LongSupplier nanoTime;
    private volatile boolean closing;
    private @Nullable Attempt inFlight;
    private @Nullable Long successUntil;

    @Autowired
    public WriteReadyService(StorageWriteProbe storage, ApplicationContext context,
                             ApplicationAvailability availability, ServiceInitializationHealthIndicator initialization) {
        this(storage, context, () -> availability.getReadinessState() == ReadinessState.ACCEPTING_TRAFFIC
                && initialization.isReady(), System::nanoTime);
    }

    WriteReadyService(StorageWriteProbe storage, ApplicationContext context, BooleanSupplier ready, LongSupplier nanoTime) {
        this.storage = storage;
        this.context = context;
        this.ready = ready;
        this.nanoTime = nanoTime;
    }

    public Report check() {
        Attempt attempt;
        synchronized (this) {
            if (!acceptsTraffic()) {
                invalidate();
                return DOWN;
            }
            long now = nanoTime.getAsLong();
            if (successUntil != null && successUntil - now > 0) return UP;
            if (inFlight == null) {
                attempt = new Attempt(now + CHECK_NANOS, new CompletableFuture<>());
                Thread.ofVirtual().name("write-ready-probe").start(() -> perform(attempt));
                inFlight = attempt;
            } else {
                attempt = inFlight;
            }
        }
        return await(attempt);
    }

    private Report await(Attempt attempt) {
        long remaining = attempt.deadline() - nanoTime.getAsLong();
        try {
            var result = attempt.result().get(Math.max(0, remaining), TimeUnit.NANOSECONDS);
            return result == UP && acceptsTraffic() && attempt.deadline() - nanoTime.getAsLong() > 0 ? UP : DOWN;
        } catch (TimeoutException timeout) {
            // JDBC 드라이버가 아직 정리 중일 수 있다. 실행 자리는 perform이 돌아올 때까지 유지한다.
            attempt.result().complete(DOWN);
            return DOWN;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return DOWN;
        } catch (ExecutionException failure) {
            return DOWN;
        }
    }

    private void perform(Attempt attempt) {
        boolean verified = false;
        try {
            verified = storage.verify(() -> mayContinue(attempt, nanoTime.getAsLong()));
        } catch (RuntimeException failure) {
            log.debug("쓰기 준비 점검 실패 ({})", failure.getClass().getSimpleName());
        } finally {
            synchronized (this) {
                long now = nanoTime.getAsLong();
                if (verified && mayContinue(attempt, now) && attempt.result().complete(UP)) {
                    successUntil = now + REUSE_NANOS;
                } else {
                    attempt.result().complete(DOWN);
                }
                inFlight = null;
            }
        }
    }

    private boolean mayContinue(Attempt attempt, long now) {
        return !attempt.result().isDone() && attempt.deadline() - now > 0 && acceptsTraffic();
    }

    private boolean acceptsTraffic() {
        return !closing && ready.getAsBoolean();
    }

    @EventListener
    synchronized void availabilityChanged(AvailabilityChangeEvent<?> event) {
        if (event.getState() == ReadinessState.REFUSING_TRAFFIC) invalidate();
    }

    @EventListener
    synchronized void contextClosed(ContextClosedEvent event) {
        if (event.getApplicationContext() == context) {
            closing = true;
            invalidate();
        }
    }

    private void invalidate() {
        successUntil = null;
        if (inFlight != null) inFlight.result().complete(DOWN);
    }

    private record Attempt(long deadline, CompletableFuture<Report> result) {}
    public record Report(Status status) {}
    public enum Status { UP, DOWN }
}
