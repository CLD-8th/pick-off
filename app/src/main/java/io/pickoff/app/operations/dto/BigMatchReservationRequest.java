package io.pickoff.app.operations.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

@Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE,
        description = "빅매치 트래픽을 적용할 구간. 시작 시각은 포함하고 종료 시각은 제외한다. "
                + "구간은 최소 5분이며 두 시각 모두 UTC로 환산해 MySQL DATETIME(6)에 저장할 수 있어야 한다.")
public record BigMatchReservationRequest(
        @NotNull @Schema(pattern = TIMESTAMP) Instant startsAt,
        @NotNull @Schema(pattern = TIMESTAMP) Instant endsAt) {
    private static final Duration MINIMUM_WINDOW = Duration.ofMinutes(5);
    private static final Instant MIN_MYSQL_DATETIME = Instant.parse("1000-01-01T00:00:00Z");
    private static final Instant MAX_MYSQL_DATETIME_EXCLUSIVE = Instant.parse("+10000-01-01T00:00:00Z");
    private static final String TIMESTAMP = "^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}"
            + "(?:\\.[0-9]{1,6})?(?:Z|[+-][0-9]{2}:[0-9]{2})(?![\\s\\S])";
    private static final Pattern TIMESTAMP_FORMAT = Pattern.compile(TIMESTAMP);

    @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
    static BigMatchReservationRequest fromJson(Map<String, JsonNode> fields) {
        if (!Set.of("startsAt", "endsAt").containsAll(fields.keySet())) {
            throw new IllegalArgumentException("빅매치 예약에는 startsAt과 endsAt만 보낼 수 있습니다.");
        }
        return new BigMatchReservationRequest(readTime(fields.get("startsAt")), readTime(fields.get("endsAt")));
    }

    private static @Nullable Instant readTime(@Nullable JsonNode value) {
        if (value == null || value.isNull()) return null;
        if (!value.isString() || !TIMESTAMP_FORMAT.matcher(value.stringValue()).matches()) {
            throw new IllegalArgumentException("예약 시각에는 시간대를 포함한 ISO 8601 문자열을 사용하고 소수점 이하는 6자리까지 입력하세요.");
        }
        return OffsetDateTime.parse(value.stringValue()).toInstant();
    }

    @AssertTrue
    @JsonIgnore
    @Schema(hidden = true)
    public boolean isWindowDurationValid() {
        return startsAt == null || endsAt == null
                || Duration.between(startsAt, endsAt).compareTo(MINIMUM_WINDOW) >= 0;
    }

    @AssertTrue
    @JsonIgnore
    @Schema(hidden = true)
    public boolean isWindowStorageRangeValid() {
        return fitsMysqlDatetime(startsAt) && fitsMysqlDatetime(endsAt);
    }

    private static boolean fitsMysqlDatetime(@Nullable Instant timestamp) {
        return timestamp == null || (!timestamp.isBefore(MIN_MYSQL_DATETIME)
                && timestamp.isBefore(MAX_MYSQL_DATETIME_EXCLUSIVE));
    }
}
