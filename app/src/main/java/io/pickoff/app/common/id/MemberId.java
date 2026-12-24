package io.pickoff.app.common.id;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigInteger;

/** 회원 가입 시 서비스가 발급한 내부 ID. */
public record MemberId(@NotNull @Positive @DecimalMax("18446744073709551615") BigInteger value) {}
