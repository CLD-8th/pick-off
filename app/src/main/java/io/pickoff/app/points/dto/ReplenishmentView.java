package io.pickoff.app.points.dto;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

public record ReplenishmentView(State state, String balance, String unsettledPoints, @Nullable Instant nextClaimAt) {
    public enum State { DISABLED, ELIGIBLE, ABOVE_LIMIT, COOLDOWN, GRANTED }
}
