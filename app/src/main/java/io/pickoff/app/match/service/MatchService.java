package io.pickoff.app.match.service;

import static io.pickoff.app.common.db.DatabaseRole.Kind.PUBLIC;

import io.pickoff.app.common.db.DatabaseRole;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.time.CollectionSlot;
import io.pickoff.app.common.web.PageResponse;
import io.pickoff.app.match.CollectionTargets;
import io.pickoff.app.match.DecisionWrite;
import io.pickoff.app.match.FeedObservation;
import io.pickoff.app.match.FixtureMarket;
import io.pickoff.app.match.FixtureResult;
import io.pickoff.app.match.FixtureReview;
import io.pickoff.app.match.ManualFixtureCommand;
import io.pickoff.app.match.ManualFixtureRegistered;
import io.pickoff.app.match.MarketPrices;
import io.pickoff.app.match.ObservedFixture;
import io.pickoff.app.match.ObservedFixture.Phase;
import io.pickoff.app.match.ResultEvidence;
import io.pickoff.app.match.ReviewCommand;
import io.pickoff.app.match.ReviewResult;
import io.pickoff.app.match.RoundDecided;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.RoundState;
import io.pickoff.app.match.RoundState.Decision;
import io.pickoff.app.match.ScheduleObservation;
import io.pickoff.app.match.TrackingMatch;
import io.pickoff.app.match.dto.FixtureDetail;
import io.pickoff.app.match.dto.FixtureListQuery;
import io.pickoff.app.match.dto.FixtureSummary;
import io.pickoff.app.match.dto.LeagueList;
import io.pickoff.app.match.dto.ManualFixtureRequests;
import io.pickoff.app.match.dto.ManualFixtureViews;
import io.pickoff.app.match.dto.ManualFixtureViews.Action;
import io.pickoff.app.match.repository.FixtureReviewRepository;
import io.pickoff.app.match.repository.ManualFixtureRepository;
import io.pickoff.app.match.repository.MatchCacheRepository;
import io.pickoff.app.match.repository.MatchRepository;
import io.pickoff.app.match.repository.MatchRepository.PublicFixtureState;
import io.pickoff.app.match.repository.RoundRepository;

import org.jspecify.annotations.Nullable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Supplier;

@Service
public class MatchService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final MatchRepository matches;
    private final MatchCacheRepository cache;
    private final RoundRepository rounds;
    private final FixtureReviewRepository reviews;
    private final PublicFixtures publicFixtures;
    private final ManualFixtureRepository manualFixtures;
    private final ApplicationEventPublisher events;

    public MatchService(MatchRepository matches, MatchCacheRepository cache, RoundRepository rounds,
                        FixtureReviewRepository reviews, MatchGate gate, ManualFixtureRepository manualFixtures,
                        ApplicationEventPublisher events) {
        this.matches = matches;
        this.cache = cache;
        this.rounds = rounds;
        this.reviews = reviews;
        this.publicFixtures = new PublicFixtures(matches, cache, gate);
        this.manualFixtures = manualFixtures;
        this.events = events;
    }

    /** 정상 결과·취소·연기·운영 환불이 회차 판정을 저장하는 공통 경로. 호출자가 경기와 회차를 잠근다. */
    @Transactional(propagation = Propagation.MANDATORY)
    public DecisionWrite<Decision> recordRoundDecision(RoundKey key, Decision decision) {
        var write = rounds.decideIfPending(key, decision);
        if (write.status() == DecisionWrite.Status.APPLIED) events.publishEvent(new RoundDecided(key));
        return write;
    }

    @DatabaseRole(PUBLIC)
    public LeagueList listLeagues() {
        return publicFixtures.leagues();
    }

    @DatabaseRole(PUBLIC)
    public PageResponse<FixtureSummary> listFixtures(FixtureListQuery query) {
        return publicFixtures.list(query);
    }

    @DatabaseRole(PUBLIC)
    public FixtureDetail getFixture(FixtureId fixtureId) {
        return publicFixtures.detail(fixtureId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public ManualRegistration registerManualFixture(ManualFixtureCommand key, ManualFixtureRequests.Registration request) {
        var canonical = canonicalRequest(request);
        var replay = manualReplay(key, Action.REGISTER, null, canonical);
        if (replay.isPresent()) return new ManualRegistration(replay.get(), false);

        manualFixtures.lockRegistrationNames(request);
        var now = matches.readWriterTime();
        var state = manualFixtures.insertFixture(request, now);
        var receipt = new ManualFixtureViews.Receipt(key.commandId(), Action.REGISTER, state, now);
        manualFixtures.saveCommand(key, new ManualFixtureRepository.StoredCommand(canonical, receipt));
        events.publishEvent(new ManualFixtureRegistered(new BigInteger(state.leagueId()), request.startsAt(),
                request.league().newName() != null));
        return new ManualRegistration(receipt, true);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public ManualFixtureViews.State getManualFixture(FixtureId fixtureId) {
        return manualFixtures.findState(fixtureId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "FIXTURE_NOT_FOUND"));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public ManualFixtureViews.Receipt publishManualOdds(FixtureId fixtureId, ManualFixtureCommand key,
                                                         ManualFixtureRequests.Odds request) {
        var home = new BigDecimal(request.home()).stripTrailingZeros();
        var draw = new BigDecimal(request.draw()).stripTrailingZeros();
        var away = new BigDecimal(request.away()).stripTrailingZeros();
        var canonical = canonicalRequest(new ManualFixtureRequests.Odds(request.commandId(), request.expectedRevision(),
                home.toPlainString(), draw.toPlainString(), away.toPlainString(), request.evidence()));
        var replay = manualReplay(key, Action.PUBLISH_ODDS, fixtureId, canonical);
        if (replay.isPresent()) return replay.get();

        var state = lockManualState(fixtureId, request.expectedRevision());
        var now = matches.readWriterTime();
        matches.publishManualPrices(new RoundKey(fixtureId, state.roundNo()),
                new MarketPrices.Quote(home, draw, away, new MarketPrices.QuoteSource.Manual(key), now, now));
        return saveManualChange(fixtureId, key, Action.PUBLISH_ODDS, state.revision(), canonical, now);
    }

    private ManualFixtureViews.Receipt saveManualChange(FixtureId fixture, ManualFixtureCommand key, Action action,
                                                        long revision, JsonNode canonical, Instant now) {
        if (!manualFixtures.advanceRevision(fixture, revision)) throw manualFixtureChanged();
        var receipt = new ManualFixtureViews.Receipt(key.commandId(), action, getManualFixture(fixture), now);
        manualFixtures.saveCommand(key, new ManualFixtureRepository.StoredCommand(canonical, receipt));
        return receipt;
    }

    private ManualFixtureViews.State lockManualState(FixtureId fixture, long expectedRevision) {
        var state = manualFixtures.lockCurrentState(fixture);
        if (state.revision() != expectedRevision) throw manualFixtureChanged();
        return state;
    }

    private Optional<ManualFixtureViews.Receipt> manualReplay(ManualFixtureCommand key, Action action,
                                                               @Nullable FixtureId fixtureId, JsonNode canonical) {
        return manualFixtures.findCommand(key).map(stored -> {
            var receipt = stored.receipt();
            if (receipt.action() != action || !stored.canonicalRequest().equals(canonical)
                    || (fixtureId != null && !receipt.state().fixtureId().equals(fixtureId.value().toString()))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "MANUAL_COMMAND_CONFLICT");
            }
            return receipt;
        });
    }

    private static ResponseStatusException manualFixtureChanged() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "MANUAL_FIXTURE_CHANGED");
    }

    private static JsonNode canonicalRequest(Object request) {
        return JSON.readTree(JSON.writeValueAsString(request));
    }

    private ManualFixtureViews.Receipt executeManualChange(
            FixtureId fixtureId, ManualFixtureCommand key, Action action, long expectedRevision, Object request,
            BiFunction<LockedManualChange, JsonNode, @Nullable PublicFixtureState> applyChange) {
        var canonical = canonicalRequest(request);
        var replay = manualReplay(key, action, fixtureId, canonical);
        if (replay.isPresent()) return replay.get();

        var locked = lockManualChange(fixtureId, expectedRevision);
        // 각 명령은 상태 검사 후 변경 직전의 공개 상태를 읽어 반환한다.
        var before = applyChange.apply(locked, canonical);
        evictPublicChange(fixtureId, before);
        return saveManualChange(fixtureId, key, action, locked.revision(), canonical, locked.now());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public ManualFixtureViews.Receipt changeManualSchedule(FixtureId fixtureId, ManualFixtureCommand key,
                                                            ManualFixtureRequests.Schedule request) {
        return executeManualChange(fixtureId, key, Action.CHANGE_SCHEDULE, request.expectedRevision(), request,
                (locked, canonical) -> applyManualSchedule(fixtureId, key, request, locked, canonical));
    }

    private @Nullable PublicFixtureState applyManualSchedule(FixtureId fixtureId, ManualFixtureCommand key,
            ManualFixtureRequests.Schedule request, LockedManualChange locked, JsonNode canonical) {
        var market = locked.market();
        var round = locked.round();
        var now = locked.now();
        if (market.fixtureResult() != null || market.phase() == Phase.FINISHED || market.phase() == Phase.CANCELLED
                || (request.action() != ManualFixtureRequests.ScheduleAction.CANCEL && market.startedObservedAt() != null)) {
            throw manualDecisionConflict();
        }
        var tracking = matches.tracking();
        var before = publicState(fixtureId);
        boolean resolvesReview = request.action() != ManualFixtureRequests.ScheduleAction.POSTPONE;
        if (resolvesReview) closeManualReview(locked, key, canonical);
        switch (request.action()) {
            case RESCHEDULE -> {
                var kickoff = Objects.requireNonNull(request.startsAt());
                var outcome = tracking.reschedule(round.key(), kickoff, now, now, decision -> recordRoundDecision(round.key(), decision));
                if (outcome instanceof ScheduleOutcome.Unchanged) throw manualDecisionConflict();
            }
            case POSTPONE -> {
                if (round.snapshot() != null || round.decision() != null) throw manualDecisionConflict();
                tracking.postponed(round.key(), now, now);
            }
            case START -> matches.recordManualPhase(round.key(), Phase.LIVE, key, now);
            case CANCEL -> {
                rejectNonRefundDecision(round);
                matches.recordManualPhase(round.key(), Phase.CANCELLED, key, now);
                var result = new FixtureResult.Voided(FixtureResult.VoidReason.CANCELLED, now);
                requireNewManualResult(fixtureId, result, key, request.evidence());
            }
        }
        if (resolvesReview) clearManualHold(round.key());
        if (request.action() == ManualFixtureRequests.ScheduleAction.CANCEL && round.decision() == null) {
            recordRoundDecision(round.key(), new Decision(RoundState.Reason.CANCELLED, now));
        }
        return before;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public ManualFixtureViews.Receipt recordManualResult(FixtureId fixtureId, ManualFixtureCommand key,
                                                         ManualFixtureRequests.Result request) {
        var action = request.action() == ManualFixtureRequests.ResultAction.HOLD ? Action.HOLD_RESULT : Action.CONFIRM_RESULT;
        return executeManualChange(fixtureId, key, action, request.expectedRevision(), request,
                (locked, canonical) -> applyManualResult(fixtureId, key, request, action, locked, canonical));
    }

    private @Nullable PublicFixtureState applyManualResult(FixtureId fixtureId, ManualFixtureCommand key,
            ManualFixtureRequests.Result request, Action action, LockedManualChange locked, JsonNode canonical) {
        var market = locked.market();
        var round = locked.round();
        var now = locked.now();
        if (market.fixtureResult() != null || market.phase() == Phase.CANCELLED) throw manualDecisionConflict();
        if (action == Action.HOLD_RESULT && round.decision() != null) throw manualDecisionConflict();
        rejectNonRefundDecision(round);

        var before = publicState(fixtureId);
        if (action == Action.CONFIRM_RESULT) closeManualReview(locked, key, canonical);
        matches.observeManualFinish(round.key(), key, now);
        if (action == Action.HOLD_RESULT) {
            rounds.recordManualResultHold(round.key(), now);
            var reason = RoundState.HoldReason.MANUAL_RESULT_UNVERIFIED.name();
            matches.tracking().step(round.key(), "REVIEW", reason, null);
            var evidence = Map.of("reason", reason, "commandId", key.commandId(),
                    "evidence", request.evidence(), "observedAt", now);
            reviews.open(round.key(), FixtureReview.Kind.RESULT, JSON.writeValueAsString(evidence), now);
        } else {
            int home = Objects.requireNonNull(request.homeGoals());
            int away = Objects.requireNonNull(request.awayGoals());
            var winner = home == away ? MarketPrices.Side.DRAW : home > away ? MarketPrices.Side.HOME : MarketPrices.Side.AWAY;
            requireNewManualResult(fixtureId, new FixtureResult.Final(new ResultEvidence.Score(home, away), winner, now),
                    key, request.evidence());
            clearManualHold(round.key());
            if (round.decision() == null) recordRoundDecision(round.key(), new Decision(RoundState.Reason.NORMAL, now));
        }
        return before;
    }

    private LockedManualChange lockManualChange(FixtureId fixture, long expectedRevision) {
        var state = lockManualState(fixture, expectedRevision);
        var market = matches.lockFixtureAndMarketForUpdate(fixture).orElseThrow();
        var round = rounds.lockForUpdate(market.currentRound()).orElseThrow();
        var review = reviews.lockOpenForUpdate(fixture).orElse(null);
        if (review != null && (!review.round().equals(round.key()) || review.kind() != FixtureReview.Kind.RESULT)) {
            throw manualDecisionConflict();
        }
        return new LockedManualChange(state.revision(), market, round, review, matches.readWriterTime());
    }

    private void clearManualHold(RoundKey round) {
        rounds.clearManualHold(round);
        matches.tracking().step(round, "IDLE", null, null);
    }

    private void closeManualReview(LockedManualChange locked, ManualFixtureCommand key, JsonNode command) {
        if (locked.review() != null) {
            closeReview(locked.review(), new FixtureReview.Resolution(FixtureReview.Decision.MANUAL_CLOSED,
                    key.operator(), command.path("evidence").asString().strip(), JSON.writeValueAsString(command), locked.now()));
        }
    }

    private void requireNewManualResult(FixtureId fixture, FixtureResult result, ManualFixtureCommand key, String evidence) {
        if (matches.recordManualResultIfAbsent(fixture, result, key, evidence).status() != DecisionWrite.Status.APPLIED) {
            throw manualDecisionConflict();
        }
    }

    private static void rejectNonRefundDecision(RoundState round) {
        var decision = round.decision();
        if (decision != null && decision.reason() != RoundState.Reason.RESULT_TIMEOUT
                && decision.reason() != RoundState.Reason.POSTPONEMENT_TIMEOUT) throw manualDecisionConflict();
    }

    private static ResponseStatusException manualDecisionConflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "MANUAL_DECISION_CONFLICT");
    }

    private record LockedManualChange(long revision, FixtureMarket market, RoundState round,
                                      @Nullable FixtureReview review, Instant now) {}

    public record ManualRegistration(ManualFixtureViews.Receipt receipt, boolean created) {}

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ScheduleOutcome applySchedule(ScheduleObservation observation) {
        var key = observation.expectedRound();
        var found = matches.lockFixtureAndMarketForUpdate(key.fixtureId());
        if (found.isEmpty()) return new ScheduleOutcome.Unchanged(key);
        var market = found.get();
        var unchanged = new ScheduleOutcome.Unchanged(market.currentRound());
        if (!market.currentRound().equals(key)) return unchanged;
        var round = rounds.lockForUpdate(key).orElseThrow(() -> new IllegalStateException("현재 회차 행이 없습니다"));
        var now = matches.readWriterTime();
        var fixture = observation.fixture();
        var request = fixture.request();
        var kickoff = observation.kickoffAt();
        if (request.endpoint() != ObservedFixture.Endpoint.SCHEDULE || request.requestedDate() != null
                || !Objects.equals(request.tournamentId(), fixture.identity().tournamentId())
                || !compatibleSchedulePair(market.identity(), fixture.identity())
                || !validSourceObservation(market, fixture, now)
                || !request.startedAt().isAfter(market.scheduleObservedAt())
                || (kickoff != null && fixture.sourceDate() != null
                    && !fixture.sourceDate().equals(LocalDate.ofInstant(kickoff, ZoneOffset.UTC)))
                || market.startedObservedAt() != null || market.fixtureResult() != null
                || market.phase() == Phase.LIVE || market.phase() == Phase.FINISHED || market.phase() == Phase.CANCELLED
                || (round.decision() != null && round.decision().reason() != RoundState.Reason.POSTPONEMENT_TIMEOUT)) {
            return unchanged;
        }
        var tracking = matches.tracking();
        var before = publicState(key.fixtureId());
        ScheduleOutcome outcome;
        if (fixture.phase() == Phase.POSTPONED && (kickoff == null || !kickoff.isAfter(now)
                || kickoff.equals(market.kickoffAt()))) {
            tracking.postponed(key, request.startedAt(), now);
            outcome = new ScheduleOutcome.OnHold(key);
        } else if ((fixture.phase() == Phase.SCHEDULED || fixture.phase() == Phase.POSTPONED) && kickoff != null) {
            outcome = tracking.reschedule(key, kickoff, request.startedAt(), now, decision -> recordRoundDecision(key, decision));
            if (fixture.phase() == Phase.SCHEDULED && (market.blockReason() == FixtureMarket.BlockReason.CANCEL_CANDIDATE
                    || market.blockReason() == FixtureMarket.BlockReason.UNKNOWN_STATUS)) {
                tracking.clearScheduleCandidate(key);
            }
        } else if (fixture.phase() != Phase.SCHEDULED) {
            String reason = switch (fixture.phase()) {
                case CANCELLED -> "CANCEL_CANDIDATE";
                case UNKNOWN -> "UNKNOWN_STATUS";
                default -> "FEED_CONFLICT";
            };
            tracking.requestScheduleDetail(key, reason, now);
            outcome = new ScheduleOutcome.OnHold(key);
        } else {
            outcome = unchanged;
        }
        matches.recordScheduleObservation(observation);
        evictPublicChange(key.fixtureId(), before);
        return outcome;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CloseOutcome closeMarket(RoundKey expectedRound, CloseTrigger trigger) {
        var market = matches.lockFixtureAndMarketForUpdate(expectedRound.fixtureId()).orElse(null);
        if (market == null || !market.currentRound().equals(expectedRound)) return CloseOutcome.IGNORED;
        var round = rounds.lockForUpdate(expectedRound).orElseThrow(() -> new IllegalStateException("현재 회차 행이 없습니다"));
        var now = matches.readWriterTime();
        if (trigger instanceof CloseTrigger.Deadline) {
            if (round.snapshot() != null) return CloseOutcome.ALREADY_SEALED;
            return market.closesAt() != null && !now.isBefore(market.closesAt())
                    ? CloseOutcome.DEADLINE_REACHED : CloseOutcome.BEFORE_DEADLINE;
        }
        var before = publicState(expectedRound.fixtureId());
        boolean accepted = switch (trigger) {
            case CloseTrigger.ActualStart(var evidence) -> evidence.phase() == Phase.LIVE
                    && recordVerifiedClose(market, evidence, now);
            case CloseTrigger.FixtureTerminated(var evidence) ->
                    (evidence.phase() == Phase.FINISHED || evidence.phase() == Phase.CANCELLED)
                            && recordVerifiedClose(market, evidence, now);
            case CloseTrigger.ManualObservation ignored -> recordManualClose(market, now);
            case CloseTrigger.RetireRound(var reason) -> switch (reason) {
                case POSTPONED_OVER_24H, POSTPONEMENT_TIMEOUT, RESULT_TIMEOUT -> true;
                default -> false;
            };
            case CloseTrigger.Deadline ignored -> throw new IllegalStateException("예정 마감은 봉인 근거가 아닙니다");
        };
        if (!accepted) return CloseOutcome.IGNORED;
        evictPublicChange(expectedRound.fixtureId(), before);
        if (round.snapshot() != null) return CloseOutcome.ALREADY_SEALED;
        matches.sealCurrentMarket(expectedRound, now);
        return CloseOutcome.SEALED;
    }

    private boolean recordVerifiedClose(FixtureMarket market, ObservedFixture evidence, Instant now) {
        var req = evidence.request();
        if (!Objects.equals(market.identity(), evidence.identity()) || !market.identityResolved()
                || !validSourceObservation(market, evidence, now)
                || req.startedAt().isBefore(market.scheduleObservedAt())
                || (market.sourceDate() != null && !Objects.equals(market.sourceDate(), evidence.sourceDate()))
                || ((market.phase() == Phase.FINISHED || market.phase() == Phase.CANCELLED)
                    && market.phase() != evidence.phase())) {
            return false;
        }
        boolean verified = switch (req.endpoint()) {
            case DETAIL -> req.coversDetail(evidence.identity(), evidence.sourceDate());
            case LIVE -> evidence.phase() != Phase.CANCELLED && req.coversLive(evidence.identity())
                    && now.isBefore(req.trackingOrderTime().plusSeconds(300)) && market.kickoffAt() != null
                    && !req.startedAt().isBefore(market.kickoffAt().minusSeconds(300));
            default -> false;
        };
        if (!verified) return false;
        if (market.fixtureResult() != null) return market.phase() == evidence.phase();
        matches.tracking().writeObservedPhase(market.currentRound(), evidence);
        if (evidence.phase() != Phase.CANCELLED) matches.markStartedIfAbsent(market.currentRound().fixtureId(), now);
        return true;
    }

    private boolean recordManualClose(FixtureMarket market, Instant now) {
        if (market.origin() != FixtureMarket.Origin.MANUAL) return false;
        if (market.phase() == Phase.CANCELLED) return true;
        if (market.phase() != Phase.LIVE && market.phase() != Phase.FINISHED) return false;
        matches.markStartedIfAbsent(market.currentRound().fixtureId(), now);
        return true;
    }

    private static boolean compatibleSchedulePair(ObservedFixture.@Nullable Identity saved, ObservedFixture.Identity incoming) {
        return saved != null && saved.tournamentId().equals(incoming.tournamentId())
                && Objects.equals(saved.season(), incoming.season())
                && (saved.homeTeamId() == null || incoming.homeTeamId() == null || saved.homeTeamId().equals(incoming.homeTeamId()))
                && (saved.awayTeamId() == null || incoming.awayTeamId() == null || saved.awayTeamId().equals(incoming.awayTeamId()));
    }

    private boolean validSourceObservation(FixtureMarket market, ObservedFixture evidence, Instant now) {
        var req = evidence.request();
        return market.origin() == FixtureMarket.Origin.STATPAL
                && market.blockReason() != FixtureMarket.BlockReason.IDENTITY && !req.requestId().isBlank()
                && !req.checkedAt().isBefore(req.startedAt()) && !req.checkedAt().isAfter(now)
                && (market.phaseObservedAt() == null || !req.startedAt().isBefore(market.phaseObservedAt()))
                && matches.hasMainSourceId(market.currentRound().fixtureId(), evidence.sourceFixtureId());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ConfirmationOutcome confirmResult(RoundKey round, ResultEvidence evidence) {
        return observePublicChange(round.fixtureId(),
                () -> new TrackingPublication(matches, rounds, this::recordRoundDecision)
                        .confirm(round, evidence));
    }

    public List<RoundKey> findHourlyWaiters(String league, String season, Instant slot, java.math.BigInteger afterFixtureId) {
        return matches.findHourlyWaiters(league, season, slot, afterFixtureId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean advanceHourlyWait(RoundKey round, String season, Instant slot, ObservedFixture.Request request) {
        if (request.endpoint() != ObservedFixture.Endpoint.SCHEDULE || request.tournamentId() == null
                || !request.startedAt().truncatedTo(java.time.temporal.ChronoUnit.HOURS).equals(slot)
                || request.checkedAt().isBefore(request.startedAt())) return false;
        return matches.advanceHourlyWait(round, request.tournamentId(), season, slot, request.checkedAt());
    }

    public CollectionTargets findCollectionTargets(Instant now) {
        return matches.findCollectionTargets(now);
    }

    public Optional<CollectionTargets.PreviewWork> reservePreview(CollectionTargets.Target target, ObservedFixture.Endpoint item, Instant slot, @Nullable Long finalCount) {
        return matches.reservePreview(target, item, slot, finalCount);
    }

    public boolean pendingPreview(CollectionTargets.Target target) { return matches.pendingPreview(target, false, null); }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean movePreview(CollectionTargets.Target target, Instant next, boolean recovery) {
        return matches.movePreview(target, next, recovery);
    }

    /** 한 예약의 기존 값 유지·생략도 완료다. 공개 행 쓰기와 같은 거래에서 배정 슬롯을 소비한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Publication finishPreview(CollectionTargets.Target target, @Nullable FeedObservation observation, @Nullable String requestId) {
        if (!matches.pendingPreview(target, true, observation == null ? null : observation.request().startedAt())) return Publication.STALE;
        if (observation != null && observation.payload() instanceof FeedObservation.Preview preview
                && preview.section() == io.pickoff.app.match.RoundSnapshot.Section.H2H
                && (preview.headToHeadFinalCount() == null || matches.countFinalMeetings(target.identity().homeTeamId(), target.identity().awayTeamId()).orElse(-1)
                        != preview.headToHeadFinalCount())) return Publication.STALE;
        var result = observation == null ? Publication.HELD : applyFeedObservation(observation);
        var disposition = result == Publication.APPLIED ? CollectionTargets.PreviewResult.PUBLISHED : CollectionTargets.PreviewResult.RETAINED;
        matches.finishPreview(target.work().id(), disposition, requestId);
        return result;
    }

    /** 가격이 속한 바로 그 행을 식별한 대회 잠금을 공개 값과 예약이 커밋될 때까지 유지한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Publication publishIdentifiedPrices(CollectionTargets.Target target, FeedObservation observation, FeedObservation.SourceIds ids) {
        if (!observation.round().equals(target.round()) || !observation.identity().equals(ids.identity())
                || !observation.request().equals(ids.request()) || !(observation.payload() instanceof FeedObservation.Prices)) {
            return Publication.STALE;
        }
        boolean identified = matches.recordSourceIds(ids).filter(target.round().fixtureId()::equals).isPresent();
        if (target.work() != null) {
            return finishPreview(target, identified ? observation : null, ids.request().requestId());
        }
        return identified ? applyFeedObservation(observation) : Publication.HELD;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void skipLineup(CollectionTargets.Target target, String liveRequestId) {
        if (target.work().item() == ObservedFixture.Endpoint.LINEUPS && matches.pendingPreview(target, true, null)) {
            matches.finishPreview(target.work().id(), CollectionTargets.PreviewResult.SKIPPED, liveRequestId);
        }
    }

    public boolean pendingTracking(CollectionTargets.Target target) {
        return matches.tracking().pending(target);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<CollectionTargets.Target> reserveTrackingDetail(
            CollectionTargets.Target target, Instant now, boolean expired) {
        return matches.tracking().reserveDetail(target, now, expired);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Publication publishTracking(
            CollectionTargets.Target target,
            ObservedFixture.Request request,
            List<TrackingMatch> rows,
            boolean notFound) {
        return observePublicChange(target.round().fixtureId(),
                () -> new TrackingPublication(matches, rounds, this::recordRoundDecision)
                        .publish(target, request, rows, notFound));
    }

    private <T> T observePublicChange(FixtureId id, Supplier<T> action) {
        var before = publicState(id);
        var result = action.get();
        evictPublicChange(id, before);
        return result;
    }

    private @Nullable PublicFixtureState publicState(FixtureId id) {
        return cache == null ? null : matches.findPublicFixtureState(id).orElse(null);
    }

    private void evictPublicChange(FixtureId id, @Nullable PublicFixtureState before) {
        if (before == null) return;
        var after = publicState(id);
        if (after == null || before.equals(after)) return;
        var keys = new HashSet<MatchCacheRepository.Key<?>>();
        var phaseChanged = before.phase() != after.phase();
        if (phaseChanged || !Objects.equals(before.startsAt(), after.startsAt())) {
            if (before.startsAt() != null) keys.add(MatchCacheRepository.Calendar.of(before.leagueId(), before.startsAt()));
            if (after.startsAt() != null) keys.add(MatchCacheRepository.Calendar.of(after.leagueId(), after.startsAt()));
        }
        if (phaseChanged || !Objects.equals(before.score(), after.score()) || !Objects.equals(before.resultAt(), after.resultAt())) {
            keys.add(new MatchCacheRepository.LiveScore(id));
        }
        if (!Objects.equals(before.resultAt(), after.resultAt())) keys.add(new MatchCacheRepository.Result(id));
        cache.evictAfterCommit(keys);
    }

    public Instant readWriterTime() {
        return matches.readWriterTime();
    }

    public OptionalLong countFinalMeetings(String firstSourceTeamId, String secondSourceTeamId) {
        return matches.countFinalMeetings(firstSourceTeamId, secondSourceTeamId);
    }

    public Set<FixtureId> findAppliedScheduleFixtures(String league, String season, Instant startedAt) {
        return matches.findAppliedScheduleFixtures(league, season, startedAt);
    }

    /** 동일 원 GET의 재게시는 한 경기의 식별·일정 변경과 함께 커밋하거나 함께 롤백한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void publishScheduledFixture(FeedObservation.ScheduleEntry entry, Set<FixtureId> alreadyApplied) {
        resolveScheduledFixture(entry).filter(round -> !alreadyApplied.contains(round.fixtureId())).ifPresent(round ->
                applySchedule(new ScheduleObservation(round, entry.fixture(), entry.kickoffAt())));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<RoundKey> resolveScheduledFixture(FeedObservation.ScheduleEntry entry) {
        return matches.resolveScheduledFixture(entry, keys -> {
            if (cache != null) cache.evictAfterCommit(keys);
        });
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<FixtureId> recordSourceIds(FeedObservation.SourceIds ids) {
        return matches.recordSourceIds(ids);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Publication applyFeedObservation(FeedObservation observation) {
        if (observation.payload() instanceof FeedObservation.Preview preview) {
            var endpoint = switch (preview.section()) {
                case STANDINGS -> ObservedFixture.Endpoint.STANDINGS;
                case LINEUPS -> ObservedFixture.Endpoint.LINEUPS;
                case H2H -> ObservedFixture.Endpoint.HEAD_TO_HEAD;
            };
            if (observation.request().endpoint() != endpoint
                    || endpoint == ObservedFixture.Endpoint.STANDINGS && observation.request().tournamentId() == null
                    || (observation.request().tournamentId() != null
                    && !observation.request().tournamentId().equals(observation.identity().tournamentId()))) return Publication.STALE;
            return matches.publishPreview(observation.round(), observation.identity(), observation.request(), preview)
                    ? Publication.APPLIED : Publication.STALE;
        }
        if (observation.payload() instanceof FeedObservation.Prices prices) {
            return matches.publishPriceObservation(observation,prices) ? Publication.APPLIED : Publication.STALE;
        }
        var live = (FeedObservation.Live) observation.payload();
        var state = matches.tracking().state(observation.round(), false);
        if (state.isEmpty()
                || !state.get().identity().equals(observation.identity())
                || live.sourceFixtureId() == null) return Publication.STALE;
        var s = state.get();
        var target =
                new CollectionTargets.Target(
                        s.key(),
                        s.identity(),
                        s.stage(),
                        s.main(),
                        s.date(),
                        new CollectionTargets.TrackingReservation(
                                s.kickoff(), CollectionTargets.TrackingStage.LIVE),
                        observation.request().startedAt(),
                        s.edition(),
                        false);
        var fixture =
                new ObservedFixture(
                        observation.request(),
                        observation.identity(),
                        live.sourceFixtureId(),
                        s.date(),
                        live.phase(),
                        live.content().sourceStatus());
        return publishTracking(
                target,
                observation.request(),
                List.of(
                        new TrackingMatch(
                                fixture,
                                List.of(
                                        new FeedObservation.Alias(
                                                FeedObservation.IdKind.MAIN,
                                                live.sourceFixtureId())),
                                live.content(),
                                live.lineupsAvailable(),
                                null)),
                false);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public ReviewResult.Identity applyIdentityDecision(ReviewCommand command, ReviewCommand.IdentityAction action) {
        var notFound = new ResponseStatusException(HttpStatus.NOT_FOUND, "REVIEW_NOT_FOUND");
        var snapshot = reviews.findById(command.reviewId()).filter(review -> review.kind() == FixtureReview.Kind.IDENTITY)
                .orElseThrow(() -> notFound);
        var state = FixtureReview.Decision.valueOf(action.name());
        var replay = replayReview(command, snapshot, state, ReviewResult.Identity.class);
        if (replay.isPresent()) return replay.get();

        var round = snapshot.round();
        var fixture = round.fixtureId();
        if (!matches.lockIdentityReviewFixtures(round, snapshot.candidateJson())) throw reviewChanged();
        var market = matches.lockFixtureAndMarketForUpdate(fixture).orElseThrow(() -> notFound);
        boolean current = market.currentRound().equals(round) && matches.tracking().lockCurrentRound(round);
        var review = reviews.lockByIdForUpdate(command.reviewId()).orElseThrow(() -> notFound);
        replay = replayReview(command, review, state, ReviewResult.Identity.class);
        if (replay.isPresent()) return replay.get();
        if (!current || market.fixtureResult() != null || market.phase() == Phase.CANCELLED || market.phase() == Phase.FINISHED
                || !review.candidateJson().equals(snapshot.candidateJson())
                || rounds.lockForUpdate(round).orElseThrow().decision() != null) throw reviewChanged();

        var now = matches.readWriterTime();
        var before = publicState(fixture);
        var split = matches.applyIdentityMapping(round, action, review.candidateJson(), now, keys -> {
            if (cache != null) cache.evictAfterCommit(keys);
        });
        var step = ReviewResult.Step.DUE;
        Decision decision = null;
        if (action == ReviewCommand.IdentityAction.REPLACED) {
            matches.sealCurrentMarket(round, now);
            matches.recordReplacementPhase(fixture, now);
            var result = new FixtureResult.Voided(FixtureResult.VoidReason.REPLACED, now);
            var evidence = Map.of("reviewId", review.reviewId().toString(), "reason", command.reason().strip(),
                    "candidate", JSON.readTree(review.candidateJson()));
            if (matches.recordOperatorResultIfAbsent(fixture, result, command.operator(), evidence).status()
                    != DecisionWrite.Status.APPLIED) throw reviewChanged();
            var write = recordRoundDecision(round, new Decision(RoundState.Reason.REPLACED, now));
            if (write.status() != DecisionWrite.Status.APPLIED) throw reviewChanged();
            decision = write.recorded();
            step = ReviewResult.Step.IDLE;
            matches.tracking().completeIdentityRecheck(round);
            matches.tracking().step(round, "IDLE", null, null);
        } else {
            matches.tracking().requestIdentityRecheck(round, now);
        }
        var receipt = new ReviewResult.Identity(review.reviewId(), round, action, review.evidenceVersion(),
                split.orElse(null), step, decision);
        closeReview(review, new FixtureReview.Resolution(state, command.operator(), command.reason().strip(),
                JSON.writeValueAsString(receipt), now));
        evictPublicChange(fixture, before);
        return receipt;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public ReviewResult.Recheck scheduleResultRecheck(ReviewCommand command) {
        var notFound = new ResponseStatusException(HttpStatus.NOT_FOUND, "REVIEW_NOT_FOUND");
        var round = reviews.findReviewRound(command.reviewId()).orElseThrow(() -> notFound);
        var tracking = matches.tracking();
        var active = tracking.state(round, true);
        var review = reviews.lockByIdForUpdate(command.reviewId()).orElseThrow(() -> notFound);
        if (review.kind() != FixtureReview.Kind.RESULT || !reviews.isStatPal(round)) throw notFound;
        var resolution = review.resolution();
        if (resolution != null) {
            if (resolution.decision() == FixtureReview.Decision.RECHECK_REQUESTED
                    && review.evidenceVersion() == command.expectedVersion()
                    && command.operator().equals(resolution.operator())
                    && command.reason().strip().equals(resolution.reason())) {
                return new ReviewResult.Recheck(
                        review.reviewId(),
                        round,
                        resolution.decision(),
                        review.evidenceVersion(),
                        CollectionSlot.after(resolution.decidedAt()));
            }
            throw new ResponseStatusException(HttpStatus.CONFLICT, "REVIEW_DECIDED");
        }
        if (review.evidenceVersion() != command.expectedVersion()
                || active.isEmpty()
                || active.get().day() == null
                || active.get().decision() != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "REVIEW_CHANGED");
        }
        var now = matches.readWriterTime();
        var receipt =
                new ReviewResult.Recheck(
                        review.reviewId(),
                        round,
                        FixtureReview.Decision.RECHECK_REQUESTED,
                        review.evidenceVersion(),
                        CollectionSlot.after(now));
        reviews.saveRecheck(command, receipt, now);
        var s = active.get();
        tracking.step(
                s,
                "DUE_RECHECK",
                s.reason() == null ? "MISSING_MATCH" : s.reason(),
                receipt.scheduledAt());
        return receipt;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public ReviewResult.Refund refundHeldRound(ReviewCommand command) {
        var notFound = new ResponseStatusException(HttpStatus.NOT_FOUND, "REVIEW_NOT_FOUND");
        var round = reviews.findReviewRound(command.reviewId()).orElseThrow(() -> notFound);
        var market = matches.lockFixtureAndMarketForUpdate(round.fixtureId()).orElseThrow(() -> notFound);
        boolean current = market.currentRound().equals(round) && matches.tracking().lockCurrentRound(round);
        var review = reviews.lockByIdForUpdate(command.reviewId()).orElseThrow(() -> notFound);
        if (review.kind() != FixtureReview.Kind.RESULT) throw notFound;
        var replay = replayReview(command, review, FixtureReview.Decision.REFUNDED, ReviewResult.Refund.class);
        if (replay.isPresent()) return replay.get();
        if (!current || market.fixtureResult() != null || market.blockReason() == FixtureMarket.BlockReason.IDENTITY
                || rounds.lockForUpdate(round).orElseThrow().decision() != null) throw reviewChanged();

        var reason = rounds.refundableHold(round).orElseThrow(
                () -> new ResponseStatusException(HttpStatus.CONFLICT, "REFUND_NOT_DUE"));
        var now = matches.readWriterTime();
        matches.sealCurrentMarket(round, now);
        var write = recordRoundDecision(round, new Decision(reason, now));
        if (write.status() != DecisionWrite.Status.APPLIED) throw reviewChanged();
        var receipt = new ReviewResult.Refund(review.reviewId(), round, write.recorded());
        closeReview(review, new FixtureReview.Resolution(FixtureReview.Decision.REFUNDED, command.operator(),
                command.reason().strip(), JSON.writeValueAsString(receipt), now));
        return receipt;
    }

    private static <T> Optional<T> replayReview(ReviewCommand command, FixtureReview review,
                                                FixtureReview.Decision decision, Class<T> type) {
        var resolution = review.resolution();
        if (resolution == null) {
            if (review.evidenceVersion() != command.expectedVersion()) throw reviewChanged();
            return Optional.empty();
        }
        if (resolution.decision() == decision && review.evidenceVersion() == command.expectedVersion()
                && command.operator().equals(resolution.operator()) && command.reason().strip().equals(resolution.reason())) {
            return Optional.of(JSON.readValue(resolution.receiptJson(), type));
        }
        throw new ResponseStatusException(HttpStatus.CONFLICT, "REVIEW_DECIDED");
    }

    private void closeReview(FixtureReview review, FixtureReview.Resolution resolution) {
        var changed = reviews.close(review.reviewId(), review.evidenceVersion(), resolution);
        if (changed.status() != DecisionWrite.Status.APPLIED) throw reviewChanged();
    }

    private static ResponseStatusException reviewChanged() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "REVIEW_CHANGED");
    }

    public List<RoundKey> findDueHolds(@Nullable RoundKey after, int limit) {
        return rounds.findDueHolds(after, limit);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public HoldRecovery openDueHold(RoundKey round) {
        return rounds.openDueHold(round);
    }

    public enum HoldRecovery { OPENED, ALREADY_OPEN, IDENTITY_PENDING, SKIPPED }
    public enum Publication { APPLIED, ALREADY_APPLIED, STALE, HELD }

    public sealed interface ScheduleOutcome {
        record Unchanged(RoundKey current) implements ScheduleOutcome {}
        record Adjusted(RoundKey current, Instant closesAt) implements ScheduleOutcome {}
        record OnHold(RoundKey current) implements ScheduleOutcome {}
        record NextRound(RoundKey retired, RoundKey current) implements ScheduleOutcome {}
    }

    public sealed interface CloseTrigger {
        record Deadline() implements CloseTrigger {}
        record ActualStart(ObservedFixture evidence) implements CloseTrigger {}
        record FixtureTerminated(ObservedFixture evidence) implements CloseTrigger {}
        record ManualObservation(ManualFixtureCommand evidence) implements CloseTrigger {}
        record RetireRound(RoundState.Reason reason) implements CloseTrigger {}
    }

    public enum CloseOutcome { BEFORE_DEADLINE, DEADLINE_REACHED, SEALED, ALREADY_SEALED, IGNORED }

    public sealed interface ConfirmationOutcome {
        record Unchanged() implements ConfirmationOutcome {}
        record Provisional(ResultEvidence.Candidate candidate) implements ConfirmationOutcome {}
        record Held(RoundState.ResultHold hold) implements ConfirmationOutcome {}
        record Decided(FixtureResult fixtureResult, @Nullable Decision roundDecision) implements ConfirmationOutcome {}
    }
}
