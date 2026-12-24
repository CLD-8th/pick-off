package io.pickoff.app.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.pickoff.app.common.db.DatabaseBusyException;
import io.pickoff.app.query.dto.LeaderboardView;
import io.pickoff.app.query.repository.LeaderboardCacheRepository;
import io.pickoff.app.query.repository.LeaderboardRepository;
import io.pickoff.app.query.service.LeaderboardService;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class LeaderboardServiceTest {
    @Test
    void overlappingMissesShareTheWriterErrorAndTheNextMissCanRetry() throws Exception {
        var writer = mock(LeaderboardRepository.class);
        var cache = mock(LeaderboardCacheRepository.class);
        when(cache.findTop100()).thenReturn(Optional.empty());
        var service = new LeaderboardService(writer, cache, new SimpleMeterRegistry());
        var asOf = Instant.parse("2026-12-07T12:00:00.123456Z");
        var snapshot = new LeaderboardRepository.Snapshot(asOf, List.of());
        var busy = new DatabaseBusyException();
        var writerEntered = new CountDownLatch(1);
        var releaseWriter = new CountDownLatch(1);
        when(writer.findTop100()).thenAnswer(call -> {
            writerEntered.countDown();
            assertThat(releaseWriter.await(10, TimeUnit.SECONDS)).isTrue();
            throw busy;
        });

        var first = new FutureTask<>(service::top100);
        var second = new FutureTask<>(service::top100);
        Thread.ofPlatform().daemon().start(first);
        try {
            assertThat(writerEntered.await(5, TimeUnit.SECONDS)).isTrue();
            var waiter = Thread.ofPlatform().daemon().start(second);
            await().atMost(Duration.ofSeconds(5)).until(() -> waiter.getState() == Thread.State.WAITING);
            verify(writer).findTop100();
        } finally {
            releaseWriter.countDown();
        }

        for (var request : List.of(first, second)) {
            var failure = assertThrows(ExecutionException.class, () -> request.get(5, TimeUnit.SECONDS));
            assertThat(failure.getCause()).isSameAs(busy);
        }
        verify(writer).findTop100();

        doReturn(snapshot).when(writer).findTop100();
        var expected = new LeaderboardView(asOf, List.of());
        assertThat(service.top100()).isEqualTo(expected);
        verify(writer, times(2)).findTop100();
        verify(cache).store(expected);
    }
}
