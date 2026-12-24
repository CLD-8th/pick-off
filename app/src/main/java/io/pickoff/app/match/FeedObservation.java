package io.pickoff.app.match;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** 원 GET 근거와 적용할 내부 회차를 함께 전달한다. 공급자 응답 공유와 경기별 게시는 별개다. */
public record FeedObservation(RoundKey round, ObservedFixture.Identity identity, ObservedFixture.Request request,
                              @NotNull @Valid Payload payload) {
    public sealed interface Payload permits Prices, Preview, Live {}
    public record Prices(@NotNull @Valid CollectionTargets.PreviewReservation reservation,
                         MarketPrices.Availability availability, @Nullable @Valid PriceSet quote) implements Payload {}
    /** GET에서 확인한 한 업체의 원 가격. 경기별 게시 시각은 잠금 뒤 writer에서 별도로 정한다. */
    public record PriceSet(@NotBlank String marketId, @NotBlank String bookmakerId, @NotBlank String bookmakerName,
                           @NotNull @DecimalMin("1") @Digits(integer = 10, fraction = 6) BigDecimal home,
                           @Nullable @DecimalMin("1") @Digits(integer = 10, fraction = 6) BigDecimal draw,
                           @NotNull @DecimalMin("1") @Digits(integer = 10, fraction = 6) BigDecimal away,
                           @Nullable Instant quotedAt) {}
    public record Preview(@NotNull @Valid CollectionTargets.PreviewReservation reservation,
                          RoundSnapshot.Section section, RoundSnapshot.Preview value,
                          @Nullable Long headToHeadFinalCount) implements Payload {}
    public record Live(String sourceFixtureId, ObservedFixture.Phase phase, @NotNull @Valid LiveContent content,
                       @Nullable Boolean lineupsAvailable) implements Payload {}

    /** 같은 공급자 갱신 시각에 대조할 서명의 원값. GET 식별자·수신 시각·선발 힌트는 별도다. */
    public record LiveContent(@Nullable String sourceStatus,
                              @Nullable @Min(0) @Max(65535) Integer homeGoals,
                              @Nullable @Min(0) @Max(65535) Integer awayGoals,
                              @Nullable @Min(0) @Max(65535) Integer ftHome,
                              @Nullable @Min(0) @Max(65535) Integer ftAway) {}

    /** 각 표시명은 fixture.identity의 같은 쪽 팀 ID에 대응하며 팀·시각 미정 편성도 보존한다. */
    public record ScheduleEntry(ObservedFixture fixture, List<Alias> aliases, @Nullable Instant kickoffAt,
                                @Nullable String homeTeamName, @Nullable String awayTeamName,
                                @NotNull TournamentStage tournamentStage) {}
    /** 배당·라이브의 번호 관측. 기존 번호와 대진으로 경기를 확인한 뒤에만 추가한다. */
    public record SourceIds(ObservedFixture.Request request, ObservedFixture.Identity identity,
                            @Nullable LocalDate sourceDate, List<Alias> aliases) {
        public SourceIds { aliases = List.copyOf(aliases); }
    }

    public enum IdKind {
        MAIN("main_id"), FALLBACK_1("fallback_id_1"), FALLBACK_2("fallback_id_2"), FALLBACK_3("fallback_id_3");
        public final String field;
        IdKind(String field) { this.field = field; }
    }

    public record Alias(IdKind kind, String value) {
        public Alias {
            if (kind == null || value == null || value.isBlank() || value.getBytes(StandardCharsets.UTF_8).length > 64) {
                throw new IllegalArgumentException("종류와 최대 64바이트의 외부 경기 번호가 필요합니다");
            }
        }
    }
}
