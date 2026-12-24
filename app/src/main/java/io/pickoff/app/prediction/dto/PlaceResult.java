package io.pickoff.app.prediction.dto;

public record PlaceResult(Kind kind, PredictionReceipt receipt) {
    public enum Kind { CREATED, REPLAYED }
}
