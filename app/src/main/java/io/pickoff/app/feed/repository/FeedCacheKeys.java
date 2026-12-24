package io.pickoff.app.feed.repository;

import io.pickoff.app.common.time.CollectionSlot;
import io.pickoff.app.match.StatPalSport;
import io.pickoff.app.feed.FeedJob;
import io.pickoff.app.feed.FeedScope;
import io.pickoff.app.feed.SharedFeed;
import io.pickoff.app.match.ObservedFixture.Endpoint;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Objects;
import org.springframework.web.util.UriUtils;

/** 동일한 공급자 GET의 저장 범위, 슬롯과 절대 만료 시각. */
record FeedCacheKeys(String raw, String done, String lease, FeedScope scope, Instant slot) {
    static FeedCacheKeys of(String prefix, FeedJob job) {
        FeedScope scope = job.scope();
        Instant slot = job.slotUtc();
        if (!slot.equals(slot.truncatedTo(java.time.temporal.ChronoUnit.SECONDS))
                || Math.floorMod(slot.getEpochSecond(), scope instanceof FeedScope.Schedule ? 3600 : CollectionSlot.SECONDS) != 0) {
            throw new IllegalArgumentException("UTC 수집 슬롯의 시작 시각이 필요합니다");
        }
        String name = switch (scope) {
            case FeedScope.Schedule s -> "schedule:" + s.sport().code() + ":" + part(s.tournamentId());
            case FeedScope.Live s -> "live:" + s.sport().code();
            case FeedScope.Standings s -> "standings:soccer:" + part(s.tournamentId()) + ":" + part(s.querySeason());
            case FeedScope.PrematchOdds s -> "odds:" + s.sport().code() + ":" + part(s.tournamentId());
            case FeedScope.Lineups s -> "lineups:soccer:" + part(s.sourceFixtureId());
            case FeedScope.Detail s -> "detail:" + s.sport().code() + ":" + part(s.tournamentId()) + ":"
                    + (s.sport() == StatPalSport.SOCCER ? Objects.requireNonNull(s.sourceDate())
                            : s.seasonSchedule() ? "schedule" : "plays");
            case FeedScope.HeadToHead s -> {
                if (s.finalCount() < 0) throw new IllegalArgumentException("잘못된 맞대결 건수");
                String first = s.firstTeamId(), second = s.secondTeamId();
                String a = part(first), b = part(second);
                boolean ordered = Arrays.compareUnsigned(first.getBytes(StandardCharsets.UTF_8),
                        second.getBytes(StandardCharsets.UTF_8)) <= 0;
                yield "h2h:soccer:" + (ordered ? a + ":" + b : b + ":" + a);
            }
        };
        String version = scope instanceof FeedScope.HeadToHead h ? ":v" + h.finalCount() : "";
        String slotSuffix = ":" + slot.getEpochSecond();
        String rawSuffix = scope instanceof FeedScope.Detail || scope instanceof FeedScope.Lineups ? slotSuffix : version;
        return new FeedCacheKeys(prefix + "raw:" + name + rawSuffix, prefix + "done:" + name + slotSuffix + version,
                prefix + "lease:" + name, scope, slot);
    }

    static String part(String text) {
        if (text == null || text.isBlank()) throw new IllegalArgumentException("빈 수집 키 구성값");
        return UriUtils.encode(text, StandardCharsets.UTF_8);
    }

    Instant slotEnd() {
        return slot.plusSeconds(scope.slotSeconds());
    }

    boolean retainForPublication() {
        return scope instanceof FeedScope.Detail || scope instanceof FeedScope.Lineups;
    }

    Instant rawUntil(SharedFeed source) {
        Instant checked = source.request().checkedAt();
        return switch (scope) {
            case FeedScope.Schedule ignored -> source.slotUtc().plusSeconds(scope.slotSeconds());
            case FeedScope.Live ignored -> source.slotUtc().plusSeconds(scope.slotSeconds());
            case FeedScope.Standings ignored -> checked.plusSeconds(3600);
            case FeedScope.PrematchOdds ignored -> checked.plusSeconds(1800);
            case FeedScope.HeadToHead ignored -> checked.plusSeconds(86400);
            case FeedScope.Lineups ignored -> checked.plusSeconds(300);
            case FeedScope.Detail ignored -> checked.plusSeconds(300);
        };
    }

    boolean matchesOrigin(SharedFeed source) {
        var request = source.request();
        if (request == null || request.requestId() == null || request.requestId().isBlank()
                || request.startedAt() == null || request.checkedAt() == null || source.slotUtc() == null
                || request.checkedAt().isBefore(request.startedAt()) || request.startedAt().isBefore(source.slotUtc())
                || !request.checkedAt().isBefore(source.slotUtc().plusSeconds(scope.slotSeconds()))) return false;
        boolean missing = source.sourceStatus() == 404 && source.data() == null
                && !(scope instanceof FeedScope.Schedule) && !(scope instanceof FeedScope.Live);
        if (!missing && (source.sourceStatus() != 200 || source.data() == null || !source.data().isObject())) return false;
        if (!(scope instanceof FeedScope.Detail) && request.requestedDate() != null) return false;
        return switch (scope) {
            case FeedScope.Schedule s -> request.endpoint() == Endpoint.SCHEDULE && s.tournamentId().equals(request.tournamentId());
            case FeedScope.Standings s -> request.endpoint() == Endpoint.STANDINGS && s.tournamentId().equals(request.tournamentId());
            case FeedScope.PrematchOdds s -> request.endpoint() == Endpoint.PREMATCH_ODDS && s.tournamentId().equals(request.tournamentId());
            case FeedScope.Detail s -> request.endpoint() == Endpoint.DETAIL && s.tournamentId().equals(request.tournamentId())
                    && Objects.equals(s.sourceDate(), request.requestedDate());
            case FeedScope.Live s -> request.endpoint() == Endpoint.LIVE && Objects.equals(s.tournamentId(), request.tournamentId());
            case FeedScope.HeadToHead ignored -> request.endpoint() == Endpoint.HEAD_TO_HEAD;
            case FeedScope.Lineups ignored -> request.endpoint() == Endpoint.LINEUPS;
        };
    }

    boolean reusable(FeedJob job, SharedFeed source, Instant now) {
        if (now.isBefore(slot) || !matchesOrigin(source) || !rawUntil(source).isAfter(now) || source.slotUtc().isAfter(slot)) return false;
        if ((source.sourceStatus()==404 || scope instanceof FeedScope.Schedule || scope instanceof FeedScope.Live || retainForPublication())
                && !slot.equals(source.slotUtc())) return false;
        return job.targets().stream().noneMatch(target -> target.evidenceNotBefore() != null
                && source.request().startedAt().isBefore(target.evidenceNotBefore()));
    }
}
