package io.pickoff.app.feed;

import io.pickoff.app.match.ObservedFixture;
import java.time.Instant;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/** 검증한 공유 데이터. 재사용해도 원래 요청 ID·DB 시각·슬롯을 보존한다. */
public record SharedFeed(FeedScope scope, Instant slotUtc, ObservedFixture.Request request,
                         int sourceStatus, @Nullable JsonNode data) {}
