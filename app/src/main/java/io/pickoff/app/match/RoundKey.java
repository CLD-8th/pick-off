package io.pickoff.app.match;

import io.pickoff.app.common.id.FixtureId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

/** 한 경기의 예측 접수 회차를 식별하는 복합 키. */
public record RoundKey(
        @NotNull @Valid FixtureId fixtureId,
        @Positive @Max(4_294_967_295L) long roundNo
) {}
