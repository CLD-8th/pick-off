package io.pickoff.app.common.id;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigInteger;

/** 같은 경기의 일정과 예측 회차들이 공유하는 내부 ID. */
public record FixtureId(@NotNull @Positive @DecimalMax("18446744073709551615") BigInteger value) {}
