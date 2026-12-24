package io.pickoff.app.match;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.match.ObservedFixture.Phase;
import java.math.BigInteger;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** 한 대회의 KST 하루 편성. 경기 시작 시각이 확정된 행을 담고 이름은 별도로 조회한다. */
public record CalendarEntry(FixtureId fixtureId, Instant startsAt, @Nullable BigInteger homeTeamId,
                            @Nullable BigInteger awayTeamId, Phase phase) {}
