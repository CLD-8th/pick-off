package io.pickoff.app.runtime.database;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

final class BudgetedConnection {
    private BudgetedConnection() {}

    static Connection wrap(Connection pooled, Semaphore limit, ScheduledExecutorService timers,
                           Consumer<Connection> evict) throws SQLException {
        var returned = new AtomicBoolean();
        boolean timed = MemberRequestBudget.active();
        if (timed) updateTimeout(pooled);
        var deadline = timed ? new LeaseDeadline(pooled, timers) : null;
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[]{Connection.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "close", "abort" -> {
                            if (returned.compareAndSet(false, true)) {
                                try (pooled) {
                                    if (deadline != null && deadline.finish()) evict.accept(pooled);
                                    if (method.getName().equals("abort")) pooled.abort((Executor) args[0]);
                                } finally {
                                    limit.release();
                                }
                            }
                            return null;
                        }
                        case "unwrap" -> {
                            if (((Class<?>) args[0]).isInstance(proxy)) return proxy;
                        }
                        case "equals" -> { return proxy == args[0]; }
                        case "hashCode" -> { return System.identityHashCode(proxy); }
                        case "createStatement", "prepareStatement", "prepareCall" -> {
                            if (timed) {
                                updateTimeout(pooled);
                                var statement = (Statement) invoke(pooled, method, args);
                                return timedStatement(statement, method.getReturnType(), (Connection) proxy, pooled);
                            }
                        }
                        case "commit" -> {
                            if (timed) updateTimeout(pooled);
                        }
                    }
                    return invoke(pooled, method, args);
                });
    }

    private static final class LeaseDeadline {
        private final Connection connection;
        private final ScheduledFuture<?> alarm;
        private boolean finished;
        private boolean expired;

        LeaseDeadline(Connection connection, ScheduledExecutorService timers) {
            this.connection = connection;
            alarm = timers.schedule(() -> Thread.startVirtualThread(this::expire),
                    MemberRequestBudget.remainingNanos(), TimeUnit.NANOSECONDS);
        }

        private synchronized void expire() {
            if (finished) return;
            expired = true;
            try {
                connection.abort(Runnable::run);
            } catch (SQLException | RuntimeException ignored) {
                // 실행 중인 SQL이 먼저 연결을 닫을 수도 있다. 반환 시 풀에서도 폐기한다.
            }
        }

        synchronized boolean finish() {
            finished = true;
            alarm.cancel(false);
            return expired;
        }
    }

    private static Object timedStatement(Statement statement, Class<?> api, Connection lease, Connection pooled) {
        return Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api}, (proxy, method, args) -> {
            switch (method.getName()) {
                case "getConnection" -> { return lease; }
                case "equals" -> { return proxy == args[0]; }
                case "hashCode" -> { return System.identityHashCode(proxy); }
                case "unwrap" -> {
                    if (((Class<?>) args[0]).isInstance(proxy)) return proxy;
                }
            }
            if (!method.getName().startsWith("execute")) return invoke(statement, method, args);
            updateTimeout(pooled);
            try {
                return invoke(statement, method, args);
            } catch (SQLException failure) {
                MemberRequestBudget.remainingNanos();
                throw failure;
            }
        });
    }

    private static void updateTimeout(Connection pooled) throws SQLException {
        int left = (int) Math.clamp(TimeUnit.NANOSECONDS.toMillis(MemberRequestBudget.remainingNanos()), 1, Integer.MAX_VALUE);
        limitNetworkWait(pooled, left);
    }

    static void limitNetworkWait(Connection pooled, int millis) throws SQLException {
        int configured = pooled.getNetworkTimeout();
        if (configured == 0 || millis < configured) pooled.setNetworkTimeout(Runnable::run, millis);
    }

    private static Object invoke(Object target, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException failure) {
            throw failure.getCause();
        }
    }
}
