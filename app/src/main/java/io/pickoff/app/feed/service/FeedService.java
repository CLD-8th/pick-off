package io.pickoff.app.feed.service;

import java.util.LinkedHashSet;
import java.util.HashSet;
import static io.pickoff.app.common.db.DatabaseRole.Kind.WORKER;

import io.pickoff.app.common.db.DatabaseRole;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.feed.FeedJob;
import io.pickoff.app.feed.LeagueFeed;
import io.pickoff.app.match.StatPalSport;
import io.pickoff.app.feed.FeedProperties;
import io.pickoff.app.feed.FeedScope;
import io.pickoff.app.feed.PreviewData;
import io.pickoff.app.feed.SeasonSchedule;
import io.pickoff.app.feed.SharedFeed;
import io.pickoff.app.feed.TrackingData;
import io.pickoff.app.feed.client.StatPalClient;
import io.pickoff.app.feed.repository.FeedCacheRepository;
import io.pickoff.app.feed.repository.FeedCacheRepository.SendPermission;
import io.pickoff.app.match.ObservedFixture;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.service.MatchService;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.ResourceAccessException;

import java.math.BigInteger;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

@DatabaseRole(WORKER)
@Service
public class FeedService {
    private static final Logger log = LoggerFactory.getLogger(FeedService.class);
    private final StatPalClient statpal;
    private final FeedCacheRepository cache;
    private final MatchService matches;
    private final PreviewCollection previews;
    private final TrackingCollection tracking;

    public FeedService(StatPalClient statpal, FeedCacheRepository cache, MatchService matches) {
        this.statpal = statpal;
        this.cache = cache;
        this.matches = matches;
        this.previews = new PreviewCollection(matches,cache);
        this.tracking = new TrackingCollection(matches);
    }

    /** 마감이 가까운 프리뷰부터 처리하며, 정각 작업의 대회별 순서는 워커가 보존한다. */
    public List<FeedJob> findDue(Instant now) {
        var targets = matches.findCollectionTargets(now);
        var jobs = new ArrayList<>(tracking.discover(targets, now));
        jobs.addAll(previews.discover(targets, now));
        Instant hour = now.truncatedTo(ChronoUnit.HOURS);
        for (var league : targets.tournamentIds()) jobs.add(new FeedJob(new FeedScope.Schedule(league),hour,List.of()));
        return List.copyOf(jobs);
    }

    public Outcome collectDue(FeedJob job) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) return Outcome.DEFERRED;
        String token = UUID.randomUUID().toString();
        try {
            boolean preview = isPreview(job.scope());
            if (TrackingCollection.handles(job.scope())) {
                job = tracking.pending(job);
                if (job.targets().isEmpty()) return Outcome.DEFERRED;
            }
            if (preview) {
                job = previews.pending(job);
                if (job.targets().isEmpty() || !previews.currentVersion(job.scope())) return Outcome.DEFERRED;
            }
            var existing = findReusable(job);
            if (existing.isPresent()) return publish(job, existing.get(), Outcome.REUSED);
            if (TrackingCollection.handles(job.scope())) {
                Instant now = matches.readWriterTime();
                if (!now.isBefore(job.slotEnd())) {
                    var next = tracking.advance(job, now);
                    return next.isPresent() ? collectDue(next.get()) : Outcome.DEFERRED;
                }
            }
            if (preview) {
                if (job.targets().size() > 1) {
                    var raw = cache.findReusable(new FeedJob(job.scope(), job.slotUtc(), List.of()));
                    if (raw.isPresent()) {
                        var started = raw.get().request().startedAt();
                        var eligible = job.targets().stream()
                                .filter(t -> t.evidenceNotBefore() == null || !started.isBefore(t.evidenceNotBefore())).toList();
                        if (!eligible.isEmpty()) return publish(new FeedJob(job.scope(), job.slotUtc(), eligible), raw.get(), Outcome.REUSED);
                    }
                }
                Instant now = matches.readWriterTime();
                if (!now.isBefore(job.slotEnd())) {
                    var next = previews.advanceExpired(job,now);
                    return next.isPresent() ? collectDue(next.get()) : Outcome.DEFERRED;
                }
                job = previews.lineupHint(job,now);
                if (job.targets().isEmpty()) return Outcome.APPLIED;
            }
            var claim = cache.acquire(job, token);
            if (claim != FeedCacheRepository.Claim.ACQUIRED) {
                return claim == FeedCacheRepository.Claim.DONE ? recoverCompletion(job) : Outcome.DEFERRED;
            }
            try {
                existing = findReusable(job);
                if (existing.isEmpty()) return fetch(job, token);
            } finally {
                try {
                    cache.releaseIfOwned(job, token);
                } catch (DataAccessException unavailable) {
                    log.warn("StatPal 수집 잠금 해제 미확인. slot={}", job.slotUtc());
                }
            }
            return publish(job, existing.orElseThrow(), Outcome.REUSED);
        } catch (DataAccessException unavailable) {
            log.warn("StatPal 수집 저장소 접근 실패. slot={} error={}", job.slotUtc(), unavailable.getClass().getSimpleName());
            return Outcome.DEFERRED;
        }
    }

    private java.util.Optional<SharedFeed> findReusable(FeedJob job) {
        // 라이브·상세는 여러 대진의 원본이다. 각 회차의 편성·예약 경계는 게시 거래에서 따로 확인한다.
        if (TrackingCollection.handles(job.scope())) {
            return cache.findReusable(new FeedJob(job.scope(), job.slotUtc(), List.of()));
        }
        return cache.findReusable(job);
    }

    private static boolean isPreview(FeedScope scope) {
        return !(scope instanceof FeedScope.Schedule) && !TrackingCollection.handles(scope);
    }

    private Outcome fetch(FeedJob job, String token) {
        boolean schedule = job.scope() instanceof FeedScope.Schedule;
        var timeout = FeedProperties.requestTimeout(job.scope());
        Instant end = job.slotEnd();
        for (int attempt = 0; attempt < 2; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(ThreadLocalRandom.current().nextLong(100, 301));
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                    return Outcome.DEFERRED;
                }
            }
            if (Thread.currentThread().isInterrupted()) return Outcome.DEFERRED;
            String id = UUID.randomUUID().toString();
            if (isPreview(job.scope())
                    && (previews.pending(job).targets().isEmpty()
                            || !previews.currentVersion(job.scope()))) return Outcome.DEFERRED;
            if (TrackingCollection.handles(job.scope())
                    && tracking.pending(job).targets().isEmpty()) return Outcome.DEFERRED;
            Instant started = matches.readWriterTime();
            if (started.isBefore(job.slotUtc()) || !started.plus(timeout).isBefore(end)) return Outcome.DEFERRED;
            var permission = cache.sendPermission(job, token);
            if (Thread.currentThread().isInterrupted()) return Outcome.DEFERRED;
            if (permission != SendPermission.ALLOWED) {
                if (schedule && attempt > 0 && permission == SendPermission.INSUFFICIENT_TIME) return fail(job, token);
                return Outcome.DEFERRED;
            }
            StatPalClient.Response response;
            try {
                response = statpal.fetch(job.scope());
                if (response.status() == 200) {
                    boolean leagueFeed = job.scope().sport() != StatPalSport.SOCCER;
                    if (leagueFeed)
                        response = new StatPalClient.Response(200, response.retryAfter(), LeagueFeed.project(job.scope(), response.body()));
                    if (schedule)
                        SeasonSchedule.read(job, source(job, id, started, started, response));
                    else if (!leagueFeed && TrackingCollection.handles(job.scope())) {
                        response =
                                new StatPalClient.Response(
                                        200,
                                        response.retryAfter(),
                                        TrackingData.project(job.scope(), response.body()));
                    } else if (!leagueFeed) PreviewData.validate(job.scope(), response.body());
                }
            } catch (ResourceAccessException | IllegalArgumentException | DateTimeException invalid) {
                response = null;
            }
            if (response != null) {
                switch (response.status()) {
                    case 200, 404 -> {
                        if ((schedule || job.scope() instanceof FeedScope.Live)
                                && response.status() == 404) return fail(job, token);
                        return save(job,token,id,started,end,response);
                    }
                    case 401 -> {
                        cache.blockUnauthorizedSoccer();
                        return Outcome.DEFERRED;
                    }
                    case 429 -> {
                        cache.recordRateLimit(id, Instant.now(), response.retryAfter());
                        return Outcome.DEFERRED;
                    }
                    default -> {
                        if (response.status() < 500 || response.status() >= 600) return fail(job, token);
                    }
                }
            }
            if (Thread.currentThread().isInterrupted()) return Outcome.DEFERRED;
        }
        return fail(job, token);
    }

    private Outcome save(FeedJob job, String token, String id, Instant started, Instant end, StatPalClient.Response response) {
        Instant checked = matches.readWriterTime();
        if (checked.isBefore(started) || !checked.isBefore(end)) return Outcome.DEFERRED;
        var raw = source(job,id,started,checked,response);
        try {
            if (!cache.completeIfOwned(job, token, raw)) return Outcome.DEFERRED;
        } catch (DataAccessException uncertain) {
            return recoverCompletion(job);
        }
        return publish(job, raw, Outcome.APPLIED);
    }

    private SharedFeed source(FeedJob job, String id, Instant started, Instant checked, StatPalClient.Response response) {
        String league =
                switch (job.scope()) {
                    case FeedScope.Schedule s -> s.tournamentId();
                    case FeedScope.Detail s -> s.tournamentId();
                    case FeedScope.Live s -> s.tournamentId();
                    case FeedScope.Standings s -> s.tournamentId();
                    case FeedScope.PrematchOdds s -> s.tournamentId();
                    default -> null;
                };
        var day = job.scope() instanceof FeedScope.Detail d ? d.sourceDate() : null;
        var updated =
                TrackingCollection.handles(job.scope()) && job.scope().sport() == StatPalSport.SOCCER && response.body() != null
                        ? TrackingData.providerTime(job.scope(), response.body())
                        : null;
        var request =
                new ObservedFixture.Request(
                        PreviewData.endpoint(job.scope()),
                        id,
                        league,
                        day,
                        started,
                        checked,
                        updated);
        return new SharedFeed(job.scope(),job.slotUtc(),request,response.status(),response.status()==404 ? null : response.body());
    }

    private Outcome fail(FeedJob job, String token) {
        try {
            if (!cache.failIfOwned(job,token)) return Outcome.DEFERRED;
            if (isPreview(job.scope())) previews.keep(job, null);
            return Outcome.FAILED;
        } catch (DataAccessException uncertain) {
            return recoverCompletion(job);
        }
    }

    private Outcome recoverCompletion(FeedJob job) {
        var stored = findReusable(job);
        if (stored.isPresent()) return publish(job, stored.get(), Outcome.REUSED);
        // done만 남으면 해당 슬롯은 종결됐다. 둘 다 없으면 다음 순회가 잠금·슬롯·계정 상태를 다시 검사한다.
        if (!cache.hasCompletion(job)) return Outcome.DEFERRED;
        if (isPreview(job.scope())) {
            if (cache.findReusable(new FeedJob(job.scope(), job.slotUtc(), List.of())).isPresent()
                    || job.scope() instanceof FeedScope.Lineups && cache.lineupReceipt(job).filter(r -> r.status() == 200).isPresent()) {
                return Outcome.DEFERRED;
            }
            previews.keep(job, null);
        }
        return Outcome.FAILED;
    }

    private Outcome publish(FeedJob job, SharedFeed raw, Outcome success) {
        try {
            apply(job, raw, success == Outcome.REUSED);
            return success;
        } catch (RuntimeException failure) {
            log.warn("StatPal 공유 응답 게시 실패. requestId={} error={}", raw.request().requestId(), failure.getClass().getSimpleName());
            return Outcome.FAILED;
        }
    }

    public void apply(FeedJob job, SharedFeed source) {
        apply(job, source, false);
    }

    private void apply(FeedJob job, SharedFeed source, boolean replay) {
        if (job.scope() instanceof FeedScope.Schedule) {
            var schedule = SeasonSchedule.read(job, source);
            // 식별 거래 전에 커밋된 내부 경기만 건너뛴다. 같은 main_id를 쓰는 별개 대진도 각각 처리한다.
            var seasons = new LinkedHashSet<String>();
            if (!schedule.season().isEmpty()) seasons.add(schedule.season());
            for (var entry : schedule.entries()) seasons.add(entry.fixture().identity().season());
            Set<FixtureId> applied = new HashSet<>();
            if (replay && !schedule.entries().isEmpty()) {
                for (var season : seasons) applied.addAll(matches.findAppliedScheduleFixtures(
                        schedule.league(), season, source.request().startedAt()));
            }
            RuntimeException failure = null;
            for (var entry : schedule.entries()) {
                try {
                    matches.publishScheduledFixture(entry, applied);
                } catch (RuntimeException failedRow) {
                    if (failure == null) failure = failedRow;
                }
            }
            // 대상을 식별하지 못한 게시가 있으면 그 회차의 WAIT_HOUR를 앞당기지 않는다.
            if (failure != null) throw failure;
            for (var season : seasons) {
                BigInteger after = BigInteger.ZERO;
                while (true) {
                    var waiting = matches.findHourlyWaiters(schedule.league(), season, job.slotUtc(), after);
                    if (waiting.isEmpty()) break;
                    for (var round : waiting) {
                        try {
                            matches.advanceHourlyWait(round, season, job.slotUtc(), source.request());
                        } catch (RuntimeException failedWaiter) {
                            if (failure == null) failure = failedWaiter;
                        }
                    }
                    after = waiting.getLast().fixtureId().value();
                }
            }
            if (failure != null) throw failure;
            return;
        }
        if (TrackingCollection.handles(job.scope())) tracking.apply(job, source);
        else previews.apply(job, source);
    }

    public void recoverDueHolds() {
        final int pageSize = 100;
        RoundKey after = null;
        while (!Thread.currentThread().isInterrupted()) {
            var page = matches.findDueHolds(after, pageSize);
            for (var key : page) {
                if (Thread.currentThread().isInterrupted()) return;
                try {
                    matches.openDueHold(key);
                } catch (RuntimeException unavailable) {
                    log.warn(
                            "보류 리뷰 복구 실패. fixture={} round={} error={}",
                            key.fixtureId().value(),
                            key.roundNo(),
                            unavailable.getClass().getSimpleName());
                }
            }
            if (page.size() < pageSize) return;
            after = page.getLast();
        }
    }

    public enum Outcome { APPLIED, REUSED, DEFERRED, FAILED }
}
