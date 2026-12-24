package io.pickoff.app.prediction.dto;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import io.pickoff.app.match.MarketState;
import io.pickoff.app.match.dto.FixtureDetail;
import io.pickoff.app.match.dto.FixturePreview;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** 개인 상세의 기존 영수증 필드는 최상위에 유지하고, 예측이 속한 회차의 봉인본을 함께 표시한다. */
public record PredictionReceiptDetail(@JsonUnwrapped PredictionReceipt receipt,
                                      @Schema(description = "해당 회차의 마감 고정본. 봉인 전에는 null")
                                      @Nullable SealedRound sealedRound) {
    public PredictionReceiptDetail {
        Objects.requireNonNull(receipt);
        if (sealedRound != null && receipt.roundNo() != sealedRound.market().roundNo()) {
            throw new IllegalArgumentException("영수증과 봉인본의 회차가 다릅니다");
        }
    }

    public record SealedRound(@Schema(description = "봉인 시점의 시장. state는 CLOSED이며 closedAt은 필수")
                              FixtureDetail.Market market, FixturePreview preview) {
        public SealedRound {
            Objects.requireNonNull(market);
            Objects.requireNonNull(preview);
            if (market.state() != MarketState.CLOSED || market.closedAt() == null) {
                throw new IllegalArgumentException("마감 시각을 기록한 봉인 시장이 필요합니다");
            }
        }
    }
}
