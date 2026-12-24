package io.pickoff.app.match;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** 미시작 편성의 공식 관측. 새 킥오프가 미정이면 kickoffAt은 null이다. */
public record ScheduleObservation(@NotNull @Valid RoundKey expectedRound, @NotNull @Valid ObservedFixture fixture,
                                  @Nullable Instant kickoffAt) {}
