package io.pickoff.app.operations.dto;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

public record BigMatchReservationView(String fixtureId, String leagueName, @Nullable String homeName,
                                      @Nullable String awayName, Instant startsAt, Instant endsAt,
                                      Window window, @Nullable Instant publishedAt) {
    public enum Window { UPCOMING, ACTIVE, ENDED }
}
