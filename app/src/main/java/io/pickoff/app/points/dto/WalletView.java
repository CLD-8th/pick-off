package io.pickoff.app.points.dto;

import java.time.Instant;

public record WalletView(String balance, Instant updatedAt) {}
