package io.pickoff.app.operations.service;

import io.pickoff.app.operations.dto.BigMatchReservationReceipt;
import io.pickoff.app.operations.repository.BigMatchReservationRepository.Accepted;
import io.pickoff.app.operations.repository.BigMatchScheduleQueue;
import io.pickoff.app.runtime.database.MemberRequestBudget;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.web.server.ResponseStatusException;

@Service
public class BigMatchPublicationWaiter {
    private final BigMatchScheduleQueue queue;
    private final Duration wait;

    public BigMatchPublicationWaiter(BigMatchScheduleQueue queue,
                                     @Value("${pickoff.big-match.publication-wait:4s}") Duration wait) {
        this.queue = queue;
        this.wait = wait;
    }

    /** 예약 커밋이 끝난 뒤 호출한다. 확인 사이에 JDBC 거래를 유지하지 않는다. */
    public BigMatchReservationReceipt await(Accepted accepted) {
        var receipt = accepted.receipt();
        if (accepted.published()) return receipt;

        if (!wait.isPositive()) {
            // 대기를 끈 경우에도 현재 반영 기록은 한 번 확인한다.
            if (queue.isPublished(receipt.fixtureId(), accepted.revision())) return receipt;
        } else {
            try (var budget = MemberRequestBudget.openAfterCommit(wait)) {
                while (budget.nanosLeft() > 0) {
                    try {
                        if (queue.isPublished(receipt.fixtureId(), accepted.revision())) return receipt;
                    } catch (DataAccessException | TransactionException failure) {
                        if (budget.nanosLeft() > 0) throw failure;
                        break;
                    }
                    Thread.sleep(Duration.ofNanos(Math.min(budget.nanosLeft(), Duration.ofMillis(100).toNanos())));
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "BIG_MATCH_PUBLICATION_PENDING");
    }
}
