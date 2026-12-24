package io.pickoff.app.match;

/** 조건부 판정 후 DB에 남은 값. 재전송과 충돌에서도 최초 판정과 시각을 돌려준다. */
public record DecisionWrite<T>(Status status, T recorded) {
    public enum Status { APPLIED, ALREADY_SAME, CONFLICT }
}
