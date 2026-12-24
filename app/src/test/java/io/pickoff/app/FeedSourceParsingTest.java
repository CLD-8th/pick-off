package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.*;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.feed.*;
import io.pickoff.app.match.*;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

class FeedSourceParsingTest {
    private static final Instant SLOT = Instant.parse("2026-12-01T10:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String ROW = """
            {"main_id":"42","fallback_id_3":"third","date":"01.12.2026","time":"12:30",
             "status":"NS","home":{"id":"1"},"away":{"id":"2"}}
            """;

    private static final String INACTIVE_FINAL = """
            {"stage_id":"15153277","name":"Final","round":"Knockout","is_current":"False"}
            """;

    @ParameterizedTest
    @ValueSource(strings = {
            """
            "match":%1$s,"week":[{"match":[%1$s]}],"stage":{"stage_id":"2","name":"Final","match":[%1$s],"week":{"match":%1$s}}
            """,
            """
            "match":[%1$s],"week":{"match":%1$s},"stage":[{"stage_id":"2","name":"Final","match":%1$s,"week":[{"match":[%1$s]}]}]
            """})
    void readsDirectWeeklyStageAndStageWeeklyRows(String layout) {
        var scope = new FeedScope.Schedule("3037");
        var request = new ObservedFixture.Request(ObservedFixture.Endpoint.SCHEDULE,"original","3037",null,SLOT,SLOT.plusSeconds(1),null);
        var body = JSON.readTree("{\"matches\":{\"tournament\":{\"id\":\"3037\",\"season\":\"2026\"," + layout.formatted(ROW) + "}}}");
        var job = new FeedJob(scope,SLOT,List.of());
        var parsed = SeasonSchedule.read(job,new SharedFeed(scope,SLOT,request,200,body));
        assertEquals(4,parsed.entries().size());
        assertEquals(new TournamentStage("2","Final"),parsed.entries().getLast().tournamentStage());
        assertEquals(Instant.parse("2026-12-01T12:30:00Z"),parsed.entries().getFirst().kickoffAt());
        assertThrows(IllegalArgumentException.class, () -> SeasonSchedule.read(new FeedJob(scope,SLOT.plusSeconds(3600),List.of()),
                new SharedFeed(scope,SLOT.plusSeconds(3600),request,200,body)));
    }

    @Test
    void repeatedInactiveStageDescriptorsDoNotInvalidateScheduledMatches() {
        var schedule = kLeagueSchedule("""
                %1$s,
                {"stage_id":"15153277","name":"Final","round":"Knockout","is_current":"True","match":%2$s},
                {"stage_id":"15155740","name":"K League 1","round":"Group Stage","week":[{"match":[%3$s]}]},
                %4$s
                """.formatted(INACTIVE_FINAL, ROW, ROW.replace("\"42\"", "\"43\""),
                INACTIVE_FINAL.replace("\"False\"", "false")));

        assertEquals(List.of("42", "43"), schedule.entries().stream().map(e -> e.fixture().sourceFixtureId()).toList());
        assertEquals(new TournamentStage("15153277", "Final"), schedule.entries().getFirst().tournamentStage());
        assertEquals(new TournamentStage("15155740", "K League 1"), schedule.entries().getLast().tournamentStage());
    }

    @Test
    void rejectsDescriptorsWithoutACorrespondingSchedule() {
        assertThrows(IllegalArgumentException.class, () -> kLeagueSchedule(INACTIVE_FINAL));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"stage_id\":\"15153277\",\"name\":\"Final\",\"round\":\"Another round\",\"is_current\":\"False\"}",
            "{\"stage_id\":\"15153277\",\"name\":\"Final\",\"round\":\"Knockout\",\"is_current\":\"True\"}",
            "{\"stage_id\":\"15153277\",\"name\":\"Final\",\"round\":\"Knockout\",\"is_current\":\"False\",\"matches\":[]}",
            "{\"stage_id\":\"15153277\",\"name\":\"Final\",\"round\":\"Knockout\",\"is_current\":\"False\",\"week\":null}",
            "{\"stage_id\":\"15153277\",\"name\":\"Final\",\"round\":\"Knockout\",\"is_current\":\"False\",\"match\":[{}]}"
    })
    void rejectsUnmatchedDescriptorsOrInvalidMatchLists(String stage) {
        assertThrows(IllegalArgumentException.class, () -> kLeagueSchedule("""
                {"stage_id":"15153277","name":"Final","round":"Knockout","match":%s},
                %s
                """.formatted(ROW, stage)));
    }

    @Test void thirdAliasUsesTheOrderOfTeamsInTheOriginalOddsAndLiveRows() {
        var identity = new ObservedFixture.Identity("3037","2026","1","2");
        var target = new CollectionTargets.Target(new RoundKey(new FixtureId(BigInteger.ONE),1),identity,new TournamentStage(null,null),
                "42",null,new CollectionTargets.TrackingReservation(null,CollectionTargets.TrackingStage.LIVE),SLOT,null,false);
        for (var scope : List.of(new FeedScope.Live(),new FeedScope.PrematchOdds("3037"))) {
            boolean live = scope instanceof FeedScope.Live;
            var request = new ObservedFixture.Request(live ? ObservedFixture.Endpoint.LIVE : ObservedFixture.Endpoint.PREMATCH_ODDS,
                    "original",live ? null : "3037",null,SLOT,SLOT,null);
            var body = JSON.readTree("{\"%s\":{\"league\":{\"id\":\"3037\",\"match\":[%s,%s]}}}"
                    .formatted(live ? "live_matches" : "prematch_odds", ROW, ROW.replace("\"1\"","\"3\"")));
            var result = FeedSourceIds.read(new FeedJob(scope,SLOT,List.of(target)),new SharedFeed(scope,SLOT,request,200,body));
            assertEquals(1,result.size());
            assertEquals(List.of(new FeedObservation.Alias(FeedObservation.IdKind.MAIN,"42"),
                    new FeedObservation.Alias(FeedObservation.IdKind.FALLBACK_3,"third")),result.getFirst().aliases());
        }
    }

    private static SeasonSchedule kLeagueSchedule(String stages) {
        var scope = new FeedScope.Schedule("3115");
        var job = new FeedJob(scope, SLOT, List.of());
        var request = new ObservedFixture.Request(ObservedFixture.Endpoint.SCHEDULE, "original", "3115", null, SLOT, SLOT, null);
        var body = JSON.readTree("{\"matches\":{\"tournament\":{\"id\":\"3115\",\"season\":\"2026\",\"stage\":[" + stages + "]}}}");
        return SeasonSchedule.read(job, new SharedFeed(scope, SLOT, request, 200, body));
    }
}
