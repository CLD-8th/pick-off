package io.pickoff.app.match.dto;

import io.pickoff.app.match.MarketPrices;
import io.pickoff.app.match.MarketPrices.Side;
import io.pickoff.app.match.MarketState;
import io.pickoff.app.match.ObservedFixture.Phase;
import io.pickoff.app.match.dto.FixtureSummary.Team;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.Map;
import org.jspecify.annotations.Nullable;

public record FixtureDetail(String fixtureId, String leagueId, String sportCode, @Nullable Team home,
                            @Nullable Team away, @Nullable Instant startsAt, Phase phase,
                            Market market, FixturePreview preview, @Nullable Score score, @Nullable Result result) {
    public record Market(long roundNo, MarketState state, MarketPrices.Availability availability,
                         @Nullable @Schema(description = "통상 예정 킥오프 5분 전인 신규 접수 기한") Instant closesAt,
                         @Nullable Instant closedAt, MarketPrices.Basis basis,
                         Map<Side, String> odds, @Nullable String bookmaker,
                         @Nullable Instant quotedAt, @Nullable Instant quoteCheckedAt) {}

    public record Score(@Nullable Integer homeGoals, @Nullable Integer awayGoals,
                        @Nullable Instant feedAt, @Nullable Instant checkedAt) {}

    public record Result(Decision decision, Reason reason, @Nullable Side winner,
                         @Nullable Integer scoreHome, @Nullable Integer scoreAway, Instant decidedAt) {}
    public enum Decision { FINAL, VOID }
    public enum Reason { NORMAL, CANCELLED, REPLACED }
}
