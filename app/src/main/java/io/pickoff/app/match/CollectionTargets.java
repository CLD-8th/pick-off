package io.pickoff.app.match;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.jspecify.annotations.Nullable;

/** 같은 writer 조회에서 얻은 운영 대회와 현재 필요한 경기별 수집 작업. */
public record CollectionTargets(List<String> tournamentIds, List<Target> fixtures) {
    public record Target(RoundKey round, ObservedFixture.Identity identity, TournamentStage tournamentStage,
                         @Nullable String sourceFixtureId, @Nullable LocalDate sourceDate, @NotNull @Valid Reservation reservation,
                         Instant dueAt, @Nullable Instant evidenceNotBefore, boolean lineupsConfirmed,
                         @Nullable PreviewWork work) {
        public Target(RoundKey round, ObservedFixture.Identity identity, TournamentStage tournamentStage,
                      @Nullable String sourceFixtureId, @Nullable LocalDate sourceDate, Reservation reservation,
                      Instant dueAt, @Nullable Instant evidenceNotBefore, boolean lineupsConfirmed) {
            this(round, identity, tournamentStage, sourceFixtureId, sourceDate, reservation, dueAt, evidenceNotBefore, lineupsConfirmed, null);
        }

        public Target atStage(PreviewStage stage) {
            var kickoff = ((PreviewReservation) reservation).kickoffAt();
            return new Target(round, identity, tournamentStage, sourceFixtureId, sourceDate,
                    new PreviewReservation(kickoff,stage,tournamentStage),kickoff.minusSeconds(stage.leadSeconds),
                    evidenceNotBefore,lineupsConfirmed);
        }

        public Target withWork(PreviewWork assigned) {
            boolean fresh = assigned.item() == ObservedFixture.Endpoint.LINEUPS || assigned.item() == ObservedFixture.Endpoint.PREMATCH_ODDS;
            return new Target(round, identity, tournamentStage, sourceFixtureId, sourceDate, reservation, dueAt,
                    fresh ? evidenceNotBefore : null, lineupsConfirmed, assigned);
        }

        public Target {
            if (reservation instanceof PreviewReservation preview && !preview.tournamentStage().equals(tournamentStage)) {
                throw new IllegalArgumentException("프리뷰 예약과 수집 대상의 대회 단계가 다릅니다");
            }
        }
    }

    /** 원본을 찾을 실제 전송 슬롯. 복구 슬롯을 배정해도 같은 DB 예약이다. */
    public record PreviewWork(long id, ObservedFixture.Endpoint item, Instant slot, boolean recovery) {}

    public enum PreviewResult { PUBLISHED, RETAINED, SKIPPED }

    public sealed interface Reservation permits PreviewReservation, TrackingReservation {}

    /** 조회 시점과 편성의 대회 단계를 각각 고정한다. 공유 raw를 재사용해도 원래 대상의 값을 전달한다. */
    public record PreviewReservation(@NotNull Instant kickoffAt, @NotNull PreviewStage stage,
                                     @NotNull TournamentStage tournamentStage) implements Reservation {}
    public enum PreviewStage {
        PREVIEW_24H(86400), PREVIEW_2H(7200), PREVIEW_1H(3600), PREVIEW_30M(1800);
        public final long leadSeconds;
        PreviewStage(long leadSeconds) { this.leadSeconds = leadSeconds; }
    }

    public record TrackingReservation(@Nullable Instant kickoffAt, @NotNull TrackingStage stage,
                                      boolean hourlyRecheck) implements Reservation {
        public TrackingReservation(@Nullable Instant kickoffAt, TrackingStage stage) { this(kickoffAt, stage, false); }
    }
    public enum TrackingStage { LIVE, DETAIL }
}
