package io.pickoff.app.common.db;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 해당 진입점에서 DB 연결을 빌릴 때 사용할 Pod 예산. 기본값은 회원·운영 요청이다. */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface DatabaseRole {
    Kind value();

    enum Kind { MEMBER, PUBLIC, WORKER, PROBE }
}
