package io.pickoff.app.prediction.dto;

import io.pickoff.app.common.web.RequestJson;
import io.swagger.v3.oas.annotations.media.Schema;
import java.math.BigInteger;
import java.util.Set;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

/** JSON 원본 타입을 보존해 생략·null·문자열·정수를 구분한다. */
@JsonDeserialize(using = PlacePredictionRequest.Reader.class)
@Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public record PlacePredictionRequest(
        @Schema(implementation = Long.class, minimum = "1", maximum = "4294967295", defaultValue = "1",
                requiredMode = Schema.RequiredMode.NOT_REQUIRED) JsonNode roundNo,
        @Schema(implementation = String.class, allowableValues = {"HOME", "DRAW", "AWAY"},
                requiredMode = Schema.RequiredMode.REQUIRED) JsonNode side,
        @Schema(type = "integer", implementation = BigInteger.class, minimum = "1",
                description = "1P부터 접수 거래에서 확인한 가용 잔액까지의 정수",
                requiredMode = Schema.RequiredMode.REQUIRED) JsonNode stakePoints
) {
    public static final class Reader extends ValueDeserializer<PlacePredictionRequest> {
        private static final Set<String> FIELDS = Set.of("roundNo", "side", "stakePoints");

        @Override
        public PlacePredictionRequest deserialize(JsonParser parser, DeserializationContext context) {
            var body = RequestJson.read(parser, FIELDS);
            JsonNode round = body.value("roundNo");
            if (!round.isMissingNode() && (!round.isIntegralNumber() || !round.canConvertToLong()
                    || round.longValue() < 1 || round.longValue() > 4_294_967_295L)) {
                return context.reportInputMismatch(PlacePredictionRequest.class, "회차는 양의 unsigned 32비트 정수여야 합니다");
            }
            JsonNode selection = body.value("side");
            JsonNode stake = body.value("stakePoints");
            if (!selection.isString() || !stake.isIntegralNumber()) {
                return context.reportInputMismatch(PlacePredictionRequest.class, "선택지는 문자열, 투입액은 JSON 정수여야 합니다");
            }
            return new PlacePredictionRequest(round, selection, stake);
        }
    }
}
