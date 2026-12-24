package io.pickoff.app.points;

import io.pickoff.app.common.id.MemberId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import java.math.BigInteger;
import java.time.Instant;

/** JDBC에서 읽는 정수 잔액. 공개 HTTP의 십진 문자열로 변환하기 전의 값이다. */
public record WalletBalance(@NotNull @Valid MemberId memberId, @NotNull @PositiveOrZero BigInteger balance,
                            @NotNull Instant updatedAt) {}
