package io.pickoff.app.runtime.health;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import io.pickoff.app.runtime.ReleaseSchemaVerifier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Status;
import org.springframework.context.ApplicationContext;
import org.springframework.context.event.ContextClosedEvent;

class ServiceInitializationHealthIndicatorTest {
    @Test
    void shutdownWinsEvenWhenAnInFlightCheckFinishesSuccessfully() throws Exception {
        var verifier = mock(ReleaseSchemaVerifier.class);
        var context = mock(ApplicationContext.class);
        var check = new ServiceInitializationHealthIndicator(verifier, context);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var worker = new AtomicReference<Thread>();
        doAnswer(call -> {
            worker.set(Thread.currentThread());
            entered.countDown();
            boolean waiting = true;
            while (waiting) {
                try {
                    waiting = !release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                    // JDBC 호출이 인터럽트 뒤에도 성공을 반환하는 경합을 재현한다.
                }
            }
            return null;
        }).when(verifier).verify();

        try {
            check.start();
            check.start();
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 12; i++) {
                assertThat(check.health().getStatus()).isEqualTo(Status.OUT_OF_SERVICE);
            }
            check.onApplicationEvent(new ContextClosedEvent(context));
        } finally {
            release.countDown();
            check.stop();
        }
        worker.get().join(5000);
        assertThat(worker.get().isAlive()).isFalse();
        assertThat(check.health().getStatus()).isEqualTo(Status.OUT_OF_SERVICE);
        verify(verifier).verify();
    }
}
