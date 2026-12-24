package io.pickoff.app.match;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** 회차가 봉인될 때의 게시본. 섹션 행이 한 번도 없었던 경우와 UNAVAILABLE로 확인한 경우를 구분한다. */
public record RoundSnapshot(RoundKey round, @Nullable Instant closesAt, Instant closedAt, MarketPrices prices,
                            @Nullable Preview standings, @Nullable Preview headToHead, @Nullable Preview lineups) {
    public enum Section { STANDINGS, H2H, LINEUPS }

    public enum Display { AVAILABLE, PROJECTED, CONFIRMED, UNAVAILABLE }

    /** dataJson은 게시한 JSON 객체다. 이전 봉인본에 없는 원 요청·공급자 시각은 null로 읽는다. */
    public record Preview(Display state, @Nullable String dataJson, @Nullable Instant requestedAt,
                          Instant checkedAt, @Nullable Instant sourceAt) {}
}
