package io.pickoff.app.runtime.database;

import com.zaxxer.hikari.HikariDataSource;
import io.pickoff.app.common.db.DatabaseBusyException;
import io.pickoff.app.common.db.DatabaseRole.Kind;
import io.pickoff.app.runtime.serve.ServeProperties;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;

/** Spring 거래와 단발성 JdbcClient 조회가 함께 사용하는 serve의 유일한 writer 풀. */
public final class RoleLimitedDataSource extends HikariDataSource {
    private final Map<Kind, Semaphore> permits;
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("serve-db-deadline").factory());

    public RoleLimitedDataSource(DataSourceProperties properties, ServeProperties limits) {
        deadlines.setRemoveOnCancelPolicy(true);
        setDriverClassName(properties.determineDriverClassName());
        setJdbcUrl(properties.determineUrl());
        setUsername(properties.determineUsername());
        setPassword(properties.determinePassword());
        if (properties.getName() != null) {
            setPoolName(properties.getName());
        }
        permits = Map.of(Kind.MEMBER, new Semaphore(limits.httpDbConcurrency(), true),
                Kind.PUBLIC, new Semaphore(limits.publicDbConcurrency(), true),
                Kind.WORKER, new Semaphore(limits.workerDbConcurrency(), true),
                Kind.PROBE, new Semaphore(1, true));
    }

    @Override
    public Connection getConnection() throws SQLException {
        Kind role = DatabaseRoleAdvisor.currentRole();
        Semaphore limit = permits.get(role);
        try {
            long wait = Math.min(TimeUnit.MILLISECONDS.toNanos(100), MemberRequestBudget.remainingNanos());
            if (!limit.tryAcquire(wait, TimeUnit.NANOSECONDS)) {
                throw new DatabaseBusyException();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DatabaseBusyException();
        }
        try {
            Connection pooled = borrow();
            try {
                // 대여 뒤 writer 응답이 끊겨도 공개 조회와 점검 연결을 반환할 수 있게 한다.
                if (role == Kind.PUBLIC || role == Kind.PROBE) {
                    BudgetedConnection.limitNetworkWait(pooled, role == Kind.PUBLIC ? 1_500 : 3_000);
                }
                return BudgetedConnection.wrap(pooled, limit, deadlines, this::evictConnection);
            } catch (SQLException | RuntimeException | Error failure) {
                try (pooled) {
                    throw failure;
                }
            }
        } catch (SQLException | RuntimeException | Error failure) {
            limit.release();
            throw failure;
        }
    }

    private Connection borrow() throws SQLException {
        long left = MemberRequestBudget.remainingNanos();
        if (left >= TimeUnit.MILLISECONDS.toNanos(getConnectionTimeout())) {
            return super.getConnection();
        }
        // Hikari의 풀 대기보다 요청의 남은 시간이 짧을 때만 해당 대기 스레드를 깨운다.
        var wait = new PoolWait(Thread.currentThread());
        var alarm = deadlines.schedule(wait, left, TimeUnit.NANOSECONDS);
        try {
            return super.getConnection();
        } catch (SQLException failed) {
            MemberRequestBudget.remainingNanos();
            throw failed;
        } finally {
            wait.finish();
            alarm.cancel(false);
        }
    }

    private static final class PoolWait implements Runnable {
        private final Thread owner;
        private boolean finished;
        private boolean signalled;

        PoolWait(Thread owner) { this.owner = owner; }

        @Override public synchronized void run() {
            if (!finished) {
                signalled = true;
                owner.interrupt();
            }
        }

        synchronized void finish() {
            finished = true;
            if (signalled) Thread.interrupted();
        }
    }

    @Override public void close() {
        deadlines.shutdownNow();
        super.close();
    }
}
