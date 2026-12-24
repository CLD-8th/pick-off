package io.pickoff.app.runtime.worker;

import static org.mockito.Mockito.*;

import io.pickoff.app.feed.client.TeamEmblemClient;
import io.pickoff.app.feed.repository.FeedCacheRepository;
import io.pickoff.app.match.repository.TeamEmblemRepository;
import java.math.BigInteger;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class TeamEmblemWorkerTest {
    @ParameterizedTest
    @CsvSource({"nba,2566", "nfl,3180", "nhl,2659"})
    void savesTheLeagueImageWithoutCreatingAJobThatTheSoccerWorkerCanClaim(String league, String sourceId) {
        var emblems = mock(TeamEmblemRepository.class);
        var provider = mock(TeamEmblemClient.class);
        var limits = mock(FeedCacheRepository.class);
        var team = new TeamEmblemRepository.LeagueTeam(BigInteger.ONE, sourceId, league);
        byte[] png = {1, 2, 3};
        when(limits.tryStartTeamEmblemDownload()).thenReturn(true);
        when(emblems.missingLeagueEmblems()).thenReturn(List.of(team));
        when(provider.hasLeagueLogo(league, sourceId)).thenReturn(true);
        when(limits.reserveLeagueEmblem(league, team.teamId(), Duration.ofMinutes(1))).thenReturn(true);
        when(provider.fetchLeagueLogo(league, sourceId)).thenReturn(new TeamEmblemClient.Image(png));

        new TeamEmblemWorker(emblems, provider, limits, Clock.systemUTC()).runOne();

        verify(emblems, never()).claim();
        verify(emblems).saveLeagueEmblem(eq(team), same(png), argThat(hash -> hash.length == 32));
    }

    @Test
    void datedThrottleDefersBothStoresUntilTheProviderDeadline() {
        var clock = Clock.fixed(Instant.parse("2030-01-01T00:00:00.750Z"), ZoneOffset.UTC);
        var emblems = mock(TeamEmblemRepository.class);
        var provider = mock(TeamEmblemClient.class);
        var limits = mock(FeedCacheRepository.class);
        var claim = new TeamEmblemRepository.Claim(BigInteger.ONE, "7", "claim");
        when(limits.tryStartTeamEmblemDownload()).thenReturn(true);
        when(emblems.claim()).thenReturn(Optional.of(claim));
        when(provider.fetchSoccer("7")).thenReturn(new TeamEmblemClient.Throttled("Tue, 01 Jan 2030 00:02:00 GMT"));

        new TeamEmblemWorker(emblems, provider, limits, clock).runOne();

        verify(limits).deferTeamEmblemDownloads(Duration.ofSeconds(120));
        verify(emblems).retry(claim, Duration.ofSeconds(120));
    }
}
