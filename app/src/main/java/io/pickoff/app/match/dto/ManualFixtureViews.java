package io.pickoff.app.match.dto;

import io.pickoff.app.match.ObservedFixture.Phase;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

public final class ManualFixtureViews {
    private ManualFixtureViews() {}

    @Schema(name = "ManualFixtureState")
    public record State(String fixtureId, String leagueId, String homeTeamId, String awayTeamId,
                        long roundNo, long revision, Phase phase, @Nullable Instant startsAt,
                        @Nullable Instant closesAt) {}

    @Schema(name = "ManualFixtureReceipt")
    public record Receipt(UUID commandId, Action action, State state, Instant recordedAt) {}

    public enum Action { REGISTER, PUBLISH_ODDS, CHANGE_SCHEDULE, HOLD_RESULT, CONFIRM_RESULT }
}
