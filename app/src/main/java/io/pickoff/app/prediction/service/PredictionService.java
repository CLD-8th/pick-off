package io.pickoff.app.prediction.service;

import static io.pickoff.app.common.db.DatabaseRole.Kind.PUBLIC;

import io.pickoff.app.common.db.DatabaseRole;
import io.pickoff.app.common.db.RetryOnWriterLock;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.id.PredictionId;
import io.pickoff.app.common.web.PageResponse;
import io.pickoff.app.match.MarketPrices.SelectionRule;
import io.pickoff.app.match.MarketPrices.Side;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.service.MatchGate;
import io.pickoff.app.match.service.MatchGate.NewAdmission;
import io.pickoff.app.points.service.WalletService;
import io.pickoff.app.points.service.WalletService.Stake;
import io.pickoff.app.prediction.dto.PlaceCommand;
import io.pickoff.app.prediction.dto.PlaceResult;
import io.pickoff.app.prediction.dto.PredictionReceipt;
import io.pickoff.app.prediction.dto.PredictionReceiptDetail;
import io.pickoff.app.prediction.dto.PublicPredictionView;
import io.pickoff.app.prediction.repository.PredictionRepository;
import io.pickoff.app.prediction.repository.PredictionRepository.PublicRow;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PredictionService {
    private final MatchGate gate;
    private final WalletService wallets;
    private final PredictionRepository predictions;

    public PredictionService(MatchGate gate, WalletService wallets, PredictionRepository predictions) {
        this.gate = gate;
        this.wallets = wallets;
        this.predictions = predictions;
    }

    @RetryOnWriterLock
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PlaceResult place(MemberId memberId, FixtureId fixtureId, @NotNull @Valid PlaceCommand command) {
        var round = new RoundKey(fixtureId, command.roundNo());
        var locked = gate.lockRequestedRound(round)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "FIXTURE_NOT_FOUND"));
        var wallet = wallets.lockWallet(memberId);
        var prior = predictions.findExistingReceipt(memberId, round);
        if (prior.isPresent()) {
            var receipt = prior.get();
            if (receipt.side() != command.side() || !receipt.stakePoints().equals(command.stakePoints())) {
                throw conflict("PREDICTION_CONFLICT");
            }
            return new PlaceResult(PlaceResult.Kind.REPLAYED, receipt);
        }

        var checked = switch (gate.checkNewPrediction(locked)) {
            case NewAdmission.RoundChanged ignored -> throw conflict("ROUND_CHANGED");
            case NewAdmission.Current current -> current;
        };
        switch (checked.state()) {
            case CLOSED -> throw conflict("MARKET_CLOSED");
            case ON_HOLD -> throw conflict("FIXTURE_ON_HOLD");
            case WAITING -> throw conflict("MARKET_NOT_OPEN");
            case SUSPENDED -> throw conflict("MARKET_SUSPENDED");
            case OPEN -> { }
        }
        var rule = locked.currentMarket().prices().rule();
        if (rule == SelectionRule.TWO_WAY && command.side() == Side.DRAW) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "INVALID_SIDE");
        }
        var stake = command.stakePoints();
        if (stake.signum() <= 0) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "INVALID_STAKE");
        }
        if (wallet.balance().compareTo(stake) < 0) throw conflict("INSUFFICIENT_POINTS");

        var prediction = predictions.insertOpen(memberId, round, rule, command.side(), stake, checked.checkedAt());
        var debit = wallets.debitStake(new Stake(memberId, prediction, stake));
        return switch (debit) {
            case POSTED -> new PlaceResult(PlaceResult.Kind.CREATED, predictions.findReceipt(memberId, prediction)
                    .orElseThrow(() -> new IllegalStateException("저장한 예측 영수증을 읽을 수 없습니다")));
            case INSUFFICIENT_POINTS -> throw conflict("INSUFFICIENT_POINTS");
        };
    }

    @DatabaseRole(PUBLIC)
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PageResponse<PublicPredictionView> listPublic(FixtureId fixtureId, @Nullable Long roundNo,
                                                        @Nullable String cursor, int limit) {
        var position = cursor == null ? null : PredictionCursors.readPublic(cursor);
        Long selectedRound = roundNo;
        if (position != null) {
            if (!position.round().fixtureId().equals(fixtureId)
                    || roundNo != null && position.round().roundNo() != roundNo) {
                throw PredictionCursors.invalidCursor();
            }
            selectedRound = position.round().roundNo();
        }
        var publication = predictions.findPublication(fixtureId, selectedRound)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "FIXTURE_NOT_FOUND"));
        if (!publication.visible()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "PREDICTIONS_PRIVATE");
        }
        if (!publication.roundExists()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "ROUND_NOT_FOUND");
        }
        var rows = predictions.findPublicPage(publication.round(), position == null ? null : position.after(), limit + 1);
        String next = rows.size() > limit
                ? PredictionCursors.afterPublic(publication.round(), rows.get(limit - 1).predictionId()) : null;
        return new PageResponse<>(rows.stream().limit(limit).map(PublicRow::view).toList(), next);
    }

    public PageResponse<PredictionReceipt> listMine(MemberId memberId, @Nullable String cursor, int limit) {
        var position = cursor == null ? null : PredictionCursors.readMember(cursor, memberId);
        var rows = predictions.findMemberPage(memberId, position, limit + 1);
        if (rows.size() <= limit) return new PageResponse<>(rows, null);
        return new PageResponse<>(List.copyOf(rows.subList(0, limit)),
                PredictionCursors.afterMember(memberId, rows.get(limit - 1)));
    }

    public PredictionReceiptDetail getReceipt(MemberId memberId, PredictionId predictionId) {
        return predictions.findReceiptDetail(memberId, predictionId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "PREDICTION_NOT_FOUND"));
    }

    private static ResponseStatusException conflict(String code) {
        return new ResponseStatusException(HttpStatus.CONFLICT, code);
    }
}
