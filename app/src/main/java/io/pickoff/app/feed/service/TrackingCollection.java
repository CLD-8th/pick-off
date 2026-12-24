package io.pickoff.app.feed.service;

import io.pickoff.app.common.time.CollectionSlot;
import io.pickoff.app.feed.FeedJob;
import io.pickoff.app.feed.FeedScope;
import io.pickoff.app.feed.SharedFeed;
import io.pickoff.app.feed.TrackingData;
import io.pickoff.app.match.CollectionTargets;
import io.pickoff.app.match.CollectionTargets.Target;
import io.pickoff.app.match.CollectionTargets.TrackingReservation;
import io.pickoff.app.match.CollectionTargets.TrackingStage;
import io.pickoff.app.match.service.MatchService;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;

final class TrackingCollection {
    private final MatchService matches;

    TrackingCollection(MatchService matches) {
        this.matches = matches;
    }

    static boolean handles(FeedScope scope) {
        return scope instanceof FeedScope.Live || scope instanceof FeedScope.Detail;
    }

    private record Group(FeedScope scope, Instant slot) {}

    List<FeedJob> discover(CollectionTargets targets, Instant now) {
        var groups = new LinkedHashMap<Group, List<Target>>();
        for (var t : targets.fixtures()) {
            if (!(t.reservation() instanceof TrackingReservation r)) continue;
            if (r.stage() == TrackingStage.LIVE) {
                groups.computeIfAbsent(
                                new Group(new FeedScope.Live(t.identity().leagueFeed() ? t.identity().tournamentId() : null), CollectionSlot.at(now)),
                                k -> new ArrayList<>())
                        .add(t);
            } else {
                var day =
                        t.sourceDate() != null
                                ? t.sourceDate()
                                : r.kickoffAt() == null
                                        ? null
                                        : LocalDate.ofInstant(r.kickoffAt(), ZoneOffset.UTC);
                if (day != null)
                    matches.reserveTrackingDetail(t, now, false)
                            .ifPresent(
                                    reserved ->
                                            groups.computeIfAbsent(
                                                            new Group(
                                                                    detailScope(reserved, day, now),
                                                                    CollectionSlot.at(reserved.dueAt())),
                                                            k -> new ArrayList<>())
                                                    .add(reserved));
            }
        }
        return groups.entrySet().stream()
                .map(
                        e ->
                                new FeedJob(
                                        e.getKey().scope(),
                                        e.getKey().slot(),
                                        List.copyOf(e.getValue())))
                .toList();
    }

    private static FeedScope.Detail detailScope(Target target, LocalDate day, Instant now) {
        var league = target.identity().tournamentId();
        if (!target.identity().leagueFeed()) return new FeedScope.Detail(league, day);
        boolean season = league.equals("nba") || league.equals("nhl")
                || ((TrackingReservation) target.reservation()).hourlyRecheck()
                || day.isBefore(LocalDate.ofInstant(now, ZoneOffset.UTC).minusDays(1));
        return new FeedScope.Detail(league, null, season);
    }

    FeedJob pending(FeedJob job) {
        return new FeedJob(
                job.scope(),
                job.slotUtc(),
                job.targets().stream().filter(matches::pendingTracking).toList());
    }

    Optional<FeedJob> advance(FeedJob job, Instant now) {
        if (!(job.scope() instanceof FeedScope.Detail)) return Optional.empty();
        var slot = CollectionSlot.at(now);
        var targets =
                job.targets().stream()
                        .map(t -> matches.reserveTrackingDetail(t, now, true))
                        .flatMap(Optional::stream)
                        .filter(t -> t.dueAt().equals(slot))
                        .toList();
        return targets.isEmpty()
                ? Optional.empty()
                : Optional.of(new FeedJob(job.scope(), slot, targets));
    }

    void apply(FeedJob job, SharedFeed raw) {
        var data = new TrackingData(job, raw);
        RuntimeException first = null;
        for (var t : job.targets()) {
            try {
                matches.publishTracking(
                        t,
                        raw.request(),
                        data.candidates(t, raw.request()),
                        raw.sourceStatus() == 404);
            } catch (RuntimeException failed) {
                if (first == null) first = failed;
            }
        }
        if (first != null) throw first;
    }
}
