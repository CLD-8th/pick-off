package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.pickoff.app.common.web.PageResponse;
import io.pickoff.app.identity.dto.CurrentMemberView;
import io.pickoff.app.identity.dto.MemberProfile;
import io.pickoff.app.identity.dto.NicknamePatchRequest;
import io.pickoff.app.match.MarketPrices;
import io.pickoff.app.match.MarketPrices.Side;
import io.pickoff.app.match.MarketState;
import io.pickoff.app.match.RoundSnapshot.Display;
import io.pickoff.app.match.RoundState;
import io.pickoff.app.match.dto.FixtureDetail;
import io.pickoff.app.match.dto.FixturePreview;
import io.pickoff.app.prediction.PredictionStatus;
import io.pickoff.app.prediction.SettlementOutcome;
import io.pickoff.app.prediction.dto.PlaceCommand;
import io.pickoff.app.prediction.dto.PlacePredictionRequest;
import io.pickoff.app.prediction.dto.PlaceResult;
import io.pickoff.app.prediction.dto.PredictionReceipt;
import io.pickoff.app.prediction.dto.PredictionReceipt.SettlementStage;
import io.pickoff.app.prediction.dto.PredictionReceiptDetail;
import io.pickoff.app.prediction.dto.PublicPredictionView;
import jakarta.validation.Validation;
import jakarta.validation.ValidatorFactory;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.json.JsonMapper;

class MemberAndPredictionTypesTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ValidatorFactory VALIDATION = Validation.buildDefaultValidatorFactory();
    private static final Instant PLACED_AT = Instant.parse("2026-11-27T09:59:59.200000Z");
    private static final Instant DECIDED_AT = Instant.parse("2026-11-27T12:00:15Z");
    private static final String ID = "18446744073709551615";

    @AfterAll
    static void closeValidator() {
        VALIDATION.close();
    }

    @Test
    void nicknameInputCanRepresentMissingExplicitNullAndAString() {
        assertEquals(NicknamePatchRequest.Reader.class, NicknamePatchRequest.class.getAnnotation(JsonDeserialize.class).using());
        var absent = new NicknamePatchRequest(JSON.readTree("{}").path("nickname"));
        var reset = new NicknamePatchRequest(JSON.readTree("{\"nickname\":null}").path("nickname"));
        var set = new NicknamePatchRequest(JSON.readTree("{\"nickname\":\"풋볼팬\"}").path("nickname"));
        assertTrue(absent.nickname().isMissingNode());
        assertTrue(reset.nickname().isNull());
        assertEquals("풋볼팬", set.nickname().asString());
    }

    @Test
    void rawPredictionInputPreservesRoundPresenceAndTheJsonKindOfTheStake() {
        assertEquals(PlacePredictionRequest.Reader.class, PlacePredictionRequest.class.getAnnotation(JsonDeserialize.class).using());
        var missingRound = input("{\"side\":\"HOME\",\"stakePoints\":101}");
        var nullRound = input("{\"roundNo\":null,\"side\":\"HOME\",\"stakePoints\":\"101\"}");
        var integerRound = input("{\"roundNo\":2,\"side\":\"DRAW\",\"stakePoints\":101.5}");
        assertTrue(missingRound.roundNo().isMissingNode());
        assertTrue(nullRound.roundNo().isNull());
        assertTrue(integerRound.roundNo().isIntegralNumber());
        assertTrue(missingRound.stakePoints().isIntegralNumber());
        assertTrue(nullRound.stakePoints().isString());
        assertTrue(integerRound.stakePoints().isFloatingPointNumber());
        assertEquals("DRAW", integerRound.side().asString());
        var largeStake = new BigInteger("90071992547409931234");
        var raw = input("{\"side\":\"HOME\",\"stakePoints\":" + largeStake + "}");
        assertEquals(largeStake, raw.stakePoints().bigIntegerValue());
        assertEquals(largeStake, json(new PublicPredictionView("팬", Side.HOME, largeStake))
                .required("stakePoints").bigIntegerValue());
    }

    private static PlacePredictionRequest input(String source) {
        var tree = JSON.readTree(source);
        return new PlacePredictionRequest(tree.path("roundNo"), tree.path("side"), tree.path("stakePoints"));
    }

    @Test
    void commandRequiresAValidRoundSelectionAndPositiveStake() {
        var validator = VALIDATION.getValidator();
        assertTrue(validator.validate(new PlaceCommand(1, Side.HOME, BigInteger.ONE)).isEmpty());
        assertTrue(validator.validate(new PlaceCommand(4_294_967_295L, Side.AWAY, BigInteger.valueOf(1000))).isEmpty());
        assertTrue(validator.validate(new PlaceCommand(1, Side.HOME, BigInteger.valueOf(1001))).isEmpty());
        for (var invalid : List.of(new PlaceCommand(0, Side.HOME, BigInteger.ONE),
                new PlaceCommand(4_294_967_296L, Side.HOME, BigInteger.ONE), new PlaceCommand(1, null, BigInteger.ONE),
                new PlaceCommand(1, Side.HOME, BigInteger.ZERO), new PlaceCommand(1, Side.HOME, null))) {
            assertFalse(validator.validate(invalid).isEmpty(), invalid::toString);
        }
    }

    @Test
    void onlyTheCurrentMemberResponseCarriesTheSessionCsrfToken() {
        var current = new CurrentMemberView(ID, "풋볼팬", "test-csrf", true);
        assertEquals(JSON.readTree("""
                {"memberId":"18446744073709551615","nickname":"풋볼팬","csrfToken":"test-csrf","isOperator":true}
                """), json(current));
        assertFalse(current.toString().contains("test-csrf"));
        assertEquals(JSON.readTree("""
                {"memberId":"18446744073709551615","nickname":"풋볼팬"}
                """), json(new MemberProfile(ID, "풋볼팬")));
    }

    @Test
    void publicPageContainsNicknameSelectionAndIntegerStake() {
        var page = new PageResponse<>(List.of(new PublicPredictionView("팬-42", Side.DRAW, BigInteger.valueOf(101))), "page2");
        assertEquals(JSON.readTree("""
                {"items":[{"nickname":"팬-42","side":"DRAW","stakePoints":101}],"nextCursor":"page2"}
                """), json(page));
    }

    @Test
    void aReplayCanIdentifyTheOriginalReceiptAndShowItsCurrentZeroPayout() {
        var open = new PredictionReceipt(ID, "301", "홈 팀", "원정 팀", 1, SettlementStage.AWAITING_MATCH, null, null, null,
                Side.HOME, BigInteger.valueOf(101), PredictionStatus.OPEN, null, null, null, PLACED_AT, null);
        var result = new PredictionReceipt.RoundResult(PredictionReceipt.Decision.FINAL, RoundState.Reason.NORMAL,
                Side.AWAY, 0, 1, DECIDED_AT);
        var lost = new PredictionReceipt(ID, "301", "홈 팀", "원정 팀", 1, SettlementStage.SETTLED, null, null, null,
                Side.HOME, BigInteger.valueOf(101), PredictionStatus.LOST, "2.550000", result, "0", PLACED_AT, DECIDED_AT.plusSeconds(1));
        var created = new PlaceResult(PlaceResult.Kind.CREATED, open);
        var replay = new PlaceResult(PlaceResult.Kind.REPLAYED, lost);
        assertEquals(created.receipt().predictionId(), replay.receipt().predictionId());
        assertEquals(created.receipt().placedAt(), replay.receipt().placedAt());
        var pending = json(open);
        assertTrue(pending.get("settledPoints").isNull());
        assertTrue(pending.get("result").isNull());
        assertTrue(pending.get("appliedOdds").isNull());
        assertTrue(pending.get("settledAt").isNull());
        var paid = json(lost);
        assertEquals(JSON.readTree("\"0\""), paid.get("settledPoints"));
        assertEquals(JSON.readTree("\"2.550000\""), paid.get("appliedOdds"));
        assertEquals(JSON.readTree("0"), paid.get("result").get("scoreHome"));
        assertEquals(PLACED_AT, Instant.parse(paid.get("placedAt").asString()));
        assertEquals(JSON.readTree("\"18446744073709551615\""), paid.get("predictionId"));
    }

    @Test
    void anOldRoundsRefundHasItsOwnReasonAndNoWinnerOrScore() {
        var result = new PredictionReceipt.RoundResult(PredictionReceipt.Decision.VOID,
                RoundState.Reason.POSTPONED_OVER_24H, null, null, null, DECIDED_AT);
        var receipt = new PredictionReceipt(ID, "301", "홈 팀", "원정 팀", 1, SettlementStage.SETTLED, null, null, null,
                Side.HOME, BigInteger.valueOf(101), PredictionStatus.VOID, "2.550000", result, "101", PLACED_AT, DECIDED_AT);
        var refunded = json(receipt);
        assertEquals("VOID", refunded.get("result").get("decision").asString());
        assertEquals("POSTPONED_OVER_24H", refunded.get("result").get("reason").asString());
        assertEquals(JSON.readTree("\"101\""), refunded.get("settledPoints"));
        for (var field : List.of("winner", "scoreHome", "scoreAway")) {
            assertTrue(refunded.get("result").get(field).isNull());
        }
    }

    @Test
    void receiptDetailKeepsTheRefundedRoundsPricesAndSectionTimesAfterAnotherRoundOpens() {
        var receipt = new PredictionReceipt(ID, "301", "홈 팀", "원정 팀", 1, SettlementStage.SETTLED, null, null, null, Side.HOME, BigInteger.valueOf(101),
                PredictionStatus.VOID, "2.550000", new PredictionReceipt.RoundResult(PredictionReceipt.Decision.VOID,
                RoundState.Reason.POSTPONED_OVER_24H, null, null, null, DECIDED_AT), "101", PLACED_AT, DECIDED_AT);
        var quoted = PLACED_AT.minusSeconds(2500);
        var checked = PLACED_AT.minusSeconds(1800);
        var closesAt = Instant.parse("2026-11-27T10:00:00Z");
        var previous = new FixtureDetail.Market(1, MarketState.CLOSED, MarketPrices.Availability.SUSPENDED,
                closesAt, closesAt, MarketPrices.Basis.REGULATION,
                Map.of(Side.HOME, "2.550000", Side.DRAW, "3.200000", Side.AWAY, "2.800000"), "bet365", quoted, checked);
        var preview = new FixturePreview(new FixturePreview.Section<>(Display.UNAVAILABLE, null, null),
                new FixturePreview.Section<>(Display.AVAILABLE, checked, new FixturePreview.HeadToHead(List.of())),
                new FixturePreview.Section<>(Display.UNAVAILABLE, checked.plusSeconds(3), null));
        var detail = json(new PredictionReceiptDetail(receipt, new PredictionReceiptDetail.SealedRound(previous, preview)));
        json(receipt).properties().forEach(field -> assertEquals(field.getValue(), detail.required(field.getKey())));
        assertFalse(detail.has("receipt"));
        assertEquals(json(previous), detail.at("/sealedRound/market"));
        assertEquals(json(preview), detail.at("/sealedRound/preview"));
        assertTrue(detail.at("/sealedRound/preview/standings").required("checkedAt").isNull());
        assertTrue(detail.at("/sealedRound/preview/h2h/data/matches").isArray());
        assertEquals(checked.plusSeconds(3).toString(), detail.at("/sealedRound/preview/lineups/checkedAt").asString());

        var laterMarket = new FixtureDetail.Market(2, MarketState.CLOSED, MarketPrices.Availability.OPEN,
                DECIDED_AT.plusSeconds(86401), DECIDED_AT.plusSeconds(86401), MarketPrices.Basis.REGULATION,
                Map.of(Side.HOME, "3.100000", Side.DRAW, "2.950000", Side.AWAY, "2.500000"), "bet365", null, DECIDED_AT);
        var laterPreview = new FixturePreview(preview.standings(), preview.h2h(),
                new FixturePreview.Section<>(Display.CONFIRMED, DECIDED_AT,
                        new FixturePreview.Lineups(new FixturePreview.Lineup("4-4-2", List.of()), new FixturePreview.Lineup(null, List.of()))));
        var wrongRound = new PredictionReceiptDetail.SealedRound(laterMarket, laterPreview);
        assertThrows(IllegalArgumentException.class, () -> new PredictionReceiptDetail(receipt, wrongRound));
        var currentOpen = new FixtureDetail.Market(2, MarketState.OPEN, MarketPrices.Availability.OPEN,
                laterMarket.closesAt(), null, laterMarket.basis(), laterMarket.odds(), "bet365", null, DECIDED_AT);
        assertThrows(IllegalArgumentException.class, () -> new PredictionReceiptDetail.SealedRound(currentOpen, laterPreview));
    }

    @Test
    void anOpenReceiptsDetailHasAnExplicitNullSnapshotAndTheLightweightReceiptHasNoSnapshot() {
        var receipt = new PredictionReceipt(ID, "301", "홈 팀", "원정 팀", 2, SettlementStage.AWAITING_MATCH, null, null, null, Side.HOME, BigInteger.valueOf(101),
                PredictionStatus.OPEN, null, null, null, PLACED_AT, null);
        assertTrue(json(new PredictionReceiptDetail(receipt, null)).required("sealedRound").isNull());
        assertFalse(json(receipt).has("sealedRound"));
    }

    @Test
    void anUnresolvedHoldCanExposeItsDeadlineBeforeAnyPayout() {
        var due = DECIDED_AT.plusSeconds(86_400);
        var receipt = new PredictionReceipt(ID, "301", "홈 팀", "원정 팀", 1, SettlementStage.ON_HOLD, "MISSING_SCORE",
                null, due, Side.HOME, BigInteger.valueOf(101), PredictionStatus.OPEN, "2.550000", null, null, PLACED_AT, null);
        var held = json(receipt);
        assertEquals("ON_HOLD", held.get("settlementStage").asString());
        assertEquals("MISSING_SCORE", held.get("holdReason").asString());
        assertEquals(due.toString(), held.get("refundEligibleAt").asString());
        assertTrue(held.get("nextCheckAt").isNull());
        assertTrue(held.get("settledPoints").isNull());
        var pending = new SettlementOutcome(SettlementOutcome.Disposition.NOT_READY, PredictionStatus.OPEN, null);
        var lost = new SettlementOutcome(SettlementOutcome.Disposition.ALREADY_SETTLED, PredictionStatus.LOST, BigInteger.ZERO);
        assertNull(pending.settledPoints());
        assertEquals(BigInteger.ZERO, lost.settledPoints());
    }

    private static JsonNode json(Object value) {
        return JSON.readTree(JSON.writeValueAsString(value));
    }
}
