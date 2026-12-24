package io.pickoff.app.common.id;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigInteger;

/** 접수된 예측 한 건의 영수증과 원장에서 사용하는 내부 ID. */
public record PredictionId(@NotNull @Positive @DecimalMax("18446744073709551615") BigInteger value) {}
