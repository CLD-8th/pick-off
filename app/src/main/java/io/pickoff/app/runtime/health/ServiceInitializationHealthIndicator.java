package io.pickoff.app.runtime.health;

import io.pickoff.app.runtime.ReleaseSchemaVerifier;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.health.contributor.AbstractHealthIndicator;
import org.springframework.boot.health.contributor.Health;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.stereotype.Component;

@Component("serviceInitialization")
public class ServiceInitializationHealthIndicator extends AbstractHealthIndicator
        implements SmartLifecycle, ApplicationListener<ContextClosedEvent> {
    private enum State { NEW, CHECKING, READY, STOPPED }

    private static final Logger log = LoggerFactory.getLogger(ServiceInitializationHealthIndicator.class);
    private final ReleaseSchemaVerifier verifier;
    private final ApplicationContext context;
    private final ScheduledExecutorService checks = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("serve-initialization").factory());
    private final AtomicReference<State> state = new AtomicReference<>(State.NEW);
    private String lastFailure;

    public ServiceInitializationHealthIndicator(ReleaseSchemaVerifier verifier, ApplicationContext context) {
        this.verifier = verifier;
        this.context = context;
    }

    @Override
    public synchronized void start() {
        if (state.compareAndSet(State.NEW, State.CHECKING)) {
            checks.scheduleWithFixedDelay(this::check, 0, 2, TimeUnit.SECONDS);
        }
    }

    private void check() {
        try {
            verifier.verify();
            if (state.compareAndSet(State.CHECKING, State.READY)) {
                log.info("Serve 기동 검사 통과");
                checks.shutdown();
            }
        } catch (RuntimeException failure) {
            String reason = failure instanceof ReleaseSchemaVerifier.ReleaseMismatch
                    ? failure.getMessage() : failure.getClass().getSimpleName();
            if (state.get() == State.CHECKING && !reason.equals(lastFailure)) {
                log.warn("Serve 기동 검사 보류 (2초 후 재검사) — {}", reason);
                lastFailure = reason;
            }
        }
    }

    public boolean isReady() {
        return state.get() == State.READY;
    }

    @Override
    protected void doHealthCheck(Health.Builder builder) {
        if (isReady()) {
            builder.up();
        } else {
            builder.outOfService();
        }
    }

    @Override
    public boolean isRunning() {
        State current = state.get();
        return current == State.CHECKING || current == State.READY;
    }

    @Override
    public void onApplicationEvent(ContextClosedEvent event) {
        if (event.getApplicationContext() == context) {
            stop();
        }
    }

    @Override
    public synchronized void stop() {
        state.set(State.STOPPED);
        checks.shutdownNow();
    }
}
