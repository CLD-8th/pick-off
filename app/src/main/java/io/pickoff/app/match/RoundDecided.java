package io.pickoff.app.match;

/** 회차 판정을 처음 저장한 거래에서 발행한다. 워커는 커밋 후 대상 키로 OPEN 예측을 다시 읽는다. */
public record RoundDecided(RoundKey round) {}
