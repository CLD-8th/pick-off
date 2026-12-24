package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.id.PredictionId;
import io.pickoff.app.common.web.ApiProblem;
import io.pickoff.app.common.web.PageResponse;
import io.pickoff.app.match.FixtureResult;
import io.pickoff.app.match.MarketPrices;
import io.pickoff.app.match.MarketState;
import io.pickoff.app.match.ObservedFixture.Phase;
import io.pickoff.app.match.ResultEvidence;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.RoundSnapshot;
import io.pickoff.app.match.RoundState;
import io.pickoff.app.match.dto.FixtureDetail;
import io.pickoff.app.match.dto.FixtureListQuery;
import io.pickoff.app.match.dto.FixturePreview;
import io.pickoff.app.match.service.MatchGate;
import io.pickoff.app.points.EntryKind;
import io.pickoff.app.points.dto.LedgerEntryView;
import io.pickoff.app.points.dto.WalletView;
import io.pickoff.app.points.service.WalletService.ReturnPosting;
import io.pickoff.app.points.service.WalletService.Stake;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class MatchAndWalletTypesTest {
    private static final String MAX_ID = "18446744073709551615";
    private static final Instant AT = Instant.parse("2026-11-27T09:00:00Z");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ValidatorFactory FACTORY = Validation.buildDefaultValidatorFactory();
    private static final Validator VALIDATOR = FACTORY.getValidator();

    @AfterAll
    static void closeValidatorFactory() {
        FACTORY.close();
    }

    @Test
    void publishedMarketKeepsDecimalStringsAndAnUnconfirmedResultKeepsNull() {
        var market = new FixtureDetail.Market(2, MarketState.CLOSED, MarketPrices.Availability.OPEN,
                AT, AT, MarketPrices.Basis.REGULATION, Map.of(MarketPrices.Side.HOME, "2.550000"),
                "bet365", null, AT);
        var standings = new FixturePreview.Section<FixturePreview.Standings>(RoundSnapshot.Display.UNAVAILABLE, null, null);
        var h2h = new FixturePreview.Section<>(RoundSnapshot.Display.AVAILABLE, AT, new FixturePreview.HeadToHead(List.of()));
        var lineups = new FixturePreview.Section<FixturePreview.Lineups>(RoundSnapshot.Display.UNAVAILABLE, AT, null);
        var detail = new FixtureDetail(MAX_ID, "5", "soccer", null, null, null, Phase.FINISHED, market,
                new FixturePreview(standings, h2h, lineups), new FixtureDetail.Score(0, 0, null, AT), null);

        var root = JSON.readTree(JSON.writeValueAsString(detail));
        assertEquals(JSON.readTree("\"" + MAX_ID + "\""), root.get("fixtureId"));
        assertTrue(root.get("result").isNull());
        assertTrue(root.get("startsAt").isNull());
        assertEquals(JSON.readTree("0"), root.get("score").get("homeGoals"));
        assertEquals(JSON.readTree("\"2.550000\""), root.get("market").get("odds").get("HOME"));
        assertEquals(JSON.readTree("2"), root.get("market").get("roundNo"));
        var preview = root.get("preview");
        assertTrue(preview.get("standings").get("checkedAt").isNull());
        assertEquals(AT.toString(), preview.get("lineups").get("checkedAt").asString());
        assertTrue(preview.get("lineups").get("data").isNull());
        assertEquals(JSON.readTree("[]"), preview.get("h2h").get("data").get("matches"));
    }

    @Test
    void walletAndSignupLedgerUseTheDocumentedWireFormat() {
        var wallet = new WalletView("0", AT);
        assertEquals(JSON.readTree("{\"balance\":\"0\",\"updatedAt\":\"2026-11-27T09:00:00Z\"}"),
                JSON.readTree(JSON.writeValueAsString(wallet)));

        var signup = new LedgerEntryView(MAX_ID, EntryKind.SIGNUP, "1000", null, AT);
        var page = new PageResponse<>(List.of(signup), null);
        assertEquals(JSON.readTree("""
                {"items":[{"entryId":"18446744073709551615","kind":"SIGNUP","deltaPoints":"1000",
                  "predictionId":null,"createdAt":"2026-11-27T09:00:00Z"}],"nextCursor":null}
                """), JSON.readTree(JSON.writeValueAsString(page)));
    }

    @Test
    void commonProblemPreservesTheStableCodeAndRequestId() {
        var problem = new ApiProblem(URI.create("about:blank"), "경기가 없습니다", 404, "NOT_FOUND", "req-42");
        assertEquals(JSON.readTree("""
                {"type":"about:blank","title":"경기가 없습니다","status":404,"code":"NOT_FOUND","requestId":"req-42"}
                """), JSON.readTree(JSON.writeValueAsString(problem)));
    }

    @Test
    void dateLeagueAndPageSizeHaveUsableBoundaries() {
        var day = LocalDate.of(2026, 11, 27);
        var max = new BigInteger(MAX_ID);
        assertTrue(VALIDATOR.validate(new FixtureListQuery(day, null, null, 1)).isEmpty());
        assertTrue(VALIDATOR.validate(new FixtureListQuery(day, max, null, 100)).isEmpty());
        assertFalse(VALIDATOR.validate(new FixtureListQuery(null, max, null, 20)).isEmpty());
        assertFalse(VALIDATOR.validate(new FixtureListQuery(day, max.add(BigInteger.ONE), null, 20)).isEmpty());
        assertFalse(VALIDATOR.validate(new FixtureListQuery(day, BigInteger.ZERO, null, 20)).isEmpty());
        assertFalse(VALIDATOR.validate(new FixtureListQuery(day, null, null, 0)).isEmpty());
        assertFalse(VALIDATOR.validate(new FixtureListQuery(day, null, null, 101)).isEmpty());
    }

    @Test
    void stakeAndReturnCommandsCarryBothOwnersAndValidateAmounts() {
        var member = new MemberId(BigInteger.ONE);
        var prediction = new PredictionId(BigInteger.TEN);
        assertTrue(VALIDATOR.validate(new Stake(member, prediction, BigInteger.ONE)).isEmpty());
        assertTrue(VALIDATOR.validate(new Stake(member, prediction, BigInteger.valueOf(1000))).isEmpty());
        assertFalse(VALIDATOR.validate(new Stake(member, prediction, BigInteger.ZERO)).isEmpty());
        assertTrue(VALIDATOR.validate(new Stake(member, prediction, BigInteger.valueOf(1001))).isEmpty());
        assertTrue(VALIDATOR.validate(new Stake(member, prediction, new BigInteger("9223372036854775808"))).isEmpty());
        assertTrue(VALIDATOR.validate(new ReturnPosting(member, prediction, BigInteger.valueOf(257))).isEmpty());
        assertFalse(VALIDATOR.validate(new ReturnPosting(member, prediction, BigInteger.ZERO)).isEmpty());
        assertFalse(VALIDATOR.validate(new ReturnPosting(member, null, BigInteger.valueOf(101))).isEmpty());
    }

    @Test
    void aRoundCarriesItsOpenedWindowAcrossKickoffChanges() {
        var base = Instant.parse("2026-12-04T19:00:00Z");
        var opensAt = Instant.parse("2026-12-03T12:00:00Z");
        var key = new RoundKey(new FixtureId(BigInteger.TEN), 1);
        var round = new RoundState(key, base, opensAt, null, null, null, null, null);

        assertEquals(base, round.baseKickoffAt());
        assertEquals(opensAt, round.opensAt());
    }

    @Test
    void aRefundedRoundCanKeepItsFrozenPriceBesideALaterRegulationResult() {
        var key = new RoundKey(new FixtureId(BigInteger.valueOf(301)), 1);
        var quote = new MarketPrices.Quote(new BigDecimal("2.550000"), new BigDecimal("3.2"), new BigDecimal("2.8"),
                new MarketPrices.QuoteSource.StatPal("1849", "bet365", null), AT, AT);
        var prices = new MarketPrices(MarketPrices.SelectionRule.THREE_WAY, MarketPrices.Basis.REGULATION,
                MarketPrices.Availability.OPEN, quote, AT);
        var snapshot = new RoundSnapshot(key, AT, AT, prices, null, null, null);
        var refund = new RoundState.Decision(RoundState.Reason.POSTPONED_OVER_24H, AT);
        var round = new RoundState(key, AT, AT.minusSeconds(86400), null, snapshot, null, null, refund);
        var finalResult = new FixtureResult.Final(new ResultEvidence.Score(1, 1), MarketPrices.Side.DRAW, AT.plusSeconds(86400));
        var target = new MatchGate.SettlementRound(round, finalResult);

        assertEquals(RoundState.Reason.POSTPONED_OVER_24H, target.round().decision().reason());
        assertEquals(new BigDecimal("2.550000"), target.round().snapshot().prices().lastQuote().home());
        assertEquals(finalResult, target.fixtureResult());
        assertNull(target.round().candidate());
    }
}
