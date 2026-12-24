package io.pickoff.app.common.db;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/** 외부 부수효과 없이 한 writer 거래에서 끝나는 회원·운영 작업에만 붙인다. */
@Target({ElementType.TYPE, ElementType.METHOD})
@Retention(RetentionPolicy.RUNTIME)
public @interface RetryOnWriterLock {}
