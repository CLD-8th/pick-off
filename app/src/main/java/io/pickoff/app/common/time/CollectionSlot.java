package io.pickoff.app.common.time;

import java.time.Instant;

/** UTC 기준 15초 수집 경계. 다음 경계는 정각인 입력보다도 엄격히 늦다. */
public final class CollectionSlot {
    public static final int SECONDS = 15;

    private CollectionSlot() {}

    public static Instant at(Instant time) {
        return Instant.ofEpochSecond(Math.floorDiv(time.getEpochSecond(), SECONDS) * SECONDS);
    }

    public static Instant after(Instant time) {
        return at(time).plusSeconds(SECONDS);
    }
}
