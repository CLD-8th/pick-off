package io.pickoff.app.match;

import java.math.BigInteger;
import java.time.Instant;

/** 새 수동 경기의 커밋 후 공개 일정과 활성 대회 목록을 갱신하는 근거. */
public record ManualFixtureRegistered(BigInteger leagueId, Instant startsAt, boolean leagueCreated) {}
