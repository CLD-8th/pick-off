package io.pickoff.app.runtime.worker;

import static org.mockito.Mockito.*;

import io.pickoff.app.PickoffApplication;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.id.PredictionId;
import io.pickoff.app.feed.service.FeedService;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.prediction.SettlementCandidate;
import io.pickoff.app.prediction.service.SettlementService;
import io.pickoff.app.runtime.ReleaseSchemaVerifier;
import io.pickoff.app.runtime.health.ServiceInitializationHealthIndicator;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** SIGTERM 시험에서만 별도 JVM으로 띄우는 serve 앱. 작업 디렉터리는 시험별 임시 디렉터리다. */
public class WorkerShutdownProcess {
    private static final RoundKey FIRST_ROUND = new RoundKey(new FixtureId(BigInteger.ONE), 1);
    private static final RoundKey SECOND_ROUND = new RoundKey(FIRST_ROUND.fixtureId(), 2);

    public static void main(String[] args) {
        var app = new SpringApplication(PickoffApplication.class, TestServices.class);
        app.setAdditionalProfiles("worker-signal-test");
        var context = app.run("--spring.config.additional-location=classpath:/application-contract.properties",
                "--server.port=0", "--springdoc.api-docs.enabled=false");
        mark("port", context.getEnvironment().getRequiredProperty("local.server.port"));
    }

    @TestConfiguration(proxyBeanMethods = false)
    @Profile("worker-signal-test")
    static class TestServices {
        @Bean @Primary
        ReleaseSchemaVerifier signalSchema() {
            return mock(ReleaseSchemaVerifier.class);
        }

        @Bean @Primary
        FeedService signalFeed() {
            return mock(FeedService.class);
        }

        @Bean
        PlatformTransactionManager signalTransactions() throws SQLException {
            var db = mock(DataSource.class);
            when(db.getConnection()).thenAnswer(call -> {
                var connection = mock(Connection.class);
                when(connection.getAutoCommit()).thenReturn(true);
                return connection;
            });
            return new DataSourceTransactionManager(db);
        }

        @Bean @Primary
        SettlementService signalSettlements() {
            var service = mock(SettlementService.class);
            var first = new SettlementCandidate(FIRST_ROUND, new PredictionId(BigInteger.ONE), new MemberId(BigInteger.ONE));
            var next = new SettlementCandidate(FIRST_ROUND, new PredictionId(BigInteger.TWO), first.memberId());
            when(service.findCandidates(null, null, 100)).thenReturn(List.of(first, next));
            when(service.findCandidates(SECOND_ROUND, null, 100)).thenAnswer(call -> {
                mark("unexpected-second-round", "");
                return List.of();
            });
            when(service.settleOne(any())).thenAnswer(call -> {
                if (!first.equals(call.getArgument(0))) {
                    mark("unexpected-next-candidate", "");
                    return null;
                }
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        mark("first-committed", "");
                    }
                });
                mark("first-started", "");
                while (!Files.exists(Path.of("release-first"))) Thread.sleep(10);
                return null;
            });
            return service;
        }

        @Bean
        SmartLifecycle trySecondRoundDuringShutdown(SettlementWorker worker, ServiceInitializationHealthIndicator readiness) {
            return new SmartLifecycle() {
                private boolean running;
                public void start() { running = true; }
                public boolean isRunning() { return running; }
                public void stop() {
                    mark("readiness-at-stop", readiness.health().getStatus().getCode());
                    mark("second-submission", Boolean.toString(worker.submit(SECOND_ROUND)));
                    running = false;
                }
            };
        }
    }

    private static void mark(String name, String content) {
        try {
            Path pending = Files.writeString(Path.of(name + ".tmp"), content);
            Files.move(pending, Path.of(name), StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
