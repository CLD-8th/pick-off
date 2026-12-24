package io.pickoff.app.match.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.pickoff.app.common.web.RequestJson;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.media.Schema.AdditionalPropertiesValue;
import jakarta.validation.Valid;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.UUID;
import org.hibernate.validator.constraints.CodePointLength;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

/** 수동 축구 경기 명령의 전송 형식과 값 제약. */
public final class ManualFixtureRequests {
    // JSON Schema의 pattern은 부분 일치다. 마지막 줄바꿈까지 값의 일부로 검사한다.
    private static final String END = "(?![\\s\\S])";
    private static final String DECIMAL_ODDS = "^[1-9][0-9]{0,9}(\\.[0-9]{1,6})?" + END;
    private static final String UUID_FORMAT = "^[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}" + END;
    private static final String OFFSET_TIME = "^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}"
            + "(?:\\.[0-9]{1,6})?(?:Z|[+-][0-9]{2}:[0-9]{2})" + END;
    private static final java.util.regex.Pattern COMMAND_FORMAT = java.util.regex.Pattern.compile(UUID_FORMAT);
    private static final java.util.regex.Pattern TIME_FORMAT = java.util.regex.Pattern.compile(OFFSET_TIME);
    private static final Instant MIN_KICKOFF = Instant.parse("1000-01-02T00:00:00Z");
    private static final Instant MAX_KICKOFF_EXCLUSIVE = Instant.parse("+10000-01-01T00:00:00Z");
    private static final Set<String> ENTITY_FIELDS = Set.of("existingId", "newName");
    // Java 21 String.strip()이 제거하는 Character.isWhitespace 범위를 JSON Schema에서도 사용한다.
    private static final String STRIP_SPACE = "\\u0009-\\u000d\\u001c-\\u0020\\u1680\\u2000-\\u2006"
            + "\\u2008-\\u200a\\u2028\\u2029\\u205f\\u3000";
    private static final String NEW_NAME = "^[" + STRIP_SPACE + "]*[^" + STRIP_SPACE + "]"
            + "[\\s\\S]{0,159}[" + STRIP_SPACE + "]*" + END;

    private ManualFixtureRequests() {}

    @Schema(name = "ManualFixtureRegistration", additionalProperties = AdditionalPropertiesValue.FALSE)
    @JsonDeserialize(using = RegistrationReader.class)
    public record Registration(
            @NotNull @Schema(pattern = UUID_FORMAT) UUID commandId,
            @NotNull @Valid EntityRef league,
            @NotNull @Valid EntityRef home,
            @NotNull @Valid EntityRef away,
            @NotBlank @CodePointLength(max = 32) @Schema(minLength = 1, maxLength = 32) String seasonKey,
            @NotNull @Schema(pattern = OFFSET_TIME) Instant startsAt,
            @NotBlank @CodePointLength(max = 500) @Schema(minLength = 1, maxLength = 500) String evidence
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(name = "ManualFixtureEntityRef", additionalProperties = AdditionalPropertiesValue.FALSE,
            description = "기존 내부 ID 또는 신규 표시명 중 하나를 보낸다.")
    public record EntityRef(
            @Nullable @Pattern(regexp = "[1-9][0-9]{0,19}") @DecimalMax("18446744073709551615") String existingId,
            @Nullable @CodePointLength(max = 160)
            @Schema(minLength = 1, pattern = NEW_NAME, description = "앞뒤 공백을 제거한 이름은 1~160자다.") String newName
    ) {
        public EntityRef {
            if (newName != null) newName = newName.strip();
        }

        @AssertTrue
        @JsonIgnore
        @Schema(hidden = true)
        public boolean isSingleReference() {
            return existingId == null ? newName != null && !newName.isBlank() : newName == null;
        }
    }

    @Schema(name = "ManualFixtureOdds", additionalProperties = AdditionalPropertiesValue.FALSE)
    @JsonDeserialize(using = OddsReader.class)
    public record Odds(
            @NotNull @Schema(pattern = UUID_FORMAT) UUID commandId,
            @NotNull @Min(1) @Max(4_294_967_295L) Long expectedRevision,
            @NotNull @Pattern(regexp = DECIMAL_ODDS) String home,
            @NotNull @Pattern(regexp = DECIMAL_ODDS) String draw,
            @NotNull @Pattern(regexp = DECIMAL_ODDS) String away,
            @NotBlank @CodePointLength(max = 500) @Schema(minLength = 1, maxLength = 500) String evidence
    ) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(name = "ManualFixtureSchedule", additionalProperties = AdditionalPropertiesValue.FALSE)
    @JsonDeserialize(using = ScheduleReader.class)
    public record Schedule(
            @NotNull @Schema(pattern = UUID_FORMAT) UUID commandId,
            @NotNull @Min(1) @Max(4_294_967_295L) Long expectedRevision,
            @NotNull ScheduleAction action,
            @Nullable @Schema(pattern = OFFSET_TIME, description = "RESCHEDULE일 때만 새 예정 킥오프를 보낸다.") Instant startsAt,
            @NotBlank @CodePointLength(max = 500) @Schema(minLength = 1, maxLength = 500) String evidence
    ) {
        @AssertTrue
        @JsonIgnore
        @Schema(hidden = true)
        public boolean isStartTimeApplicable() {
            return (action == ScheduleAction.RESCHEDULE) == (startsAt != null);
        }
    }

    public enum ScheduleAction { RESCHEDULE, POSTPONE, START, CANCEL }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(name = "ManualFixtureResult", additionalProperties = AdditionalPropertiesValue.FALSE,
            description = "HOLD는 근거만, CONFIRM은 양쪽 정규시간 점수와 근거를 보낸다.")
    @JsonDeserialize(using = ResultReader.class)
    public record Result(
            @NotNull @Schema(pattern = UUID_FORMAT) UUID commandId,
            @NotNull @Min(1) @Max(4_294_967_295L) Long expectedRevision,
            @NotNull ResultAction action,
            @Nullable @Min(0) @Max(65535) Integer homeGoals,
            @Nullable @Min(0) @Max(65535) Integer awayGoals,
            @NotBlank @CodePointLength(max = 500) @Schema(minLength = 1, maxLength = 500) String evidence
    ) {
        @AssertTrue
        @JsonIgnore
        @Schema(hidden = true)
        public boolean isScoreApplicable() {
            return action == ResultAction.CONFIRM ? homeGoals != null && awayGoals != null
                    : homeGoals == null && awayGoals == null;
        }
    }

    public enum ResultAction { HOLD, CONFIRM }

    public static final class RegistrationReader extends ValueDeserializer<Registration> {
        private static final Set<String> FIELDS = Set.of("commandId", "league", "home", "away", "seasonKey", "startsAt", "evidence");

        @Override
        public Registration deserialize(JsonParser parser, DeserializationContext context) {
            var fields = RequestJson.read(parser, FIELDS);
            return new Registration(uuid(fields.text("commandId")), entity(fields.object("league", ENTITY_FIELDS)),
                    entity(fields.object("home", ENTITY_FIELDS)), entity(fields.object("away", ENTITY_FIELDS)),
                    fields.text("seasonKey"), timestamp(fields.text("startsAt")), fields.text("evidence"));
        }
    }

    public static final class OddsReader extends ValueDeserializer<Odds> {
        private static final Set<String> FIELDS = Set.of("commandId", "expectedRevision", "home", "draw", "away", "evidence");

        @Override
        public Odds deserialize(JsonParser parser, DeserializationContext context) {
            var fields = RequestJson.read(parser, FIELDS);
            return new Odds(uuid(fields.text("commandId")), fields.integer("expectedRevision"), fields.text("home"),
                    fields.text("draw"), fields.text("away"), fields.text("evidence"));
        }
    }

    public static final class ScheduleReader extends ValueDeserializer<Schedule> {
        private static final Set<String> FIELDS = Set.of("commandId", "expectedRevision", "action", "startsAt", "evidence");

        @Override
        public Schedule deserialize(JsonParser parser, DeserializationContext context) {
            var fields = RequestJson.read(parser, FIELDS);
            var action = action(ScheduleAction.class, fields.text("action"));
            var startsAt = timestamp(fields.text("startsAt"));
            if (action != ScheduleAction.RESCHEDULE && fields.has("startsAt")) action = null;
            return new Schedule(uuid(fields.text("commandId")), fields.integer("expectedRevision"), action,
                    startsAt, fields.text("evidence"));
        }
    }

    public static final class ResultReader extends ValueDeserializer<Result> {
        private static final Set<String> FIELDS = Set.of("commandId", "expectedRevision", "action", "homeGoals", "awayGoals", "evidence");

        @Override
        public Result deserialize(JsonParser parser, DeserializationContext context) {
            var fields = RequestJson.read(parser, FIELDS);
            var action = action(ResultAction.class, fields.text("action"));
            Integer home = goals(fields.integer("homeGoals"));
            Integer away = goals(fields.integer("awayGoals"));
            if (action == ResultAction.HOLD && (fields.has("homeGoals") || fields.has("awayGoals"))) action = null;
            return new Result(uuid(fields.text("commandId")), fields.integer("expectedRevision"), action,
                    home, away, fields.text("evidence"));
        }
    }

    private static @Nullable EntityRef entity(@Nullable RequestJson fields) {
        if (fields == null) return null;
        var id = fields.text("existingId");
        var name = fields.text("newName");
        if ((id == null && fields.has("existingId")) || (name == null && fields.has("newName"))) return null;
        return new EntityRef(id, name);
    }

    private static @Nullable UUID uuid(@Nullable String input) {
        return input != null && COMMAND_FORMAT.matcher(input).matches() ? UUID.fromString(input) : null;
    }

    private static @Nullable Instant timestamp(@Nullable String input) {
        if (input == null || !TIME_FORMAT.matcher(input).matches()) return null;
        try {
            // MySQL에 저장할 UTC 킥오프와 T−24시간 접수 시작을 함께 검증한다.
            var kickoff = OffsetDateTime.parse(input).toInstant();
            return kickoff.isBefore(MIN_KICKOFF) || !kickoff.isBefore(MAX_KICKOFF_EXCLUSIVE) ? null : kickoff;
        } catch (DateTimeParseException invalidDate) {
            return null;
        }
    }

    private static @Nullable Integer goals(@Nullable Long value) {
        return value != null && value >= 0 && value <= 65_535 ? value.intValue() : null;
    }

    private static <E extends Enum<E>> @Nullable E action(Class<E> type, @Nullable String input) {
        if (input == null) return null;
        try {
            return Enum.valueOf(type, input);
        } catch (IllegalArgumentException unsupported) {
            return null;
        }
    }
}
