package io.pickoff.app.prediction;

import java.math.BigInteger;
import org.jspecify.annotations.Nullable;

/** 이미 처리한 후보도 최초 정산의 상태와 실제 지급액을 반환한다. */
public record SettlementOutcome(Disposition disposition, @Nullable PredictionStatus status, @Nullable BigInteger settledPoints) {
    public enum Disposition { APPLIED, ALREADY_SETTLED, NOT_READY, NOT_FOUND }
}
