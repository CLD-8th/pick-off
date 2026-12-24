package io.pickoff.app.match;

import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;

/** 한 경기 행에서 함께 읽은 대진·별칭·상태·점수. 상세의 요청 날짜는 원 GET에 남긴다. */
public record TrackingMatch(
        ObservedFixture fixture,
        List<FeedObservation.Alias> aliases,
        FeedObservation.LiveContent content,
        @Nullable Boolean lineupsAvailable,
        @Nullable Instant kickoffAt) {
    public TrackingMatch {
        aliases = List.copyOf(aliases);
    }

    public ResultEvidence evidence() {
        if (fixture.phase() == ObservedFixture.Phase.FINISHED
                && content.ftHome() != null
                && content.ftAway() != null) {
            return new ResultEvidence.Finished(
                    fixture, new ResultEvidence.Score(content.ftHome(), content.ftAway()));
        }
        return new ResultEvidence.Status(fixture, content.ftHome(), content.ftAway());
    }
}
