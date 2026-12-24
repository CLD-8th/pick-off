package io.pickoff.app.match.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigInteger;
import java.time.LocalDate;
import org.jspecify.annotations.Nullable;

public record FixtureListQuery(
        @NotNull LocalDate fromDate,
        @NotNull LocalDate toDate,
        @Nullable @Positive @DecimalMax("18446744073709551615") BigInteger leagueId,
        @Nullable String cursor,
        @Min(1) @Max(100) int limit
) {
    public FixtureListQuery(LocalDate date, @Nullable BigInteger leagueId, @Nullable String cursor, int limit) {
        this(date, date, leagueId, cursor, limit);
    }
}
