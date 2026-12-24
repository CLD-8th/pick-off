package io.pickoff.app.runtime.health;

import static io.pickoff.app.runtime.health.WriteReadyService.Status.DOWN;
import static io.pickoff.app.runtime.health.WriteReadyService.Status.UP;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.ContextClosedEvent;

class WriteReadyServiceTest {
    private final StorageWriteProbe storage = mock(StorageWriteProbe.class);
    private final ApplicationContext root = mock(ApplicationContext.class);
    private final AtomicLong now = new AtomicLong();
    private final AtomicBoolean ready = new AtomicBoolean(true);
    private final WriteReadyService probe = new WriteReadyService(storage, root, ready::get, now::get);

    @Test
    void cacheExpiresExactlyTwoSecondsAfterCompletionAndReadsDoNotExtendIt() {
        ready.set(false);
        assertThat(probe.check().status()).isEqualTo(DOWN);
        verifyNoInteractions(storage);
        ready.set(true);
        when(storage.verify(any())).thenAnswer(call -> {
            now.addAndGet(Duration.ofMillis(400).toNanos());
            return true;
        }).thenReturn(true);
        assertThat(probe.check().status()).isEqualTo(UP);
        now.addAndGet(Duration.ofSeconds(2).toNanos() - 1);
        assertThat(probe.check().status()).isEqualTo(UP);
        verify(storage).verify(any());
        now.incrementAndGet();
        assertThat(probe.check().status()).isEqualTo(UP);
        verify(storage, times(2)).verify(any());

        ready.set(false);
        assertThat(probe.check().status()).isEqualTo(DOWN);
        verify(storage, times(2)).verify(any());
    }

    @Test
    void confirmationAtTheThreeSecondDeadlineIsDownAndCannotBeReused() {
        var caller = Thread.currentThread();
        var startTimeRead = new AtomicBoolean();
        var waitBudgetRead = new CountDownLatch(1);
        var timedProbe = new WriteReadyService(storage, root, ready::get, () -> {
            long instant = now.get();
            if (Thread.currentThread() == caller && startTimeRead.getAndSet(true)) {
                waitBudgetRead.countDown();
            }
            return instant;
        });
        when(storage.verify(any())).thenAnswer(call -> {
            // 호출자가 대기 시간을 정할 때까지 저장소가 가상 시각을 이동시키지 않는다.
            assertThat(waitBudgetRead.await(2, TimeUnit.SECONDS)).isTrue();
            now.addAndGet(Duration.ofSeconds(3).toNanos() - 1);
            return true;
        }).thenAnswer(call -> {
            now.addAndGet(Duration.ofSeconds(3).toNanos());
            return true;
        }).thenReturn(true);
        assertThat(timedProbe.check().status()).isEqualTo(UP);
        now.addAndGet(Duration.ofSeconds(2).toNanos());
        assertThat(timedProbe.check().status()).isEqualTo(DOWN);
        await().atMost(Duration.ofSeconds(2)).until(() -> timedProbe.check().status() == UP);
        verify(storage, times(3)).verify(any());
    }

    @Test
    void concurrentCallersReceiveTheSameFailureAndANewCallChecksAgain() throws Exception {
        var inside = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var joined = new CountDownLatch(1);
        var follower = new ThreadLocal<Boolean>();
        var shared = new WriteReadyService(storage, root, () -> {
            if (Boolean.TRUE.equals(follower.get())) joined.countDown();
            return true;
        }, System::nanoTime);
        when(storage.verify(any())).thenAnswer(call -> {
            inside.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return false;
        }).thenReturn(true);
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = callers.submit(shared::check);
            try {
                assertThat(inside.await(2, TimeUnit.SECONDS)).isTrue();
                var second = callers.submit(() -> {
                    follower.set(true);
                    return shared.check();
                });
                assertThat(joined.await(2, TimeUnit.SECONDS)).isTrue();
                release.countDown();
                assertThat(first.get(2, TimeUnit.SECONDS).status()).isEqualTo(DOWN);
                assertThat(second.get(2, TimeUnit.SECONDS).status()).isEqualTo(DOWN);
                verify(storage).verify(any());
            } finally {
                release.countDown();
            }
        }
        assertThat(shared.check().status()).isEqualTo(UP);
        verify(storage, times(2)).verify(any());
    }

    @Test
    void rootShutdownWakesWaitersAndLateStorageSuccessCannotRestoreReadiness() throws Exception {
        var inside = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var worker = new AtomicReference<Thread>();
        when(storage.verify(any())).thenAnswer(call -> {
            worker.set(Thread.currentThread());
            inside.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return true;
        });
        try (var callers = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = callers.submit(probe::check);
            try {
                assertThat(inside.await(2, TimeUnit.SECONDS)).isTrue();
                probe.contextClosed(new ContextClosedEvent(mock(ApplicationContext.class)));
                assertThat(first).isNotDone();
                probe.contextClosed(new ContextClosedEvent(root));
                assertThat(first.get(1, TimeUnit.SECONDS).status()).isEqualTo(DOWN);
                assertThat(probe.check().status()).isEqualTo(DOWN);
            } finally {
                release.countDown();
            }
        }
        assertThat(worker.get().join(Duration.ofSeconds(2))).isTrue();
        assertThat(probe.check().status()).isEqualTo(DOWN);
        verify(storage).verify(any());
    }
}
