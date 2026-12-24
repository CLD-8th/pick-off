package io.pickoff.app.runtime.database;

import io.pickoff.app.common.db.DatabaseRole;
import io.pickoff.app.common.db.DatabaseRole.Kind;
import java.sql.SQLRecoverableException;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.support.AopUtils;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.Pointcuts;
import org.springframework.aop.support.annotation.AnnotationMatchingPointcut;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.transaction.TransactionSystemException;

public final class DatabaseRoleAdvisor extends DefaultPointcutAdvisor {
    private static final ThreadLocal<Kind> current = new ThreadLocal<>();

    public DatabaseRoleAdvisor() {
        super(Pointcuts.union(AnnotationMatchingPointcut.forClassAnnotation(DatabaseRole.class),
                AnnotationMatchingPointcut.forMethodAnnotation(DatabaseRole.class)), (MethodInterceptor) call -> {
            Class<?> target = AopUtils.getTargetClass(call.getThis());
            var method = AopUtils.getMostSpecificMethod(call.getMethod(), target);
            var role = AnnotatedElementUtils.findMergedAnnotation(method, DatabaseRole.class);
            if (role == null) {
                role = AnnotatedElementUtils.findMergedAnnotation(target, DatabaseRole.class);
            }
            Kind previous = current.get();
            current.set(role.value());
            try {
                return call.proceed();
            } catch (TransactionSystemException failure) {
                // 닫힌 연결에서의 롤백이 공개 조회의 연결 오류를 가려도 기존 오류 응답을 사용한다.
                if (role.value() == Kind.PUBLIC
                        && failure.getApplicationException() instanceof RecoverableDataAccessException unavailable
                        && unavailable.getCause() instanceof SQLRecoverableException) {
                    throw unavailable;
                }
                throw failure;
            } finally {
                if (previous == null) {
                    current.remove();
                } else {
                    current.set(previous);
                }
            }
        });
        setOrder(-100); // 거래 프록시가 연결을 빌리기 전에 역할을 정한다.
    }

    static Kind currentRole() {
        Kind role = current.get();
        return role == null ? Kind.MEMBER : role;
    }
}
