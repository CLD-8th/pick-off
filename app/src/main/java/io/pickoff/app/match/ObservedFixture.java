package io.pickoff.app.match;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import java.time.LocalDate;
import org.jspecify.annotations.Nullable;

/** 공급자가 보고한 한 대진. 홈·원정 팀 ID는 공급자의 순서를 보존한다. */
public record ObservedFixture(
        @NotNull @Valid Request request,
        @NotNull @Valid Identity identity,
        @NotBlank String sourceFixtureId,
        @Nullable LocalDate sourceDate,
        @NotNull Phase phase,
        @Nullable String sourceStatus
) {
    public record Identity(@NotBlank String tournamentId, @Nullable String season,
                           @Nullable String homeTeamId, @Nullable String awayTeamId) {
        public boolean leagueFeed() { return StatPalSport.forTournament(tournamentId) != StatPalSport.SOCCER; }
    }

    /** 공유 응답도 최초 GET의 식별자와 시각을 쓴다. 요청 대상 대회·날짜는 상세 응답의 내용과 따로 보존한다. */
    public record Request(@NotNull Endpoint endpoint, @NotBlank String requestId, @Nullable String tournamentId,
                          @Nullable LocalDate requestedDate, @NotNull Instant startedAt, @NotNull Instant checkedAt,
                          @Nullable Instant providerUpdatedAt) {
        public @Nullable Instant trackingOrderTime() {
            return StatPalSport.forTournament(tournamentId) == StatPalSport.SOCCER ? providerUpdatedAt : startedAt;
        }

        public boolean coversLive(Identity identity) {
            return endpoint == Endpoint.LIVE && requestedDate == null
                    && (identity.leagueFeed() ? identity.tournamentId().equals(tournamentId) : tournamentId == null)
                    && trackingOrderTime() != null && !trackingOrderTime().isAfter(checkedAt);
        }

        public boolean coversDetail(Identity identity, @Nullable LocalDate day) {
            return endpoint == Endpoint.DETAIL && identity.tournamentId().equals(tournamentId) && day != null
                    && (identity.leagueFeed() ? requestedDate == null : day.equals(requestedDate));
        }
    }

    public enum Endpoint { SCHEDULE, LIVE, DETAIL, STANDINGS, HEAD_TO_HEAD, PREMATCH_ODDS, LINEUPS }

    public enum Phase { SCHEDULED, LIVE, DELAYED, INTERRUPTED, POSTPONED, FINISHED, CANCELLED, UNKNOWN }
}
