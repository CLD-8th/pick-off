package io.pickoff.app.query.dto;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.util.List;

@Schema(requiredProperties = {"asOf", "items"})
public record LeaderboardView(
        Instant asOf,
        @ArraySchema(maxItems = 100, schema = @Schema(implementation = Entry.class)) List<Entry> items) {
    @Schema(name = "LeaderboardEntry", requiredProperties = {"rank", "nickname", "score"})
    public record Entry(@Schema(minimum = "1", maximum = "100") int rank, String nickname,
                        @Schema(pattern = "^(0|[1-9][0-9]*)$") String score) {}
}
