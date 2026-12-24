package io.pickoff.app.prediction.dto;

import io.pickoff.app.match.MarketPrices.Side;
import java.math.BigInteger;

public record PublicPredictionView(String nickname, Side side, BigInteger stakePoints) {}
