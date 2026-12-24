package io.pickoff.app.prediction.repository;

import io.pickoff.app.match.MarketPrices.Availability;
import io.pickoff.app.match.MarketPrices.Basis;
import io.pickoff.app.match.MarketPrices.Side;
import io.pickoff.app.match.MarketState;
import io.pickoff.app.match.RoundSnapshot.Display;
import io.pickoff.app.match.RoundState;
import io.pickoff.app.match.dto.FixtureDetail;
import io.pickoff.app.match.dto.FixturePreview;
import io.pickoff.app.prediction.PredictionStatus;
import io.pickoff.app.prediction.dto.PredictionReceipt;
import io.pickoff.app.prediction.dto.PredictionReceipt.Decision;
import io.pickoff.app.prediction.dto.PredictionReceipt.RoundResult;
import io.pickoff.app.prediction.dto.PredictionReceipt.SettlementStage;
import io.pickoff.app.prediction.dto.PredictionReceiptDetail;
import io.pickoff.app.prediction.dto.PredictionReceiptDetail.SealedRound;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoField;
import java.time.temporal.ChronoUnit;
import java.util.EnumMap;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class PredictionReceiptRows {
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();
    private static final Duration REFUND_DELAY = Duration.ofHours(24);

    private PredictionReceiptRows() {}

    static PredictionReceipt receipt(ResultSet row, int index) throws SQLException {
        var status = PredictionStatus.valueOf(row.getString("status"));
        var result = result(row);
        var progress = progress(row, status, result);
        var settled = row.getBigDecimal("settled_points");
        return new PredictionReceipt(row.getString("prediction_id"), row.getString("fixture_id"),
                row.getString("home_team_name"), row.getString("away_team_name"), row.getLong("round_no"),
                progress.stage(), progress.holdReason(), progress.nextCheckAt(), progress.refundEligibleAt(),
                Side.valueOf(row.getString("picked_side")), row.getBigDecimal("stake_points").toBigIntegerExact(),
                status, row.getString("applied_odds"), result, settled == null ? null : settled.toBigIntegerExact().toString(),
                Objects.requireNonNull(instant(row, "placed_at_utc")), instant(row, "settled_at_utc"));
    }

    static PredictionReceiptDetail detail(ResultSet row, int index) throws SQLException {
        var receipt = receipt(row, index);
        var snapshot = row.getString("snapshot");
        var sealed = snapshot == null ? null : sealedRound(receipt.roundNo(), JSON.readTree(snapshot),
                Objects.requireNonNull(instant(row, "closed_at_utc")));
        return new PredictionReceiptDetail(receipt, sealed);
    }

    private static @Nullable RoundResult result(ResultSet row) throws SQLException {
        String stored = row.getString("reason");
        if (stored == null) return null;
        var reason = RoundState.Reason.valueOf(stored);
        var decidedAt = Objects.requireNonNull(instant(row, "decided_at_utc"));
        if (reason != RoundState.Reason.NORMAL) {
            return new RoundResult(Decision.VOID, reason, null, null, null, decidedAt);
        }
        String winner = row.getString("winner");
        if (winner == null) {
            throw new IllegalStateException("정상 판정에 경기의 FINAL 결과가 없습니다");
        }
        return new RoundResult(Decision.FINAL, reason, Side.valueOf(winner), row.getObject("score_home", Integer.class),
                row.getObject("score_away", Integer.class), decidedAt);
    }

    private static Progress progress(ResultSet row, PredictionStatus status, @Nullable RoundResult result) throws SQLException {
        if (status != PredictionStatus.OPEN) return new Progress(SettlementStage.SETTLED, null, null, null);
        if (result != null) return new Progress(SettlementStage.PAYOUT_PENDING, null, null, null);

        String phase = row.getString("phase");
        String detailReason = row.getString("detail_reason");
        String reviewKind = row.getString("review_kind");
        Instant nextCheckAt = instant(row, "next_detail_at_utc");
        if ("IDENTITY".equals(reviewKind) || row.getBoolean("identity_recheck_pending")) {
            return new Progress(SettlementStage.ON_HOLD, "IDENTITY", nextCheckAt, null);
        }
        Instant resultHold = instant(row, "result_hold_since_utc");
        boolean started = instant(row, "started_observed_at_utc") != null;
        boolean unscheduled = "POSTPONED".equals(phase) && !started && instant(row, "starts_at_utc") == null
                && instant(row, "postponed_since_utc") != null;
        boolean hasCandidate = row.getBoolean("has_candidate");
        boolean awaitingConfirmation = hasCandidate && "AWAITING_CONFIRMATION".equals(detailReason)
                && reviewKind == null && !unscheduled;
        if (awaitingConfirmation) return new Progress(SettlementStage.VERIFYING_RESULT, null, nextCheckAt, null);

        if (unscheduled || resultHold != null || reviewKind != null) {
            boolean resultRefundAllowed = "STATPAL".equals(row.getString("origin"))
                    || ("FINISHED".equals(phase) && started && "MANUAL_RESULT_UNVERIFIED".equals(detailReason));
            Instant resultRefund = resultHold != null && resultRefundAllowed ? resultHold.plus(REFUND_DELAY) : null;
            Instant baseKickoff = instant(row, "base_starts_at_utc");
            // The postponement rule is strictly later than T0 + 24 hours on the microsecond writer clock.
            Instant postponedRefund = unscheduled && baseKickoff != null
                    ? baseKickoff.plus(REFUND_DELAY).plus(1, ChronoUnit.MICROS) : null;
            Instant eligibleAt = resultRefund == null || postponedRefund != null && postponedRefund.isBefore(resultRefund)
                    ? postponedRefund : resultRefund;
            String holdReason = unscheduled ? phase : detailReason;
            return new Progress(SettlementStage.ON_HOLD, holdReason, nextCheckAt, eligibleAt);
        }

        if (hasCandidate || "FINISHED".equals(phase)) {
            return new Progress(SettlementStage.VERIFYING_RESULT, null, nextCheckAt, null);
        }
        return new Progress(SettlementStage.AWAITING_MATCH, null, null, null);
    }

    private static SealedRound sealedRound(long roundNo, JsonNode snapshot, Instant closedAt) {
        var odds = new EnumMap<Side, String>(Side.class);
        for (Side side : Side.values()) {
            var value = snapshot.path("odds").path(side.name());
            if (value.isString() || value.isNumber()) odds.put(side, value.asString());
        }
        var market = new FixtureDetail.Market(roundNo, MarketState.CLOSED,
                Availability.valueOf(snapshot.path("availability").asString("WAITING")),
                snapshotTime(snapshot.path("closesAt")), closedAt,
                Basis.valueOf(snapshot.path("basis").asString("REGULATION")), odds, text(snapshot.path("bookmaker")),
                snapshotTime(snapshot.path("quotedAt")), snapshotTime(snapshot.path("quoteCheckedAt")));
        var sections = snapshot.path("sections");
        return new SealedRound(market, new FixturePreview(
                section(sections.path("STANDINGS"), FixturePreview.Standings.class),
                section(sections.path("H2H"), FixturePreview.HeadToHead.class),
                section(sections.path("LINEUPS"), FixturePreview.Lineups.class)));
    }

    private static <T> FixturePreview.Section<T> section(JsonNode section, Class<T> type) {
        if (section.isMissingNode() || section.isNull()) {
            return new FixturePreview.Section<>(Display.UNAVAILABLE, null, null);
        }
        var state = Display.valueOf(section.required("state").asString());
        var data = section.path("data");
        return new FixturePreview.Section<>(state, snapshotTime(section.path("checkedAt")),
                data.isMissingNode() || data.isNull() ? null : JSON.treeToValue(data, type));
    }

    private static @Nullable String text(JsonNode node) {
        return node.isString() ? node.asString() : null;
    }

    private static @Nullable Instant snapshotTime(JsonNode node) {
        var value = text(node);
        if (value == null) return null;
        var time = DateTimeFormatter.ISO_DATE_TIME.parse(value.replace(' ', 'T'));
        return time.isSupported(ChronoField.INSTANT_SECONDS)
                ? Instant.from(time)
                : LocalDateTime.from(time).toInstant(ZoneOffset.UTC);
    }

    private static @Nullable Instant instant(ResultSet row, String field) throws SQLException {
        var value = row.getObject(field, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private record Progress(SettlementStage stage, @Nullable String holdReason, @Nullable Instant nextCheckAt,
                            @Nullable Instant refundEligibleAt) {}
}
