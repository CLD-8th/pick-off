package io.pickoff.app.points.dto;

import io.pickoff.app.points.EntryKind;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

public record LedgerEntryView(String entryId, EntryKind kind, String deltaPoints, @Nullable String predictionId,
                              Instant createdAt) {}
