package io.pickoff.app.feed.service;

import io.pickoff.app.match.MarketPrices;
import io.pickoff.app.feed.*;
import io.pickoff.app.feed.repository.FeedCacheRepository;
import io.pickoff.app.match.CollectionTargets;
import io.pickoff.app.match.CollectionTargets.*;
import io.pickoff.app.match.FeedObservation;
import io.pickoff.app.match.service.MatchService;

import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

final class PreviewCollection {
    private final MatchService matches;
    private final FeedCacheRepository cache;

    PreviewCollection(MatchService matches, FeedCacheRepository cache) {
        this.matches = matches;
        this.cache = cache;
    }

    private record Group(FeedScope scope, Instant slot) {}

    List<FeedJob> discover(CollectionTargets targets, Instant now) {
        var groups = new LinkedHashMap<Group, List<Target>>();
        var finals = new HashMap<List<String>, OptionalLong>();
        for (var target : targets.fixtures()) {
            if (!(target.reservation() instanceof PreviewReservation reservation)) continue;
            var stage = reservation.stage();
            var pair = target.identity();
            register(groups, target, new FeedScope.PrematchOdds(pair.tournamentId()), now);
            if (pair.leagueFeed()) continue;
            if (stage != PreviewStage.PREVIEW_24H && !target.lineupsConfirmed() && target.sourceFixtureId() != null)
                register(groups, target, new FeedScope.Lineups(target.sourceFixtureId()), now);
            String season = pair.season() == null ? "" : pair.season().replace('/', '-');
            if (season.matches("[0-9]{4}(-[0-9]{4})?")) {
                var standings = target.atStage(stage == PreviewStage.PREVIEW_24H ? stage : PreviewStage.PREVIEW_2H);
                register(groups, standings, new FeedScope.Standings(pair.tournamentId(), season), now);
            }
            String home = pair.homeTeamId(), away = pair.awayTeamId();
            if (home == null || away == null) continue;
            var teams = Arrays.compareUnsigned(home.getBytes(StandardCharsets.UTF_8), away.getBytes(StandardCharsets.UTF_8)) < 0
                    ? List.of(home, away) : List.of(away, home);
            var count = finals.computeIfAbsent(teams, ids -> matches.countFinalMeetings(ids.get(0), ids.get(1)));
            if (count.isPresent()) register(groups, target.atStage(PreviewStage.PREVIEW_24H),
                    new FeedScope.HeadToHead(teams.get(0), teams.get(1), count.getAsLong()), now);
        }
        return groups.entrySet().stream().map(e -> new FeedJob(e.getKey().scope(), e.getKey().slot(), List.copyOf(e.getValue()))).toList();
    }

    private void register(Map<Group, List<Target>> groups, Target target, FeedScope scope, Instant now) {
        Long version = scope instanceof FeedScope.HeadToHead h ? h.finalCount() : null;
        matches.reservePreview(target, PreviewData.endpoint(scope), slot(now), version).ifPresent(work ->
                groups.computeIfAbsent(new Group(scope, work.slot()), k -> new ArrayList<>()).add(target.withWork(work)));
    }

    static Instant slot(Instant time) {
        return io.pickoff.app.common.time.CollectionSlot.at(time);
    }

    boolean currentVersion(FeedScope scope) {
        return !(scope instanceof FeedScope.HeadToHead h)
                || matches.countFinalMeetings(h.firstTeamId(), h.secondTeamId()).orElse(-1) == h.finalCount();
    }

    FeedJob pending(FeedJob job) {
        return new FeedJob(job.scope(), job.slotUtc(), job.targets().stream().filter(target -> target.work() == null || matches.pendingPreview(target)).toList());
    }

    FeedJob lineupHint(FeedJob job, Instant now) {
        if (!(job.scope() instanceof FeedScope.Lineups) || job.targets().stream().noneMatch(PreviewCollection::earlyLineup)) return job;
        var live = cache.findReusable(new FeedJob(new FeedScope.Live(), slot(now), List.of()));
        if (live.isEmpty()) return job;
        var keep = new ArrayList<Target>();
        for (var target : job.targets()) {
            if (earlyLineup(target) && PreviewData.lineupUnavailableHint(target, live.get(), now)) {
                if (target.work() != null) matches.skipLineup(target, live.get().request().requestId());
            } else keep.add(target);
        }
        return new FeedJob(job.scope(), job.slotUtc(), List.copyOf(keep));
    }

    private static boolean earlyLineup(Target target) {
        return ((PreviewReservation) target.reservation()).stage() != PreviewStage.PREVIEW_30M;
    }

    /** 전송 창이 끝난 원 슬롯을 먼저 읽은 뒤, 본문 없이 남은 수신 근거와 DB 예약을 대조한다. */
    Optional<FeedJob> advanceExpired(FeedJob job, Instant now) {
        var receipt = job.scope() instanceof FeedScope.Lineups ? cache.lineupReceipt(job) : Optional.<FeedCacheRepository.LineupReceipt>empty();
        if (receipt.isEmpty() && cache.hasCompletion(job)
                && cache.findReusable(new FeedJob(job.scope(), job.slotUtc(), List.of())).isEmpty()) {
            keep(job, null);
            return Optional.empty();
        }
        Instant next = slot(now);
        var moved = new ArrayList<Target>();
        var proof = receipt.orElse(null);
        for (var target : job.targets()) {
            if (target.work() == null) continue;
            boolean recover = false;
            boolean superseded = proof != null && proof.request() != null && target.evidenceNotBefore() != null
                    && proof.request().startedAt().isBefore(target.evidenceNotBefore());
            if (proof != null && !superseded) {
                if (proof.status() == 404) {
                    var empty = new SharedFeed(job.scope(), job.slotUtc(), proof.request(), 404, null);
                    finish(target, PreviewData.observation(target, empty), proof.request().requestId());
                    continue;
                }
                if (proof.status() == 200 && now.isBefore(proof.request().checkedAt().plusSeconds(300))) continue;
                if (proof.status() != 200 || earlyLineup(target) || target.work().recovery()) {
                    finish(target, null, proof.request() == null ? null:proof.request().requestId());
                    continue;
                }
                recover = true;
            }
            if (matches.movePreview(target, next, recover)) {
                var w = target.work();
                moved.add(target.withWork(new PreviewWork(w.id(), w.item(), next, w.recovery() || recover)));
            }
        }
        return moved.isEmpty() ? Optional.empty() : Optional.of(new FeedJob(job.scope(), next, List.copyOf(moved)));
    }

    void keep(FeedJob job, @Nullable String requestId) {
        for (var target : job.targets()) finish(target, null, requestId);
    }

    void apply(FeedJob job, SharedFeed raw) {
        if (!job.scope().equals(raw.scope()) || raw.request().endpoint() != PreviewData.endpoint(job.scope())
                || raw.slotUtc().isAfter(job.slotUtc())
                || (job.scope() instanceof FeedScope.Lineups || raw.sourceStatus() == 404) && !job.slotUtc().equals(raw.slotUtc())
                || (raw.sourceStatus() != 200 && raw.sourceStatus() != 404)) throw new IllegalArgumentException("원 프리뷰 범위 불일치");
        if (raw.sourceStatus() == 200) PreviewData.validate(job.scope(), raw.data());
        RuntimeException failed = null;
        for (var target : job.targets()) {
            try {
                if (job.scope() instanceof FeedScope.PrematchOdds && (raw.sourceStatus() == 200 || target.identity().leagueFeed())) {
                    applyPrice(target, job, raw);
                } else {
                    finish(target, PreviewData.observation(target, raw), raw.request().requestId());
                }
            } catch (RuntimeException failure) {
                if (failed == null) failed = failure;
            }
        }
        if (failed != null) throw failed;
    }

    private void applyPrice(Target target, FeedJob job, SharedFeed raw) {
        var price = PrematchPrices.read(target, raw);
        if (target.identity().leagueFeed()) {
            if (price == null) {
                var unavailable = new FeedObservation.Prices((PreviewReservation) target.reservation(),
                        MarketPrices.Availability.WAITING, null);
                finish(target, new FeedObservation(target.round(), target.identity(), raw.request(), unavailable),
                        raw.request().requestId());
            }
            else matches.publishIdentifiedPrices(target, price.observation(), price.source());
            return;
        }
        var one = new FeedJob(job.scope(), job.slotUtc(), List.of(target));
        var sources = FeedSourceIds.read(one, raw);
        for (var ids : sources) {
            if (price == null || !price.source().equals(ids)) matches.recordSourceIds(ids);
        }
        if (price != null && sources.contains(price.source())) {
            matches.publishIdentifiedPrices(target, price.observation(), price.source());
        } else {
            finish(target, null, raw.request().requestId());
        }
    }

    private void finish(Target target, @Nullable FeedObservation value, @Nullable String requestId) {
        if (target.work() != null) matches.finishPreview(target, value, requestId);
        else if (value != null) matches.applyFeedObservation(value);
    }
}
