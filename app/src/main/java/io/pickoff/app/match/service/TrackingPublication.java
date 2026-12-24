package io.pickoff.app.match.service;

import io.pickoff.app.match.StatPalSport;
import static io.pickoff.app.common.time.CollectionSlot.after;
import static io.pickoff.app.common.time.CollectionSlot.at;
import static io.pickoff.app.match.ObservedFixture.Endpoint.DETAIL;
import static io.pickoff.app.match.ObservedFixture.Endpoint.LIVE;

import io.pickoff.app.match.CollectionTargets.Target;
import io.pickoff.app.match.CollectionTargets.TrackingReservation;
import io.pickoff.app.match.DecisionWrite;
import io.pickoff.app.match.FeedObservation;
import io.pickoff.app.match.ObservedFixture;
import io.pickoff.app.match.ResultEvidence;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.RoundState;
import io.pickoff.app.match.RoundState.Decision;
import io.pickoff.app.match.TrackingMatch;
import io.pickoff.app.match.repository.MatchRepository;
import io.pickoff.app.match.repository.RoundRepository;
import io.pickoff.app.match.repository.TrackingRepository;
import io.pickoff.app.match.repository.TrackingRepository.State;
import io.pickoff.app.match.service.MatchService.ConfirmationOutcome;
import io.pickoff.app.match.service.MatchService.Publication;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;

/** MatchService의 한 경기 거래 안에서 원 GET의 식별·추적·결과·회차 판정을 처리한다. */
final class TrackingPublication {
    private final MatchRepository matches;
    private final RoundRepository rounds;
    private final BiFunction<RoundKey, Decision, DecisionWrite<Decision>> recordRoundDecision;
    private final TrackingRepository db;

    TrackingPublication(MatchRepository matches, RoundRepository rounds,
                        BiFunction<RoundKey, Decision, DecisionWrite<Decision>> recordRoundDecision) {
        this.matches = matches;
        this.rounds = rounds;
        this.recordRoundDecision = recordRoundDecision;
        this.db = matches.tracking();
    }

    private boolean scope(State s, ObservedFixture.Request req, Instant now) {
        if (req.requestId() == null
                || req.requestId().isBlank()
                || req.startedAt().isBefore(s.edition())
                || req.checkedAt().isBefore(req.startedAt())
                || req.checkedAt().isAfter(now)
                || (s.phaseAt() != null && req.startedAt().isBefore(s.phaseAt()))) return false;
        if (req.endpoint() == LIVE)
            return req.coversLive(s.identity())
                    && s.kickoff() != null
                    && !req.startedAt().isBefore(s.kickoff().minusSeconds(300))
                    && s.step().equals("IDLE")
                    && !s.phase().equals("POSTPONED");
        return req.endpoint() == DETAIL
                && req.coversDetail(s.identity(), s.day())
                && s.detailDue()
                && s.due() != null && !req.startedAt().isBefore(s.due())
                && (s.identity().leagueFeed() ? req.startedAt().isBefore(s.due().plusSeconds(180))
                        : at(req.startedAt()).equals(at(s.due())))
                && (s.detailAt() == null || req.startedAt().isAfter(s.detailAt()));
    }

    Publication publish(
            Target t, ObservedFixture.Request req, List<TrackingMatch> rows, boolean notFound) {
        // 대회 → 경기 잠금 순서. 다른 대진이 같은 MAIN을 써도 확인된 홈·원정과 별칭으로 구별한다.
        var valid = new ArrayList<TrackingMatch>();
        for (var m : rows) {
            var f = m.fixture();
            if (req.equals(f.request())
                    && t.identity().equals(f.identity())
                    && (m.kickoffAt() == null
                            || f.sourceDate() == null
                            || java.time.LocalDate.ofInstant(
                                            m.kickoffAt(), java.time.ZoneOffset.UTC)
                                    .equals(f.sourceDate()))
                    && (req.endpoint() != DETAIL
                            || req.coversDetail(f.identity(), f.sourceDate()))
                    && matches.resolveSourceIds(
                                    new FeedObservation.SourceIds(
                                            req, f.identity(), f.sourceDate(), m.aliases()),
                                    false)
                            .filter(t.round().fixtureId()::equals)
                            .isPresent()) valid.add(m);
        }
        var locked = db.state(t.round(), true);
        if (locked.isEmpty()) return Publication.STALE;
        var s = locked.get();
        var now = matches.readWriterTime();
        if (!s.same(t)
                || ((TrackingReservation) t.reservation()).stage()
                        != (req.endpoint() == LIVE
                                ? io.pickoff.app.match.CollectionTargets.TrackingStage.LIVE
                                : io.pickoff.app.match.CollectionTargets.TrackingStage.DETAIL)
                || !scope(s, req, now)
                || req.endpoint() == DETAIL && !Objects.equals(t.dueAt(), s.due()))
            return Publication.STALE;
        if (req.endpoint() == DETAIL) db.detailObserved(s, req);
        if (valid.size() != 1) {
            if (!rows.isEmpty()) {
                db.openReview(s, "IDENTITY", Map.of("request", req, "rows", rows), now);
                db.step(s, "REVIEW", "IDENTITY", null);
                return Publication.HELD;
            }
            var missing =
                    new ResultEvidence.Missing(
                            req,
                            notFound
                                    ? ResultEvidence.Absence.NOT_FOUND
                                    : ResultEvidence.Absence.NOT_LISTED);
            if (req.endpoint() == LIVE) db.missing(s, req, now);
            else inconclusive(s, missing, "MISSING_MATCH", now);
            return Publication.APPLIED;
        }
        var m = valid.getFirst();
        var f = m.fixture();
        if (req.endpoint() == LIVE) {
            var write =
                    db.live(
                            s,
                            req,
                            new FeedObservation.Live(
                                    f.sourceFixtureId(),
                                    f.phase(),
                                    m.content(),
                                    m.lineupsAvailable()),
                            now);
            if (write != MatchRepository.LiveWrite.APPLIED)
                return switch (write) {
                    case DUPLICATE -> Publication.ALREADY_APPLIED;
                    case CONFLICT -> Publication.HELD;
                    default -> Publication.STALE;
                };
            matches.recordSourceIds(
                    new FeedObservation.SourceIds(req, f.identity(), f.sourceDate(), m.aliases()));
        }
        if (req.endpoint() == DETAIL) {
            db.evidence(s, m.evidence());
            if (f.phase() != ObservedFixture.Phase.UNKNOWN) db.completeIdentityRecheck(s.key());
        }
        evaluate(s, m.evidence(), m.kickoffAt(), now);
        return Publication.APPLIED;
    }

    ConfirmationOutcome confirm(RoundKey key, ResultEvidence observation) {
        ObservedFixture f =
                switch (observation) {
                    case ResultEvidence.Finished e -> e.fixture();
                    case ResultEvidence.Status e -> e.fixture();
                    case ResultEvidence.Missing ignored -> null;
                };
        var req = f == null ? ((ResultEvidence.Missing) observation).request() : f.request();
        if (observation instanceof ResultEvidence.Missing missing
                && missing.reason() == ResultEvidence.Absence.NOT_FOUND
                && req.endpoint() != DETAIL) return unchanged();
        if (f != null
                && (f.sourceFixtureId() == null
                        || matches.resolveSourceIds(
                                        new FeedObservation.SourceIds(
                                                req,
                                                f.identity(),
                                                f.sourceDate(),
                                                List.of(
                                                        new FeedObservation.Alias(
                                                                FeedObservation.IdKind.MAIN,
                                                                f.sourceFixtureId()))),
                                        false)
                                .filter(key.fixtureId()::equals)
                                .isEmpty())) return unchanged();
        var locked = db.state(key, true);
        if (locked.isEmpty()) return unchanged();
        var s = locked.get();
        var now = matches.readWriterTime();
        if (!scope(s, req, now)
                || f != null
                        && (!s.identity().equals(f.identity())
                                || req.endpoint() == DETAIL
                                        && !req.coversDetail(f.identity(), f.sourceDate())
                                || s.date() != null
                                        && f.sourceDate() != null
                                        && !s.date().equals(f.sourceDate()))) return unchanged();
        if (req.endpoint() == LIVE
                && (s.fresh() != null && req.trackingOrderTime().isBefore(s.fresh())
                        || !now.isBefore(req.trackingOrderTime().plusSeconds(300))))
            return unchanged();
        if (req.endpoint() == DETAIL) db.detailObserved(s, req);
        if (observation instanceof ResultEvidence.Missing missing) {
            if (req.endpoint() == DETAIL) return inconclusive(s, observation, "MISSING_MATCH", now);
            db.missing(s, missing.request(), now);
            return unchanged();
        }
        if (req.endpoint() == DETAIL && f != null && f.phase() != ObservedFixture.Phase.UNKNOWN) {
            db.completeIdentityRecheck(s.key());
        }
        return evaluate(s, observation, null, now);
    }

    private ConfirmationOutcome evaluate(
            State s, ResultEvidence observation, @Nullable Instant kickoff, Instant now) {
        if (observation instanceof ResultEvidence.Finished finished) {
            var f = finished.fixture();
            if (f.phase() != ObservedFixture.Phase.FINISHED
                    || finished.score().home() < 0
                    || finished.score().home() > 65535
                    || finished.score().away() < 0
                    || finished.score().away() > 65535) return unchanged();
            if (finished.score().home() == finished.score().away()
                    && !StatPalSport.forTournament(s.identity().tournamentId()).allowsTie(s.stage())) {
                db.phase(s, f, now);
                if (f.request().endpoint() == DETAIL) return inconclusive(s, finished, "MISSING_SCORE", now);
                db.requestDetail(s, "MISSING_SCORE", now);
                return held(s, "MISSING_SCORE", now);
            }
            db.phase(s, f, now);
            return finished(s, finished, now);
        }
        var status = (ResultEvidence.Status) observation;
        var f = status.fixture();
        boolean detail = f.request().endpoint() == DETAIL;
        if (f.phase() == ObservedFixture.Phase.CANCELLED && detail) {
            db.phase(s, f, now);
            return decide(s, null, status, now);
        }
        if (f.phase() == ObservedFixture.Phase.FINISHED
                && status.ftHome() != null
                && status.ftAway() != null) {
            return evaluate(
                    s,
                    new ResultEvidence.Finished(
                            f, new ResultEvidence.Score(status.ftHome(), status.ftAway())),
                    kickoff,
                    now);
        }
        if (detail && f.phase() == ObservedFixture.Phase.POSTPONED && s.started() != null)
            return inconclusive(s, status, "INTERRUPTED", now);
        if (s.candidate() != null) return inconclusive(s, status, "MISSING_SCORE", now);
        String reason =
                switch (f.phase()) {
                    case UNKNOWN -> "UNKNOWN_STATUS";
                    case CANCELLED -> "CANCEL_CANDIDATE";
                    case FINISHED -> "MISSING_SCORE";
                    case INTERRUPTED -> "INTERRUPTED";
                    case POSTPONED -> detail ? null : "POSTPONED";
                    default -> null;
                };
        if (f.phase() != ObservedFixture.Phase.CANCELLED
                && (detail || f.phase() != ObservedFixture.Phase.POSTPONED)) db.phase(s, f, now);
        if (reason != null) {
            if (detail) return inconclusive(s, status, reason, now);
            db.requestDetail(s, reason, now);
            return held(s, reason, now);
        }
        if (detail) {
            db.resolve(s, status, now);
            if (f.phase() == ObservedFixture.Phase.POSTPONED) {
                if (kickoff == null
                        || !kickoff.isAfter(now)
                        || Objects.equals(kickoff, s.kickoff()))
                    db.postponed(s, f.request().startedAt(), now);
                else
                    db.reschedule(
                            s.key(),
                            kickoff,
                            f.request().startedAt(),
                            now,
                            decision -> recordRoundDecision.apply(s.key(), decision));
            }
        }
        return unchanged();
    }

    private ConfirmationOutcome finished(State s, ResultEvidence.Finished result, Instant now) {
        var first = s.candidate();
        if (first == null && s.decision() != null) {
            if (result.fixture().request().endpoint() == DETAIL)
                return decide(s, result.score(), result, now);
            db.step(s, "DUE", "AWAITING_CONFIRMATION", after(now));
            return unchanged();
        }
        if (first == null && !rounds.hasPredictions(s.key()))
            return decide(s, result.score(), result, now);
        if (first == null) {
            var candidate = new ResultEvidence.Candidate(s.key(), result, now);
            db.candidate(s, candidate);
            db.hold(s, now);
            db.step(s, "DUE", "AWAITING_CONFIRMATION", after(now));
            return new ConfirmationOutcome.Provisional(candidate);
        }
        var req = result.fixture().request();
        if (!first.round().equals(s.key())
                || req.endpoint() != DETAIL
                || req.requestId().equals(first.observation().fixture().request().requestId())
                || req.startedAt().isBefore(after(first.storedAt()))
                || !result.fixture().identity().equals(first.observation().fixture().identity()))
            return unchanged();
        if (!first.observation().score().equals(result.score())) {
            var candidate = new ResultEvidence.Candidate(s.key(), result, now);
            db.openReview(
                    s,
                    "RESULT",
                    Map.of("reason", "SCORE_CONFLICT", "previous", first, "current", candidate),
                    now);
            db.candidate(s, candidate);
            db.hold(s, now);
            db.step(s, "REVIEW", "SCORE_CONFLICT", null);
            return held(s, "SCORE_CONFLICT", now);
        }
        if ("SCORE_CONFLICT".equals(s.reason()) && !db.operatorRechecked(s, first, req.startedAt()))
            return unchanged();
        return decide(s, result.score(), Map.of("first", first, "confirmation", result), now);
    }

    private ConfirmationOutcome inconclusive(
            State s, ResultEvidence e, String reason, Instant now) {
        boolean conflict = "SCORE_CONFLICT".equals(s.reason());
        if (conflict) reason = "SCORE_CONFLICT";
        db.hold(s, now);
        db.evidence(s, e);
        if ("DUE_RECHECK".equals(s.step()) || conflict) {
            db.openReview(
                    s,
                    "RESULT",
                    s.candidate() == null
                            ? Map.of("reason", reason, "observation", e)
                            : Map.of(
                                    "reason", reason, "candidate", s.candidate(), "observation", e),
                    now);
            db.step(s, "REVIEW", reason, null);
        } else {
            db.step(s, "WAIT_HOUR", reason, now.truncatedTo(ChronoUnit.HOURS).plusSeconds(3600));
        }
        return held(s, reason, now);
    }

    private ConfirmationOutcome decide(
            State s, ResultEvidence.@Nullable Score score, Object evidence, Instant now) {
        var actual = db.result(s, score, evidence, now);
        var decision =
                s.decision() != null
                        ? null
                        : recordRoundDecision.apply(
                                        s.key(),
                                        new RoundState.Decision(
                                                score == null
                                                        ? RoundState.Reason.CANCELLED
                                                        : RoundState.Reason.NORMAL,
                                                now))
                                .recorded();
        return new ConfirmationOutcome.Decided(actual, decision);
    }

    private static ConfirmationOutcome unchanged() {
        return new ConfirmationOutcome.Unchanged();
    }

    private static ConfirmationOutcome held(State s, String code, Instant now) {
        RoundState.HoldReason reason =
                switch (code) {
                    case "SCORE_CONFLICT" -> RoundState.HoldReason.SCORE_CONFLICT;
                    case "MISSING_SCORE" -> RoundState.HoldReason.MISSING_SCORE;
                    case "MISSING_MATCH" -> RoundState.HoldReason.MISSING_MATCH;
                    case "INTERRUPTED" -> RoundState.HoldReason.INTERRUPTED;
                    default -> RoundState.HoldReason.FEED_DELAY;
                };
        return new ConfirmationOutcome.Held(
                new RoundState.ResultHold(reason, s.hold() == null ? now : s.hold(), null));
    }
}
