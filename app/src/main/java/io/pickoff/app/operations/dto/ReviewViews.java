package io.pickoff.app.operations.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.pickoff.app.match.FixtureReview;
import io.pickoff.app.match.FixtureReview.Kind;
import io.pickoff.app.match.ObservedFixture;
import io.pickoff.app.match.ReviewCommand.IdentityAction;
import io.pickoff.app.match.ReviewResult.Step;
import io.pickoff.app.match.RoundState.Reason;
import io.pickoff.app.match.dto.FixtureDetail.Decision;
import java.time.Instant;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

/** 운영 API가 반환하는 값. 내부 BIGINT ID는 십진 문자열이다. */
public final class ReviewViews {
    private ReviewViews() {}

    public record Hold(String fixtureId, @Nullable String homeTeamName, @Nullable String awayTeamName,
                       long roundNo, String reason, Step step, @Nullable String reviewId,
                       @Nullable Kind reviewKind, @Nullable Long evidenceVersion, @Nullable Instant holdSince,
                       @Nullable Instant refundEligibleAt, @Nullable Instant nextCheckAt) {}

    public record HoldDetail(String reviewId, String fixtureId, @Nullable String homeTeamName, @Nullable String awayTeamName,
                             long roundNo, FixtureReview.Kind reviewKind, String state,
                             String reason, Step step, long evidenceVersion, JsonNode evidence, @Nullable Instant observedAt,
                             @Nullable Instant holdSince, @Nullable Instant refundEligibleAt, @Nullable Instant nextCheckAt,
                             @Nullable Resolution resolution) {}

    public record IdentityReview(String reviewId, String fixtureId, long roundNo, long evidenceVersion, String state,
                                 ObservedFixture.Identity original, JsonNode candidate, @Nullable Resolution resolution) {}
    public record Resolution(@Nullable String operatorMemberId, String reason, Instant decidedAt, JsonNode receipt) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record IdentityReceipt(String reviewId, String fixtureId, IdentityAction action, long evidenceVersion,
                                  @Nullable String splitFixtureId, @Nullable Step step,
                                  @Nullable Decision decision, @Nullable Reason reason) {}
    public record RecheckReceipt(String reviewId, String fixtureId, FixtureReview.Decision state, long evidenceVersion,
                                 Instant scheduledAt) {}
    public record RefundReceipt(String reviewId, String fixtureId, long roundNo, Decision decision,
                                Reason reason, Instant decidedAt) {}
}
