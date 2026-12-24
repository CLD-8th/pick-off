package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.pickoff.app.match.FixtureReview;
import io.pickoff.app.match.ReviewCommand;
import io.pickoff.app.match.ReviewCommand.IdentityAction;
import io.pickoff.app.match.ReviewResult.Step;
import io.pickoff.app.match.RoundState;
import io.pickoff.app.match.dto.FixtureDetail.Decision;
import io.pickoff.app.match.service.MatchService;
import io.pickoff.app.operations.dto.HoldCommandRequest;
import io.pickoff.app.operations.dto.IdentityDecisionRequest;
import io.pickoff.app.operations.dto.ReviewViews;
import io.pickoff.app.operations.service.OperationsService;
import jakarta.validation.Validation;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

class OperationsContractTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void commandTypesAcceptOnlyASupportedActionPositiveUnsignedVersionAndReason() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            assertEquals(3, IdentityAction.values().length);
            assertTrue(validator.validate(new IdentityDecisionRequest(IdentityAction.SPLIT, 4_294_967_295L, "대진 분리")).isEmpty());
            assertFalse(validator.validate(new IdentityDecisionRequest(null, 1L, "대진 분리")).isEmpty());
            assertTrue(validator.validate(new HoldCommandRequest(1L, "a".repeat(500))).isEmpty());
            var supplementary = "🏟".repeat(500);
            assertTrue(validator.validate(new HoldCommandRequest(1L, supplementary)).isEmpty());
            assertFalse(validator.validate(new IdentityDecisionRequest(IdentityAction.SPLIT, 1L, supplementary + "장")).isEmpty());
            for (var invalid : List.of(new HoldCommandRequest(null, "사유"), new HoldCommandRequest(0L, "사유"),
                    new HoldCommandRequest(4_294_967_296L, "사유"), new HoldCommandRequest(1L, " "),
                    new HoldCommandRequest(1L, "a".repeat(501)))) {
                assertFalse(validator.validate(invalid).isEmpty());
            }
        }
    }

    @Test
    void identityDecisionReaderPreservesTheStrictTypeAndActionContract() {
        var decision = JSON.readValue("""
                {"expectedVersion":4294967295,"reason":"  대진 분리  ","action":"SPLIT"}
                """, IdentityDecisionRequest.class);
        assertEquals(new IdentityDecisionRequest(IdentityAction.SPLIT, 4_294_967_295L, "대진 분리"), decision);
        assertNull(JSON.readValue("""
                {"expectedVersion":1,"reason":"근거","action":"UNSUPPORTED"}
                """, IdentityDecisionRequest.class).action());
        assertThrows(JacksonException.class, () -> JSON.readValue("""
                {"expectedVersion":1,"reason":"근거","action":2}
                """, IdentityDecisionRequest.class));
    }

    @Test
    void recheckAndRefundReturnDistinctReceiptsAndKeepNumericIdsAsStrings() {
        var at = Instant.parse("2026-11-29T01:15:15Z");
        var reserved = new ReviewViews.RecheckReceipt("72", "301", FixtureReview.Decision.RECHECK_REQUESTED, 3, at);
        var refunded = new ReviewViews.RefundReceipt("72", "301", 1, Decision.VOID, RoundState.Reason.RESULT_TIMEOUT, at);
        assertEquals(JSON.readTree("""
                {"reviewId":"72","fixtureId":"301","state":"RECHECK_REQUESTED","evidenceVersion":3,"scheduledAt":"2026-11-29T01:15:15Z"}
                """), JSON.readTree(JSON.writeValueAsString(reserved)));
        assertEquals(JSON.readTree("""
                {"reviewId":"72","fixtureId":"301","roundNo":1,"decision":"VOID","reason":"RESULT_TIMEOUT","decidedAt":"2026-11-29T01:15:15Z"}
                """), JSON.readTree(JSON.writeValueAsString(refunded)));
        var replaced = new ReviewViews.IdentityReceipt("72", "301", IdentityAction.REPLACED, 3, null, null,
                Decision.VOID, RoundState.Reason.REPLACED);
        assertEquals(JSON.readTree("""
                {"reviewId":"72","fixtureId":"301","action":"REPLACED","evidenceVersion":3,"decision":"VOID","reason":"REPLACED"}
                """), JSON.readTree(JSON.writeValueAsString(replaced)));
    }

    @Test
    void aTrackedFixtureCanAppearBeforeThereIsAReview() {
        var hold = new ReviewViews.Hold("301", "Home", "Away", 2, "MISSING_SCORE", Step.WAIT_HOUR,
                null, null, null, null, null, null);
        var json = JSON.valueToTree(hold);
        assertEquals("Home", json.get("homeTeamName").asString());
        assertEquals("Away", json.get("awayTeamName").asString());
        for (var field : List.of("reviewId", "reviewKind", "evidenceVersion")) {
            assertTrue(json.get(field).isNull());
        }
    }

    @Test
    void allThreeMatchMutationsRequireTheOperatorsExistingWriterTransaction() throws Exception {
        assertEquals(Isolation.READ_COMMITTED, OperationsService.class.getAnnotation(Transactional.class).isolation());
        for (var method : List.of(MatchService.class.getMethod("applyIdentityDecision", ReviewCommand.class, IdentityAction.class),
                MatchService.class.getMethod("scheduleResultRecheck", ReviewCommand.class),
                MatchService.class.getMethod("refundHeldRound", ReviewCommand.class))) {
            assertEquals(Propagation.MANDATORY, method.getAnnotation(Transactional.class).propagation());
        }
    }
}
