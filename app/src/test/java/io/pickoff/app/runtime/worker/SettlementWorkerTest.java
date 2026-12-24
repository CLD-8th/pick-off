package io.pickoff.app.runtime.worker;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.pickoff.app.common.db.DatabaseBusyException;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.id.PredictionId;
import io.pickoff.app.match.RoundDecided;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.prediction.SettlementCandidate;
import io.pickoff.app.prediction.SettlementCandidate.Position;
import io.pickoff.app.prediction.service.SettlementService;
import java.math.BigInteger;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

class SettlementWorkerTest {
    private static final RoundKey ROUND = new RoundKey(new FixtureId(BigInteger.ONE), 1);

    @Test
    void busyCandidateQueryRetriesThatPageWithoutSettlingEarlierPredictionsAgain() throws Exception {
        var service = mock(SettlementService.class);
        var all = IntStream.rangeClosed(1, 101).mapToObj(SettlementWorkerTest::candidate).toList();
        var after = new Position(ROUND.fixtureId(), all.get(99).predictionId());
        var last = all.getLast();
        when(service.findCandidates(null, null, 100)).thenReturn(all.subList(0, 100));
        when(service.findCandidates(null, after, 100))
                .thenThrow(new DatabaseBusyException()).thenReturn(List.of(last));
        var paid = new ConcurrentLinkedQueue<SettlementCandidate>();
        var finished = new CountDownLatch(1);
        when(service.settleOne(any())).thenAnswer(call -> {
            SettlementCandidate candidate = call.getArgument(0);
            paid.add(candidate);
            if (candidate.equals(last)) finished.countDown();
            return null;
        });

        try (var pools = new ReadyWorkerPools()) {
            var worker = new SettlementWorker(service, pools.executors);
            worker.recover(SettlementWorker.Trigger.FIVE_MINUTE_SCAN);
            assertTrue(finished.await(4, SECONDS));
            assertEquals(all, List.copyOf(paid));
            verify(service).findCandidates(null, null, 100);
            verify(service, times(2)).findCandidates(null, after, 100);
            verify(service, times(101)).settleOne(any());
        }
    }

    @Test
    void repeatedConnectionContentionStopsAfterThreeRetriesAndAllowsTheNextScan() {
        var service = mock(SettlementService.class);
        when(service.findCandidates(null, null, 100)).thenThrow(new DatabaseBusyException());
        try (var pools = new ReadyWorkerPools()) {
            var worker = new SettlementWorker(service, pools.executors);
            worker.recover(SettlementWorker.Trigger.FIVE_MINUTE_SCAN);
            verify(service, timeout(4000).times(4)).findCandidates(null, null, 100);
            await().atMost(Duration.ofSeconds(3)).until(() -> pools.executors.activeSettlers() == 0);
            verify(service, times(4)).findCandidates(null, null, 100);
            verify(service, never()).settleOne(any());

            var candidate = candidate(1);
            doReturn(List.of(candidate)).when(service).findCandidates(null, null, 100);
            worker.recover(SettlementWorker.Trigger.FIVE_MINUTE_SCAN);
            verify(service, timeout(2000)).settleOne(candidate);
        }
    }

    @Test
    void failedHundredthCandidateDoesNotBlockTheNextPageAndTheNextScanRestartsAtTheBeginning() throws Exception {
        var service = mock(SettlementService.class);
        var all = IntStream.rangeClosed(1, 101).mapToObj(SettlementWorkerTest::candidate).toList();
        var failed = all.get(99);
        var after = new Position(ROUND.fixtureId(), failed.predictionId());
        var missed = candidate(102);
        when(service.findCandidates(ROUND, null, 100)).thenReturn(all.subList(0, 100));
        when(service.findCandidates(ROUND, after, 100)).thenReturn(List.of(all.getLast()));
        when(service.findCandidates(null, null, 100)).thenReturn(List.of(failed, missed));
        var attempts = new ConcurrentLinkedQueue<SettlementCandidate>();
        var firstFailure = new AtomicBoolean(true);
        var pageTwo = new CountDownLatch(1);
        var recovered = new CountDownLatch(1);
        when(service.settleOne(any())).thenAnswer(call -> {
            SettlementCandidate item = call.getArgument(0);
            attempts.add(item);
            if (item.equals(failed) && firstFailure.getAndSet(false)) throw new IllegalStateException();
            if (item.equals(all.getLast())) pageTwo.countDown();
            if (item.equals(missed)) recovered.countDown();
            return null;
        });
        try (var pools = new ReadyWorkerPools()) {
            var worker = new SettlementWorker(service, pools.executors);
            worker.afterRoundDecision(ROUND);
            assertTrue(pageTwo.await(5, SECONDS));
            worker.recover(SettlementWorker.Trigger.FIVE_MINUTE_SCAN);
            assertTrue(recovered.await(5, SECONDS));
            var expected = new ArrayList<>(all);
            expected.addAll(List.of(failed, missed));
            assertEquals(expected, List.copyOf(attempts));
            verify(service).findCandidates(ROUND, after, 100);
            verify(service).findCandidates(null, null, 100);
        }
    }

    @Test
    void globalRecoverySurvivesAFullQueueAndAQueryFailureWhileBothCollectorsAreBusy() throws Exception {
        var service = mock(SettlementService.class);
        var reading = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var collected = new CountDownLatch(2);
        var releaseFeed = new CountDownLatch(1);
        var recovered = new CountDownLatch(1);
        when(service.findCandidates(ROUND, null, 100)).thenAnswer(call -> {
            reading.countDown();
            assertTrue(release.await(5, SECONDS));
            throw new IllegalStateException("후보 조회 실패");
        });
        when(service.findCandidates(null, null, 100)).thenAnswer(call -> {
            recovered.countDown();
            return List.of();
        });
        try (var pools = new ReadyWorkerPools()) {
            Runnable collect = () -> {
                collected.countDown();
                try {
                    releaseFeed.await(5, SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            };
            try {
                assertTrue(pools.executors.submitCollection(collect));
                assertTrue(pools.executors.submitCollection(collect));
                assertTrue(collected.await(5, SECONDS));
                var worker = new SettlementWorker(service, pools.executors);
                assertTrue(worker.submit(ROUND));
                assertTrue(reading.await(5, SECONDS));
                assertTrue(worker.submit(new RoundKey(ROUND.fixtureId(), 2)));
                assertFalse(worker.submit(new RoundKey(ROUND.fixtureId(), 3)));
                worker.recover(SettlementWorker.Trigger.FIVE_MINUTE_SCAN);
                worker.recover(SettlementWorker.Trigger.FIVE_MINUTE_SCAN);
                release.countDown();
                assertTrue(recovered.await(5, SECONDS));
                verify(service).findCandidates(ROUND, null, 100);
                verify(service).findCandidates(null, null, 100);
                verifyNoMoreInteractions(service);
            } finally {
                release.countDown();
                releaseFeed.countDown();
            }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class Transactions {}

    @Test
    void commitListenerRunsSettlementOnAnotherThreadInOneSpringTransactionPerCandidate() throws Exception {
        var db = mock(DataSource.class);
        var connections = new ConcurrentLinkedQueue<Connection>();
        when(db.getConnection()).thenAnswer(call -> {
            var connection = mock(Connection.class);
            when(connection.getAutoCommit()).thenReturn(true);
            connections.add(connection);
            return connection;
        });
        var service = mock(SettlementService.class);
        var first = candidate(1);
        var second = candidate(2);
        when(service.findCandidates(ROUND, null, 100)).thenReturn(List.of(first, second));
        var threads = new ConcurrentLinkedQueue<Thread>();
        var outcomes = new ConcurrentLinkedQueue<Integer>();
        var finished = new CountDownLatch(2);
        when(service.settleOne(any())).thenAnswer(call -> {
            threads.add(Thread.currentThread());
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    outcomes.add(status);
                    finished.countDown();
                }
            });
            if (first.equals(call.getArgument(0))) throw new IllegalStateException("첫 거래 롤백");
            return null;
        });
        try (var pools = new ReadyWorkerPools(); var context = new AnnotationConfigApplicationContext()) {
            context.register(Transactions.class, SettlementWorker.class);
            context.registerBean(WorkerExecutors.class, () -> pools.executors);
            context.registerBean(SettlementService.class, () -> service);
            var manager = new DataSourceTransactionManager(db);
            context.registerBean(PlatformTransactionManager.class, () -> manager);
            context.refresh();

            new TransactionTemplate(manager).executeWithoutResult(status -> {
                context.publishEvent(new RoundDecided(ROUND));
                verifyNoInteractions(service);
            });
            assertTrue(finished.await(5, SECONDS));
            assertEquals(List.of(TransactionSynchronization.STATUS_ROLLED_BACK, TransactionSynchronization.STATUS_COMMITTED),
                    List.copyOf(outcomes));
            assertEquals(1, threads.stream().distinct().count());
            assertNotSame(Thread.currentThread(), threads.element());
            var used = List.copyOf(connections);
            assertEquals(3, used.size());
            verify(used.get(0)).commit();
            verify(used.get(1)).rollback();
            verify(used.get(2)).commit();
        }
    }

    static SettlementCandidate candidate(int id) {
        var value = BigInteger.valueOf(id);
        return new SettlementCandidate(ROUND, new PredictionId(value), new MemberId(value));
    }
}
