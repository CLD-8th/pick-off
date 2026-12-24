package io.pickoff.app.operations.service;

import io.pickoff.app.common.db.RetryOnWriterLock;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.web.PageResponse;
import io.pickoff.app.match.ManualFixtureCommand;
import io.pickoff.app.match.ReviewCommand;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.dto.FixtureDetail;
import io.pickoff.app.match.dto.ManualFixtureRequests;
import io.pickoff.app.match.dto.ManualFixtureViews;
import io.pickoff.app.match.service.MatchService;
import io.pickoff.app.operations.dto.BigMatchReservationRequest;
import io.pickoff.app.operations.dto.BigMatchReservationView;
import io.pickoff.app.operations.dto.HoldCommandRequest;
import io.pickoff.app.operations.dto.IdentityDecisionRequest;
import io.pickoff.app.operations.dto.ReviewViews;
import io.pickoff.app.operations.repository.BigMatchReservationRepository;
import io.pickoff.app.operations.repository.OperatorAccessRepository;
import io.pickoff.app.operations.repository.ReviewQueryRepository;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@RetryOnWriterLock
@Service
@Transactional(isolation = Isolation.READ_COMMITTED)
public class OperationsService {
    private static final BigInteger MAX_ID = new BigInteger("18446744073709551615");

    private final OperatorAccessRepository operators;
    private final ReviewQueryRepository reviews;
    private final MatchService matches;
    private final BigMatchReservationRepository bigMatchReservations;

    public OperationsService(OperatorAccessRepository operators, ReviewQueryRepository reviews, MatchService matches,
                             BigMatchReservationRepository bigMatchReservations) {
        this.operators = operators;
        this.reviews = reviews;
        this.matches = matches;
        this.bigMatchReservations = bigMatchReservations;
    }

    public MatchService.ManualRegistration registerManualFixture(MemberId operator, ManualFixtureRequests.Registration request) {
        operators.requireOperatorForUpdate(operator);
        return matches.registerManualFixture(new ManualFixtureCommand(operator, request.commandId()), request);
    }

    public ManualFixtureViews.State getManualFixture(MemberId operator, FixtureId fixtureId) {
        operators.requireOperatorForShare(operator);
        return matches.getManualFixture(fixtureId);
    }

    public ManualFixtureViews.Receipt publishManualOdds(MemberId operator, FixtureId fixtureId, ManualFixtureRequests.Odds request) {
        operators.requireOperatorForUpdate(operator);
        return matches.publishManualOdds(fixtureId, new ManualFixtureCommand(operator, request.commandId()), request);
    }

    public ManualFixtureViews.Receipt changeManualSchedule(MemberId operator, FixtureId fixtureId, ManualFixtureRequests.Schedule request) {
        operators.requireOperatorForUpdate(operator);
        return matches.changeManualSchedule(fixtureId, new ManualFixtureCommand(operator, request.commandId()), request);
    }

    public ManualFixtureViews.Receipt recordManualResult(MemberId operator, FixtureId fixtureId, ManualFixtureRequests.Result request) {
        operators.requireOperatorForUpdate(operator);
        return matches.recordManualResult(fixtureId, new ManualFixtureCommand(operator, request.commandId()), request);
    }

    public BigMatchReservationRepository.Accepted reserveBigMatch(MemberId operator, FixtureId fixtureId, BigMatchReservationRequest request) {
        operators.requireOperatorForShare(operator);
        return bigMatchReservations.record(operator, fixtureId, request.startsAt(), request.endsAt());
    }

    public PageResponse<BigMatchReservationView> listBigMatches(MemberId operator, boolean ended, @Nullable String cursor, int limit) {
        operators.requireOperatorForShare(operator);
        var rows = bigMatchReservations.list(ended, cursor == null ? null : reservationPosition(cursor, ended), limit + 1);
        if (rows.size() <= limit) return new PageResponse<>(rows, null);
        var page = rows.subList(0, limit);
        var last = page.getLast();
        var position = LocalDateTime.ofInstant(last.startsAt(), ZoneOffset.UTC);
        return new PageResponse<>(page, encodeCursor(ended + "/" + position + "/" + last.fixtureId()));
    }

    private static BigMatchReservationRepository.Position reservationPosition(String cursor, boolean ended) {
        if (cursor.length() > 80) throw invalidCursor();
        try {
            String key = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.US_ASCII);
            String[] parts = key.split("/", -1);
            if (parts.length != 3 || !Boolean.toString(ended).equals(parts[0]) || !cursor.equals(encodeCursor(key))
                    || !parts[2].matches("[1-9][0-9]{0,19}")) throw invalidCursor();
            var start = LocalDateTime.parse(parts[1]);
            var id = new BigInteger(parts[2]);
            if (start.getYear() < 1000 || start.getYear() > 9999 || start.getNano() % 1000 != 0
                    || id.compareTo(MAX_ID) > 0) throw invalidCursor();
            return new BigMatchReservationRepository.Position(start, id);
        } catch (IllegalArgumentException | DateTimeException malformed) {
            throw invalidCursor();
        }
    }

    public PageResponse<ReviewViews.Hold> listHolds(MemberId operator, @Nullable String cursor, int limit) {
        operators.requireOperatorForShare(operator);
        var holds = reviews.findHolds(cursor == null ? null : decodeCursor(cursor), limit + 1);
        if (holds.size() <= limit) return new PageResponse<>(holds, null);

        var page = holds.subList(0, limit);
        var last = page.getLast();
        return new PageResponse<>(page, encodeCursor(last.fixtureId() + ":" + last.roundNo()));
    }

    public ReviewViews.HoldDetail getHold(MemberId operator, BigInteger reviewId) {
        operators.requireOperatorForShare(operator);
        return reviews.findHold(reviewId).orElseThrow(OperationsService::reviewNotFound);
    }

    public ReviewViews.IdentityReview getIdentityReview(MemberId operator, BigInteger reviewId) {
        operators.requireOperatorForShare(operator);
        return reviews.findIdentityReview(reviewId).orElseThrow(OperationsService::reviewNotFound);
    }

    public ReviewViews.IdentityReceipt decideIdentity(MemberId operator, BigInteger reviewId, IdentityDecisionRequest request) {
        operators.requireOperatorForShare(operator);
        var receipt = matches.applyIdentityDecision(new ReviewCommand(reviewId, operator, request.expectedVersion(), request.reason()),
                request.action());
        var decision = receipt.decision();
        return new ReviewViews.IdentityReceipt(receipt.reviewId().toString(), receipt.round().fixtureId().value().toString(),
                receipt.action(), receipt.evidenceVersion(),
                receipt.splitFixtureId() == null ? null : receipt.splitFixtureId().value().toString(),
                receipt.nextStep(), decision == null ? null : FixtureDetail.Decision.VOID,
                decision == null ? null : decision.reason());
    }

    public ReviewViews.RecheckReceipt requestRecheck(MemberId operator, BigInteger reviewId, HoldCommandRequest request) {
        operators.requireOperatorForShare(operator);
        var reserved = matches.scheduleResultRecheck(new ReviewCommand(reviewId, operator, request.expectedVersion(), request.reason()));
        return new ReviewViews.RecheckReceipt(reserved.reviewId().toString(), reserved.round().fixtureId().value().toString(),
                reserved.state(), reserved.evidenceVersion(), reserved.scheduledAt());
    }

    public ReviewViews.RefundReceipt refundHold(MemberId operator, BigInteger reviewId, HoldCommandRequest request) {
        operators.requireOperatorForShare(operator);
        var receipt = matches.refundHeldRound(new ReviewCommand(reviewId, operator, request.expectedVersion(), request.reason()));
        return new ReviewViews.RefundReceipt(receipt.reviewId().toString(), receipt.round().fixtureId().value().toString(),
                receipt.round().roundNo(), FixtureDetail.Decision.VOID, receipt.decision().reason(), receipt.decision().decidedAt());
    }

    private static String encodeCursor(String key) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(key.getBytes(StandardCharsets.US_ASCII));
    }

    private static RoundKey decodeCursor(String cursor) {
        // 부호 없는 BIGINT, 구분자, 부호 없는 INT를 인코딩하면 최대 42자다.
        if (cursor.length() > 42) throw invalidCursor();
        String key;
        try {
            key = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.US_ASCII);
        } catch (IllegalArgumentException malformed) {
            throw invalidCursor();
        }
        if (!key.matches("[1-9][0-9]{0,19}:[1-9][0-9]{0,9}") || !cursor.equals(encodeCursor(key))) {
            throw invalidCursor();
        }
        int separator = key.indexOf(':');
        var fixtureId = new BigInteger(key.substring(0, separator));
        long roundNo = Long.parseLong(key.substring(separator + 1));
        if (fixtureId.compareTo(MAX_ID) > 0 || roundNo > 4_294_967_295L) throw invalidCursor();
        return new RoundKey(new FixtureId(fixtureId), roundNo);
    }

    private static ResponseStatusException invalidCursor() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
    }

    private static ResponseStatusException reviewNotFound() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND, "REVIEW_NOT_FOUND");
    }
}
