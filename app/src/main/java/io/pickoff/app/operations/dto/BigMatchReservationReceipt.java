package io.pickoff.app.operations.dto;

import java.time.Instant;

/** 공유 writer에 접수한 트래픽 예약. fixtureId는 부호 없는 64비트 ID의 십진 문자열이다. */
public record BigMatchReservationReceipt(String fixtureId, Instant startsAt, Instant endsAt) {}
