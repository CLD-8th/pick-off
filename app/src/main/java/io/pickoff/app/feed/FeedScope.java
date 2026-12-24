package io.pickoff.app.feed;

import io.pickoff.app.common.time.CollectionSlot;
import io.pickoff.app.match.StatPalSport;
import java.time.LocalDate;
import org.jspecify.annotations.Nullable;

/** StatPal GET 하나의 공개 경로·쿼리. 인증 키는 전송 어댑터가 관리한다. */
public sealed interface FeedScope {
    default @Nullable String tournamentId() { return null; }

    default StatPalSport sport() { return StatPalSport.forTournament(tournamentId()); }

    default boolean bulk() {
        return sport() != StatPalSport.SOCCER && (this instanceof Schedule || this instanceof PrematchOdds
                || this instanceof Detail d && d.seasonSchedule());
    }

    default int slotSeconds() {
        if (this instanceof Schedule) return 3_600;
        return bulk() ? 180 : CollectionSlot.SECONDS;
    }

    record Schedule(String tournamentId) implements FeedScope {}
    record Standings(String tournamentId, String querySeason) implements FeedScope {}
    record HeadToHead(String firstTeamId, String secondTeamId, long finalCount) implements FeedScope {}
    record PrematchOdds(String tournamentId) implements FeedScope {}
    record Lineups(String sourceFixtureId) implements FeedScope {}
    record Live(@Nullable String tournamentId) implements FeedScope {
        public Live() { this(null); }
    }
    record Detail(String tournamentId, @Nullable LocalDate sourceDate, boolean seasonSchedule) implements FeedScope {
        public Detail(String tournamentId, LocalDate sourceDate) { this(tournamentId, sourceDate, false); }
    }
}
