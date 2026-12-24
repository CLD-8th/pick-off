package io.pickoff.app.runtime.worker;

import io.pickoff.app.feed.client.TeamEmblemClient;
import io.pickoff.app.feed.client.TeamEmblemClient.Image;
import io.pickoff.app.feed.client.TeamEmblemClient.Reason;
import io.pickoff.app.feed.client.TeamEmblemClient.Throttled;
import io.pickoff.app.feed.client.TeamEmblemClient.Unavailable;
import io.pickoff.app.feed.repository.FeedCacheRepository;
import io.pickoff.app.match.repository.TeamEmblemRepository;
import io.pickoff.app.match.repository.TeamEmblemRepository.LeagueTeam;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

@Component
public class TeamEmblemWorker {
    private static final Duration RETRY = Duration.ofMinutes(1);
    private static final Duration MISSING = Duration.ofDays(1);
    private final TeamEmblemRepository emblems;
    private final TeamEmblemClient provider;
    private final FeedCacheRepository limits;
    private final Clock clock;
    private Instant pollAfter = Instant.MIN;

    public TeamEmblemWorker(TeamEmblemRepository emblems, TeamEmblemClient provider,
                            FeedCacheRepository limits, Clock clock) {
        this.emblems = emblems;
        this.provider = provider;
        this.limits = limits;
        this.clock = clock;
    }

    void runOne() {
        Instant now = clock.instant();
        if (now.isBefore(pollAfter) || !limits.tryStartTeamEmblemDownload()) return;
        var candidate = emblems.missingLeagueEmblems().stream()
                .filter(team -> provider.hasLeagueLogo(team.league(), team.sourceId()))
                .filter(team -> limits.reserveLeagueEmblem(team.league(), team.teamId(), RETRY))
                .findFirst();
        if (candidate.isPresent()) {
            downloadLeagueLogo(candidate.orElseThrow());
            return;
        }
        var task = emblems.claim();
        if (task.isEmpty()) {
            pollAfter = now.plusSeconds(15);
            return;
        }

        var claim = task.orElseThrow();
        var outcome = provider.fetchSoccer(claim.sourceId());
        if (Thread.currentThread().isInterrupted()) return;
        switch (outcome) {
            case Image image -> emblems.save(claim, image.png(), sha256(image.png()));
            case Unavailable error -> emblems.retry(claim, error.reason() == Reason.MISSING ? MISSING : RETRY);
            case Throttled error -> {
                Duration wait = rateDelay(error.retryAfter(), clock.instant());
                limits.deferTeamEmblemDownloads(wait);
                emblems.retry(claim, wait);
            }
        }
    }

    private void downloadLeagueLogo(LeagueTeam team) {
        var outcome = provider.fetchLeagueLogo(team.league(), team.sourceId());
        if (Thread.currentThread().isInterrupted()) return;
        switch (outcome) {
            case Image image -> emblems.saveLeagueEmblem(team, image.png(), sha256(image.png()));
            case Unavailable error -> {
                if (error.reason() == Reason.MISSING) limits.deferLeagueEmblem(team.league(), team.teamId(), MISSING);
            }
            case Throttled error -> {
                Duration wait = rateDelay(error.retryAfter(), clock.instant());
                limits.deferTeamEmblemDownloads(wait);
                limits.deferLeagueEmblem(team.league(), team.teamId(), wait);
            }
        }
    }

    static Duration rateDelay(@Nullable String retryAfter, Instant now) {
        if (retryAfter == null) return RETRY;
        String value = retryAfter.strip();
        long seconds;
        try {
            if (value.matches("[0-9]+")) {
                seconds = Long.parseLong(value);
            } else {
                var headers = new HttpHeaders();
                headers.set(HttpHeaders.RETRY_AFTER, value);
                long deadline = headers.getFirstDate(HttpHeaders.RETRY_AFTER);
                // HTTP-date는 초 단위다. 두 저장소의 대기가 그 시각보다 먼저 끝나지 않게 한다.
                seconds = Instant.ofEpochMilli(deadline).getEpochSecond() - now.getEpochSecond();
            }
        } catch (NumberFormatException tooLarge) {
            return MISSING;
        } catch (IllegalArgumentException badDate) {
            return RETRY;
        }
        return Duration.ofSeconds(Math.clamp(seconds, RETRY.toSeconds(), MISSING.toSeconds()));
    }

    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK SHA-256을 사용할 수 없습니다.", impossible);
        }
    }
}
