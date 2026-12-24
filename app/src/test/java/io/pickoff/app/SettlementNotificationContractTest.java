package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.match.DecisionWrite;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.RoundState;
import io.pickoff.app.match.repository.FixtureReviewRepository;
import io.pickoff.app.match.repository.ManualFixtureRepository;
import io.pickoff.app.match.repository.MatchCacheRepository;
import io.pickoff.app.match.repository.MatchRepository;
import io.pickoff.app.match.repository.RoundRepository;
import io.pickoff.app.match.service.MatchGate;
import io.pickoff.app.match.service.MatchService;
import io.pickoff.app.prediction.service.SettlementService;
import io.pickoff.app.runtime.worker.SettlementWorker;
import io.pickoff.app.runtime.worker.WorkerExecutors;
import java.math.BigInteger;
import java.sql.Connection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;

class SettlementNotificationContractTest {
    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class Transactions {}

    @Test
    void onlyANewCommittedDecisionWakesTheWorkerForThatRound() throws Exception {
        var delivered = new ArrayList<RoundKey>();
        var worker = new SettlementWorker(mock(SettlementService.class), mock(WorkerExecutors.class)) {
            @Override
            public void afterRoundDecision(RoundKey round) {
                delivered.add(round);
            }
        };
        var db = mock(DataSource.class);
        when(db.getConnection()).thenAnswer(invocation -> {
            var connection = mock(Connection.class);
            when(connection.getAutoCommit()).thenReturn(true);
            return connection;
        });
        var repo = mock(RoundRepository.class);
        var key = new RoundKey(new FixtureId(BigInteger.TEN), 2);
        var decision = new RoundState.Decision(RoundState.Reason.RESULT_TIMEOUT, Instant.EPOCH);
        try (var context = new AnnotationConfigApplicationContext()) {
            context.register(Transactions.class, MatchService.class);
            context.registerBean(PlatformTransactionManager.class, () -> new DataSourceTransactionManager(db));
            context.registerBean(RoundRepository.class, () -> repo);
            context.registerBean(MatchRepository.class, () -> mock(MatchRepository.class));
            context.registerBean(MatchCacheRepository.class, () -> mock(MatchCacheRepository.class));
            context.registerBean(FixtureReviewRepository.class, () -> mock(FixtureReviewRepository.class));
            context.registerBean(ManualFixtureRepository.class, () -> mock(ManualFixtureRepository.class));
            context.registerBean(MatchGate.class, () -> mock(MatchGate.class));
            context.registerBean(SettlementWorker.class, () -> worker);
            context.refresh();

            var matches = context.getBean(MatchService.class);
            var tx = new TransactionTemplate(context.getBean(PlatformTransactionManager.class));
            assertThrows(IllegalTransactionStateException.class, () -> matches.recordRoundDecision(key, decision));
            when(repo.decideIfPending(key, decision)).thenReturn(new DecisionWrite<>(DecisionWrite.Status.APPLIED, decision));
            tx.executeWithoutResult(status -> {
                matches.recordRoundDecision(key, decision);
                assertEquals(List.of(), delivered);
                status.setRollbackOnly();
            });
            assertEquals(List.of(), delivered);
            tx.executeWithoutResult(status -> {
                matches.recordRoundDecision(key, decision);
                assertEquals(List.of(), delivered);
            });
            assertEquals(List.of(key), delivered);

            for (var existing : List.of(DecisionWrite.Status.ALREADY_SAME, DecisionWrite.Status.CONFLICT)) {
                var stored = new DecisionWrite<>(existing, decision);
                when(repo.decideIfPending(key, decision)).thenReturn(stored);
                assertEquals(stored, tx.execute(status -> matches.recordRoundDecision(key, decision)));
            }
            assertEquals(List.of(key), delivered);
        }
    }
}
