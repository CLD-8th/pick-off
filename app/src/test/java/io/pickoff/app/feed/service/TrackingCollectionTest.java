package io.pickoff.app.feed.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.time.CollectionSlot;
import io.pickoff.app.feed.*;
import io.pickoff.app.match.*;
import io.pickoff.app.match.CollectionTargets.*;
import io.pickoff.app.match.service.MatchService;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

import java.math.BigInteger;
import java.time.*;
import java.util.List;
import java.util.stream.IntStream;

class TrackingCollectionTest {
    static final JsonMapper JSON = JsonMapper.builder().build();
    static final Instant START = Instant.parse("2026-12-05T15:00:00Z");

    static Target target(int id) {
        var pair = new ObservedFixture.Identity(id < 5 ? "3037" : "3232", "2026", "1", "2");
        return new Target(
                new RoundKey(new FixtureId(BigInteger.valueOf(id)), 1),
                pair,
                new TournamentStage(null, null),
                "" + id,
                LocalDate.parse("2026-12-05"),
                new TrackingReservation(START, TrackingStage.LIVE),
                START,
                START.minusSeconds(86400),
                false);
    }

    @Test
    void nflRechecksTheSeasonScheduleAfterTheCurrentPlaysCouldNotConfirmTheScore() {
        var matches = mock(MatchService.class);
        var tracking = new TrackingCollection(matches);
        for (boolean recheck : List.of(false,true)) {
            var old = target(1);
            var nfl = new Target(old.round(), new ObservedFixture.Identity("nfl","2026","1","2"), old.tournamentStage(),
                    "55", old.sourceDate(), new TrackingReservation(START,TrackingStage.DETAIL,recheck), START, START, false);
            when(matches.reserveTrackingDetail(nfl,START,false)).thenReturn(java.util.Optional.of(nfl));
            var jobs = tracking.discover(new CollectionTargets(List.of("nfl"),List.of(nfl)),START);
            assertEquals(new FeedScope.Detail("nfl",null,recheck),jobs.getFirst().scope());
        }
    }

    @Test
    void sevenMatchesAcrossTwoLeaguesGenerateExactly240LiveSlotsInOneHour() {
        var matches = mock(MatchService.class);
        var tracking = new TrackingCollection(matches);
        var targets =
                new CollectionTargets(
                        List.of("3037", "3232"),
                        IntStream.rangeClosed(1, 7)
                                .mapToObj(TrackingCollectionTest::target)
                                .toList());
        var slots = new java.util.HashSet<Instant>();
        for (int second = 0; second < 3600; second += 15) {
            var jobs = tracking.discover(targets, START.plusSeconds(second + 3));
            assertEquals(1, jobs.size());
            var job = jobs.getFirst();
            assertEquals(new FeedScope.Live(), job.scope());
            assertEquals(targets.fixtures(), job.targets());
            assertTrue(slots.add(job.slotUtc()));
        }
        assertEquals(240, slots.size());
        assertTrue(tracking.discover(new CollectionTargets(List.of(), List.of()), START).isEmpty());
        verifyNoInteractions(matches);
    }

    @Test
    void onlyFtCountsAndScoreZeroSurvivesWhileMalformedScoresStayAbsent() {
        var scope = new FeedScope.Live();
        String row =
                """
                {"main_id":"1","date":"05.12.2026","time":"00:00","status":"AET",
                "home":{"id":"1","goals":"3"},"away":{"id":"2","goals":"?"},"ft":{"home_goals":"0","away_goals":0},
                "et":{"home_goals":3,"away_goals":0},"penalties":{"home_goals":5,"away_goals":3},
                "match_context":{"team_lineups":false},"events":[{}]}
                """;
        String envelope =
                """
                {"live_matches":{"updated_ts":%d,"league":[{"id":"999","match":[]},{"id":"3037","match":%s}]}}
                """;
        var req =
                new ObservedFixture.Request(
                        ObservedFixture.Endpoint.LIVE,
                        "live",
                        null,
                        null,
                        START,
                        START.plusSeconds(1),
                        START);
        var job = new FeedJob(scope, START, List.of(target(1)));
        for (String status : List.of("AET", "FT_PEN", "00:00", "Pen.")) {
            var projected =
                    TrackingData.project(
                            scope,
                            JSON.readTree(
                                    envelope.formatted(
                                            START.getEpochSecond(), row.replace("AET", status))));
            assertFalse(projected.toString().contains("events"));
            var found =
                    new TrackingData(job, new SharedFeed(scope, START, req, 200, projected))
                            .candidates(target(1), req)
                            .getFirst();
            assertEquals(3, found.content().homeGoals());
            assertNull(found.content().awayGoals());
            assertEquals(false, found.lineupsAvailable());
            if (status.startsWith("AET") || status.startsWith("FT_"))
                assertEquals(
                        new ResultEvidence.Score(0, 0),
                        ((ResultEvidence.Finished) found.evidence()).score());
            else
                assertEquals(
                        status.equals("00:00")
                                ? ObservedFixture.Phase.SCHEDULED
                                : ObservedFixture.Phase.UNKNOWN,
                        found.fixture().phase());
        }
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        TrackingData.project(
                                scope,
                                JSON.readTree(envelope.formatted(START.toEpochMilli(), row))));
        assertEquals(START.plusSeconds(15), CollectionSlot.after(START));
    }
}
