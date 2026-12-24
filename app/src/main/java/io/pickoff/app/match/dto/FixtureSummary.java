package io.pickoff.app.match.dto;

import io.pickoff.app.match.MarketState;
import io.pickoff.app.match.ObservedFixture.Phase;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

public record FixtureSummary(String fixtureId, String leagueId, @Nullable Team home, @Nullable Team away,
                             Instant startsAt, Phase phase, @Nullable MarketState marketState,
                             @Nullable Instant closesAt,
                             @Schema(description = "공유 writer에서 확인한 신규 접수 가능 여부")
                             boolean acceptingPredictions, @Nullable Score score) {
    public FixtureSummary(String fixtureId, String leagueId, @Nullable Team home, @Nullable Team away,
                          Instant startsAt, Phase phase) {
        this(fixtureId, leagueId, home, away, startsAt, phase, null, null, false, null);
    }

    public record Team(String teamId, String name) {}
    public record Score(int homeGoals, int awayGoals) {}
}
