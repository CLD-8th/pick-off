package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.feed.FeedJob;
import io.pickoff.app.feed.FeedScope;
import io.pickoff.app.feed.SharedFeed;
import io.pickoff.app.feed.repository.FeedCacheRepository;
import io.pickoff.app.feed.service.FeedService;
import io.pickoff.app.match.CollectionTargets;
import io.pickoff.app.match.CollectionTargets.PreviewReservation;
import io.pickoff.app.match.CollectionTargets.PreviewStage;
import io.pickoff.app.match.CollectionTargets.TrackingReservation;
import io.pickoff.app.match.CollectionTargets.TrackingStage;
import io.pickoff.app.match.FeedObservation;
import io.pickoff.app.match.MarketPrices;
import io.pickoff.app.match.ObservedFixture;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.RoundSnapshot;
import io.pickoff.app.match.TournamentStage;
import io.pickoff.app.match.repository.MatchRepository;
import io.pickoff.app.match.service.MatchService;
import io.pickoff.app.runtime.worker.FeedWorker;
import jakarta.validation.Validation;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

class FeedCollectionContractTest {
    @Test
    void sharedDetailKeepsTheRequestedSourceDateAndOriginalGetAcrossRounds() {
        var day = LocalDate.parse("2026-11-27");
        var slot = Instant.parse("2026-11-27T23:59:45Z");
        var scope = new FeedScope.Detail("3037", day);
        var round = new RoundKey(new FixtureId(BigInteger.TEN), 2);
        var target = new CollectionTargets.Target(round, new ObservedFixture.Identity("3037", "2026/2027", "3", "4"),
                new TournamentStage(null, null), "42", day, new TrackingReservation(slot.minusSeconds(7200), TrackingStage.DETAIL),
                slot, slot.minusSeconds(15), false);
        var job = new FeedJob(scope, slot, List.of(target));
        var request = new ObservedFixture.Request(ObservedFixture.Endpoint.DETAIL, "detail-17", "3037", day,
                slot.plusMillis(150), slot.plusSeconds(1), null);
        var missing = new SharedFeed(scope, slot, request, 404, null);

        assertEquals(job.scope(), missing.scope());
        assertEquals(day, missing.request().requestedDate());
        assertNotEquals(job.slotUtc(), missing.request().startedAt());
        assertEquals(round, job.targets().getFirst().round());
        assertEquals(404, missing.sourceStatus());
        assertNull(missing.data());
    }

    @Test
    void detailEvidenceAndUnresolvedTeamIdsHaveDistinctRepositoryContracts() throws Exception {
        assertEquals(boolean.class, FeedCacheRepository.class.getMethod("completeIfOwned",
                FeedJob.class, String.class, SharedFeed.class).getReturnType());
        assertEquals(boolean.class, FeedCacheRepository.class.getMethod("failIfOwned",
                FeedJob.class, String.class).getReturnType());
        for (var type : List.of(MatchService.class, MatchRepository.class)) {
            assertEquals(OptionalLong.class, type.getMethod("countFinalMeetings",
                    String.class, String.class).getReturnType());
        }
    }

    @Test
    void scheduleCarriesFirstNamesAndRenamesForTheSameOrderedTeamIds() {
        var at = Instant.parse("2026-11-27T09:00:00Z");
        var identity = new ObservedFixture.Identity("3115", "2026", "home-3", "away-4");
        var stage = new TournamentStage("15155740", "정규시즌");
        var first = schedule(identity, at, "옛 홈팀", "원정팀", stage);
        var rename = schedule(identity, at.plusSeconds(3600), "새 홈팀", "원정팀", stage);
        assertEquals(first.fixture().identity(), rename.fixture().identity());
        assertEquals("옛 홈팀", first.homeTeamName());
        assertEquals("새 홈팀", rename.homeTeamName());
        assertEquals("원정팀", rename.awayTeamName());
        assertTrue(first.fixture().request().startedAt().isBefore(rename.fixture().request().startedAt()));
        var tbd = schedule(new ObservedFixture.Identity("3115", "2026", null, "away-4"), at, null, "원정팀",
                new TournamentStage(null, null));
        assertNull(tbd.homeTeamName());
        assertNull(tbd.fixture().identity().homeTeamId());
        assertNull(tbd.kickoffAt());
    }

    @Test
    void standingsTargetsKeepTheScheduleStageEvenWhenThreeTablesAreCurrentForOneSeason() {
        var at = Instant.parse("2026-11-27T09:00:00Z");
        var round = new RoundKey(new FixtureId(BigInteger.ONE), 1);
        var identity = new ObservedFixture.Identity("3115", "2026", "home-3", "away-4");
        var stages = List.of(new TournamentStage("15155740", "정규시즌"), new TournamentStage("upper", "상위 그룹"),
                new TournamentStage("lower", "하위 그룹"), new TournamentStage(null, "미확인 단계"));
        var targets = stages.stream().map(stage -> {
            var row = schedule(identity, at, "홈팀", "원정팀", stage);
            return new CollectionTargets.Target(round, row.fixture().identity(), row.tournamentStage(), "42", null,
                    new PreviewReservation(at.plusSeconds(7200), PreviewStage.PREVIEW_2H, stage), at, null, false);
        }).toList();
        assertEquals(stages, targets.stream().map(CollectionTargets.Target::tournamentStage).toList());
        assertEquals(4, targets.stream().distinct().count());
        assertNull(targets.getLast().tournamentStage().id());
    }

    private static FeedObservation.ScheduleEntry schedule(ObservedFixture.Identity identity, Instant started,
                                                          String home, String away, TournamentStage stage) {
        var request = new ObservedFixture.Request(ObservedFixture.Endpoint.SCHEDULE, "schedule-" + started,
                identity.tournamentId(), null, started, started.plusSeconds(1), null);
        var fixture = new ObservedFixture(request, identity, "42", null, ObservedFixture.Phase.SCHEDULED, "NS");
        return new FeedObservation.ScheduleEntry(fixture, List.of(), null, home, away, stage);
    }

    @Test
    void lateGetForOldKickoffRetainsItsOwnLineupAndOddsReservationWithinTheSameRound() {
        var oldKickoff = Instant.parse("2026-11-27T15:00:00Z");
        var newKickoff = Instant.parse("2026-11-27T18:00:00Z");
        var rescheduledAt = Instant.parse("2026-11-27T14:29:00Z");
        var started = Instant.parse("2026-11-27T17:30:00Z");
        var round = new RoundKey(new FixtureId(BigInteger.ONE), 1);
        var identity = new ObservedFixture.Identity("3115", "2026", "3", "4");
        var request = new ObservedFixture.Request(ObservedFixture.Endpoint.LINEUPS, "shared-get", "3115", null,
                started, started.plusSeconds(1), null);
        var section = new RoundSnapshot.Preview(RoundSnapshot.Display.CONFIRMED, "{}", started, request.checkedAt(), null);
        var stage = new TournamentStage(null, null);
        var oldSlot = new PreviewReservation(oldKickoff, PreviewStage.PREVIEW_30M, stage);
        var newSlot = new PreviewReservation(newKickoff, PreviewStage.PREVIEW_30M, stage);
        var oldLineup = new FeedObservation(round, identity, request,
                new FeedObservation.Preview(oldSlot, RoundSnapshot.Section.LINEUPS, section, null));
        var newLineup = new FeedObservation(round, identity, request,
                new FeedObservation.Preview(newSlot, RoundSnapshot.Section.LINEUPS, section, null));
        assertTrue(oldLineup.request().startedAt().isAfter(rescheduledAt));
        assertEquals(oldLineup.request(), newLineup.request());
        assertEquals(oldLineup.round(), newLineup.round());
        assertNotEquals(oldLineup.payload(), newLineup.payload());
        assertNotEquals(new FeedObservation.Prices(oldSlot, MarketPrices.Availability.SUSPENDED, null),
                new FeedObservation.Prices(newSlot, MarketPrices.Availability.SUSPENDED, null));
        assertNotEquals(newSlot, new PreviewReservation(newKickoff, PreviewStage.PREVIEW_1H, stage));
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            assertTrue(validator.validate(newLineup).isEmpty());
            assertFalse(validator.validate(new FeedObservation.Preview(null, RoundSnapshot.Section.LINEUPS, section, null)).isEmpty());
            assertFalse(validator.validate(new FeedObservation.Prices(new PreviewReservation(null, PreviewStage.PREVIEW_2H, stage),
                    MarketPrices.Availability.SUSPENDED, null)).isEmpty());
        }
    }

    @Test
    void sameProviderTimestampDistinguishesRegulationOnlyAndOriginalStatusConflictsFromReplay() throws Exception {
        var at = Instant.parse("2026-11-27T17:00:00Z");
        var round = new RoundKey(new FixtureId(BigInteger.ONE), 1);
        var identity = new ObservedFixture.Identity("3115", "2026", "3", "4");
        var first = new ObservedFixture.Request(ObservedFixture.Endpoint.LIVE, "get-a", null, null, at, at.plusSeconds(1), at);
        var repeat = new ObservedFixture.Request(ObservedFixture.Endpoint.LIVE, "get-b", null, null,
                at.plusSeconds(15), at.plusSeconds(16), at);
        var accepted = new FeedObservation.LiveContent("FT", 2, 1, 1, 0);
        var replay = new FeedObservation.LiveContent("FT", 2, 1, 1, 0);
        var changedFt = new FeedObservation.LiveContent("FT", 2, 1, 1, 1);
        var changedStatus = new FeedObservation.LiveContent("AET", 2, 1, 1, 0);
        var observed = new FeedObservation(round, identity, first, new FeedObservation.Live("42", ObservedFixture.Phase.FINISHED, accepted, true));
        var repeated = new FeedObservation(round, identity, repeat, new FeedObservation.Live("42", ObservedFixture.Phase.FINISHED, replay, true));
        assertNotEquals(observed.request().requestId(), repeated.request().requestId());
        assertEquals(observed.request().providerUpdatedAt(), repeated.request().providerUpdatedAt());
        assertEquals(observed.payload(), repeated.payload());
        for (var conflict : List.of(changedFt, changedStatus)) {
            var different = new FeedObservation.Live("42", ObservedFixture.Phase.FINISHED, conflict, true);
            assertNotEquals(observed.payload(), different);
            assertEquals(accepted.homeGoals(), different.content().homeGoals());
            assertEquals(accepted.awayGoals(), different.content().awayGoals());
        }
        var writer = MatchRepository.class.getMethod("updateLive", RoundKey.class, ObservedFixture.Identity.class,
                ObservedFixture.Request.class, FeedObservation.Live.class, Instant.class);
        assertEquals(MatchRepository.LiveWrite.class, writer.getReturnType());
    }

    @Test
    void regulationScoresKeepZeroMissingAndPartialValuesDistinct() {
        var partial = new FeedObservation.LiveContent(null, null, 0, 0, null);
        var zero = new FeedObservation.LiveContent(null, null, 0, 0, 0);
        assertNotEquals(partial, zero);
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            assertTrue(validator.validate(partial).isEmpty());
            assertTrue(validator.validate(new FeedObservation.LiveContent("FT", 65535, 0, 0, 65535)).isEmpty());
            assertEquals(4, validator.validate(new FeedObservation.LiveContent("FT", -1, 65536, 65536, -1)).size());
        }
    }

    @Test
    void providerUnauthorizedPausesNewRequestsIndependentlyOfSlotOwnership() throws Exception {
        assertEquals(void.class, FeedCacheRepository.class.getMethod("blockUnauthorizedSoccer").getReturnType());
        assertNotEquals(FeedCacheRepository.Claim.COOLDOWN, FeedCacheRepository.Claim.valueOf("AUTH_BLOCKED"));
    }

    @Test
    void sharedRequestScopesIdentifyEachOfTheSevenCollections() {
        assertEquals(7, FeedScope.class.getPermittedSubclasses().length);
        assertNotEquals(new FeedScope.HeadToHead("a", "b", 2), new FeedScope.HeadToHead("a", "b", 3));
        assertNotEquals(new FeedScope.Lineups("10"), new FeedScope.Lineups("11"));
        assertEquals(new FeedScope.Live(), new FeedScope.Live());
    }

    @Test
    void externalCollectionAndPerFixturePublicationHaveSeparateTransactionBoundaries() throws Exception {
        assertNull(FeedService.class.getAnnotation(Transactional.class));
        assertNull(FeedService.class.getMethod("collectDue", FeedJob.class).getAnnotation(Transactional.class));
        var boundary = MatchService.class.getMethod("applyFeedObservation", FeedObservation.class).getAnnotation(Transactional.class);
        assertEquals(Isolation.READ_COMMITTED, boundary.isolation());
    }

    @Test
    void anIncomingQuoteCanBeValidatedBeforeThePerFixturePublicationTimeExists() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var home = new BigDecimal("2.550000");
            var incoming = new FeedObservation.PriceSet("1834", "1849", "bet365", home, null, BigDecimal.ONE, null);
            assertTrue(factory.getValidator().validate(incoming).isEmpty());
            var imprecise = new FeedObservation.PriceSet("1834", "1849", "bet365",
                    new BigDecimal("2.5500001"), null, BigDecimal.ONE, null);
            assertFalse(factory.getValidator().validate(imprecise).isEmpty());
        }
    }

    @Test
    void dueHoldRecoveryHasAnIndependentEntryPointAndOneWriteTransactionPerRound() throws Exception {
        assertNull(FeedWorker.class.getMethod("checkDueHolds").getAnnotation(Transactional.class));
        assertNull(FeedService.class.getMethod("recoverDueHolds").getAnnotation(Transactional.class));
        var open = MatchService.class.getMethod("openDueHold", RoundKey.class);
        assertEquals(Isolation.READ_COMMITTED, open.getAnnotation(Transactional.class).isolation());
        assertEquals(MatchService.HoldRecovery.class, open.getReturnType());
    }
}
