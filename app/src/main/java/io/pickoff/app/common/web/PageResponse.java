package io.pickoff.app.common.web;

import java.util.List;
import org.jspecify.annotations.Nullable;

public record PageResponse<T>(List<T> items, @Nullable String nextCursor) {}
