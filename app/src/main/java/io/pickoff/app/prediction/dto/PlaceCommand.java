package io.pickoff.app.prediction.dto;

import io.pickoff.app.match.MarketPrices.Side;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.math.BigInteger;

/** 필드 존재·JSON 타입을 판독한 뒤 접수에 전달하는 값. */
public record PlaceCommand(@Min(1) @Max(4_294_967_295L) long roundNo, @NotNull Side side,
                           @NotNull @Min(1) BigInteger stakePoints) {}
