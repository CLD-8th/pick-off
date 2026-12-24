package io.pickoff.app.points.service;

import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.id.PredictionId;
import io.pickoff.app.common.web.PageResponse;
import io.pickoff.app.points.EntryKind;
import io.pickoff.app.points.WalletBalance;
import io.pickoff.app.points.dto.LedgerEntryView;
import io.pickoff.app.points.dto.ReplenishmentView;
import io.pickoff.app.points.dto.ReplenishmentView.State;
import io.pickoff.app.points.dto.WalletView;
import io.pickoff.app.points.repository.WalletRepository;
import io.pickoff.app.points.repository.WalletRepository.LedgerCursor;
import io.pickoff.app.points.repository.WalletRepository.ReplenishmentSnapshot;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class WalletService {
    private static final BigInteger SIGNUP_POINTS = BigInteger.valueOf(1_000);
    private static final BigInteger REPLENISHMENT_POINTS = BigInteger.valueOf(50);
    private static final BigInteger REPLENISHMENT_LIMIT = BigInteger.TEN;
    private static final Duration REPLENISHMENT_INTERVAL = Duration.ofHours(24);
    private static final Base64.Encoder CURSOR_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Pattern ENTRY_ID = Pattern.compile("[1-9][0-9]{0,19}");
    private static final Instant FIRST_LEDGER_TIME = Instant.parse("1000-01-01T00:00:00Z");
    private static final Instant LAST_LEDGER_TIME = Instant.parse("9999-12-31T23:59:59.999999Z");

    private final WalletRepository wallets;
    private final boolean replenishmentEnabled;

    public WalletService(WalletRepository wallets,
                         @Value("${pickoff.points.replenishment-enabled:false}") boolean replenishmentEnabled) {
        this.wallets = wallets;
        this.replenishmentEnabled = replenishmentEnabled;
    }

    public WalletView getWallet(MemberId memberId) {
        var wallet = wallets.findWallet(memberId).orElseThrow(() -> new IllegalStateException("회원 지갑이 없습니다"));
        return new WalletView(wallet.balance().toString(), wallet.updatedAt());
    }

    public ReplenishmentView getReplenishment(MemberId memberId) {
        return replenishmentView(replenishmentSnapshot(memberId));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ReplenishmentView claimReplenishment(MemberId memberId) {
        if (!replenishmentEnabled) {
            return getReplenishment(memberId);
        }

        // 예측 접수·정산과 같은 지갑 행을 잠근 뒤 미정산 투입액과 지급 이력을 읽는다.
        lockWallet(memberId);
        var snapshot = replenishmentSnapshot(memberId);
        var current = replenishmentView(snapshot);
        if (current.state() != State.ELIGIBLE) {
            return current;
        }

        wallets.credit(memberId, REPLENISHMENT_POINTS);
        wallets.appendEntry(memberId, null, EntryKind.REPLENISHMENT, REPLENISHMENT_POINTS, snapshot.checkedAt());
        return new ReplenishmentView(State.GRANTED, snapshot.balance().add(REPLENISHMENT_POINTS).toString(),
                current.unsettledPoints(), snapshot.checkedAt().plus(REPLENISHMENT_INTERVAL));
    }

    private ReplenishmentSnapshot replenishmentSnapshot(MemberId memberId) {
        return wallets.findReplenishment(memberId).orElseThrow(() -> new IllegalStateException("회원 지갑이 없습니다"));
    }

    private ReplenishmentView replenishmentView(ReplenishmentSnapshot snapshot) {
        var lastGrant = snapshot.lastGrant();
        var next = lastGrant == null ? null : lastGrant.plus(REPLENISHMENT_INTERVAL);
        var cooldownUntil = next != null && snapshot.checkedAt().isBefore(next) ? next : null;
        var state = State.ELIGIBLE;
        if (!replenishmentEnabled) {
            state = State.DISABLED;
        } else if (cooldownUntil != null) {
            state = State.COOLDOWN;
        } else if (snapshot.balance().add(snapshot.unsettledPoints()).compareTo(REPLENISHMENT_LIMIT) > 0) {
            state = State.ABOVE_LIMIT;
        }
        return new ReplenishmentView(state, snapshot.balance().toString(), snapshot.unsettledPoints().toString(), cooldownUntil);
    }

    public PageResponse<LedgerEntryView> listLedger(MemberId memberId, @Nullable String cursor, int limit) {
        if (limit < 1 || limit > 100) {
            throw invalidRequest();
        }
        LedgerCursor after = null;
        if (cursor != null) {
            after = decodeCursor(memberId, cursor);
            if (!wallets.hasEntry(memberId, after)) {
                throw invalidRequest();
            }
        }
        List<LedgerEntryView> entries = wallets.findEntries(memberId, after, limit + 1);
        if (entries.size() <= limit) {
            return new PageResponse<>(entries, null);
        }
        List<LedgerEntryView> page = List.copyOf(entries.subList(0, limit));
        return new PageResponse<>(page, encodeCursor(memberId, page.getLast()));
    }

    private static String encodeCursor(MemberId memberId, LedgerEntryView last) {
        String value = "1|" + memberId.value() + "|" + last.createdAt() + "|" + last.entryId();
        return CURSOR_ENCODER.encodeToString(value.getBytes(StandardCharsets.US_ASCII));
    }

    private static LedgerCursor decodeCursor(MemberId memberId, String cursor) {
        if (cursor.isEmpty() || cursor.length() > 128) {
            throw invalidRequest();
        }
        try {
            byte[] data = Base64.getUrlDecoder().decode(cursor);
            String[] fields = new String(data, StandardCharsets.US_ASCII).split("\\|", -1);
            if (!cursor.equals(CURSOR_ENCODER.encodeToString(data)) || fields.length != 4 || !"1".equals(fields[0])
                    || !memberId.value().toString().equals(fields[1]) || !ENTRY_ID.matcher(fields[3]).matches()) {
                throw invalidRequest();
            }
            Instant time = Instant.parse(fields[2]);
            BigInteger entryId = new BigInteger(fields[3]);
            if (!fields[2].equals(time.toString()) || time.isBefore(FIRST_LEDGER_TIME) || time.isAfter(LAST_LEDGER_TIME)
                    || time.getNano() % 1_000 != 0 || entryId.bitLength() > 64) {
                throw invalidRequest();
            }
            return new LedgerCursor(time, entryId);
        } catch (IllegalArgumentException | DateTimeParseException malformed) {
            throw invalidRequest();
        }
    }

    private static ResponseStatusException invalidRequest() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public WalletBalance openWallet(MemberId memberId) {
        wallets.insertWallet(memberId, SIGNUP_POINTS);
        wallets.appendEntry(memberId, null, EntryKind.SIGNUP, SIGNUP_POINTS);
        return wallets.findWallet(memberId).orElseThrow(() -> new IllegalStateException("가입 지갑이 없습니다"));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public WalletBalance lockWallet(MemberId memberId) {
        return wallets.lockForUpdate(memberId).orElseThrow(() -> new IllegalStateException("회원 지갑이 없습니다"));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public DebitOutcome debitStake(@NotNull @Valid Stake stake) {
        if (!wallets.debitIfSufficient(stake.memberId(), stake.points())) {
            return DebitOutcome.INSUFFICIENT_POINTS;
        }
        wallets.appendEntry(stake.memberId(), stake.predictionId(), EntryKind.STAKE, stake.points().negate());
        return DebitOutcome.POSTED;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void creditReturn(@NotNull @Valid ReturnPosting posting) {
        wallets.credit(posting.memberId(), posting.points());
        wallets.appendEntry(posting.memberId(), posting.predictionId(), EntryKind.RETURN, posting.points());
    }

    public record Stake(@NotNull @Valid MemberId memberId, @NotNull @Valid PredictionId predictionId,
                        @NotNull @Positive BigInteger points) {}
    public record ReturnPosting(@NotNull @Valid MemberId memberId, @NotNull @Valid PredictionId predictionId,
                                @NotNull @Positive BigInteger points) {}
    public enum DebitOutcome { POSTED, INSUFFICIENT_POINTS }
}
