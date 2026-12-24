package io.pickoff.app.runtime.database;

import io.pickoff.app.common.db.DatabaseBusyException;
import io.pickoff.app.common.db.RetryOnWriterLock;
import java.sql.SQLException;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.aop.ProxyMethodInvocation;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.Pointcuts;
import org.springframework.aop.support.annotation.AnnotationMatchingPointcut;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.TransactionExecution;
import org.springframework.transaction.TransactionExecutionListener;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public final class WriterLockRetryAdvisor extends DefaultPointcutAdvisor implements TransactionExecutionListener {
    private static final ThreadLocal<Attempt> current = new ThreadLocal<>();

    public WriterLockRetryAdvisor() {
        super(Pointcuts.union(AnnotationMatchingPointcut.forClassAnnotation(RetryOnWriterLock.class),
                        AnnotationMatchingPointcut.forMethodAnnotation(RetryOnWriterLock.class)),
                (MethodInterceptor) WriterLockRetryAdvisor::invoke);
        setOrder(-50); // 재호출은 매번 Spring 거래 프록시의 바깥에서 시작한다.
    }

    private static Object invoke(MethodInvocation call) throws Throwable {
        if (!MemberRequestBudget.active() || TransactionSynchronizationManager.isActualTransactionActive()
                || current.get() != null) {
            return call.proceed();
        }
        var proxy = (ProxyMethodInvocation) call;
        try {
            for (int count = 1; ; count++) {
                MemberRequestBudget.remainingNanos();
                var attempt = new Attempt();
                current.set(attempt);
                try {
                    return proxy.invocableClone().proceed();
                } catch (RuntimeException failure) {
                    if (failure instanceof DataAccessException || failure instanceof TransactionException) {
                        if (attempt.commitStarted) {
                            throw new DataAccessResourceFailureException("writer 커밋 결과를 전달할 수 없습니다.", failure);
                        }
                        MemberRequestBudget.remainingNanos();
                    }
                    if (!attempt.rolledBack || attempt.commitStarted || attempt.independentTransaction
                            || !isMysqlLockFailure(failure)) throw failure;
                    if (count == 2) throw new DatabaseBusyException();
                }
            }
        } finally {
            current.remove();
        }
    }

    private static boolean isMysqlLockFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && (sql.getErrorCode() == 1205 || sql.getErrorCode() == 1213)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void beforeBegin(TransactionExecution transaction) {
        Attempt attempt = current.get();
        if (attempt == null) return;
        if (attempt.transaction == null) {
            attempt.transaction = transaction;
        } else if (transaction.isNewTransaction()) {
            attempt.independentTransaction = true;
        }
    }

    @Override
    public void beforeCommit(TransactionExecution transaction) {
        MemberRequestBudget.remainingNanos();
        Attempt attempt = current.get();
        if (attempt != null && attempt.transaction == transaction) attempt.commitStarted = true;
    }

    @Override
    public void afterRollback(TransactionExecution transaction, Throwable rollbackFailure) {
        Attempt attempt = current.get();
        if (attempt != null && attempt.transaction == transaction) attempt.rolledBack = rollbackFailure == null;
    }

    private static final class Attempt {
        TransactionExecution transaction;
        boolean independentTransaction;
        boolean commitStarted;
        boolean rolledBack;
    }
}
