package io.pickoff.app.runtime.worker;

import static org.mockito.Mockito.*;

import io.pickoff.app.runtime.health.ServiceInitializationHealthIndicator;
import java.time.Duration;
import org.springframework.boot.availability.ApplicationAvailability;
import org.springframework.boot.availability.ReadinessState;

public final class ReadyWorkerPools implements AutoCloseable {
    public final WorkerExecutors executors;

    public ReadyWorkerPools() {
        var availability = mock(ApplicationAvailability.class);
        var initialization = mock(ServiceInitializationHealthIndicator.class);
        when(availability.getReadinessState()).thenReturn(ReadinessState.ACCEPTING_TRAFFIC);
        when(initialization.isReady()).thenReturn(true);
        executors = new WorkerExecutors(availability, initialization);
        executors.start(() -> {});
    }

    public static void startWithoutPolling(WorkerExecutors liveExecutors) {
        liveExecutors.start(() -> {});
    }

    @Override
    public void close() {
        executors.stopAccepting();
        executors.awaitTermination(Duration.ofSeconds(3));
    }
}
