package io.pickoff.app.match.dto;

import io.pickoff.app.match.RoundSnapshot.Display;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import org.jspecify.annotations.Nullable;

public record FixturePreview(Section<Standings> standings, Section<HeadToHead> h2h, Section<Lineups> lineups) {
    /** 게시 전에는 시각과 data가 null이고 미제공을 확인했으면 확인 시각이 남는다. */
    public record Section<T>(Display state, @Nullable Instant checkedAt, @Nullable T data) {}

    public record Standings(Standing home, Standing away) {}
    public record Standing(int position, int points, @Nullable String recentForm) {}

    public record HeadToHead(List<PastMatch> matches) {}
    public record PastMatch(LocalDate date, String homeName, String awayName, int homeScore, int awayScore) {}

    public record Lineups(Lineup home, Lineup away) {}
    public record Lineup(@Nullable String formation, List<Player> startingXi) {}
    public record Player(String name, @Nullable String number, @Nullable String position) {}
}
