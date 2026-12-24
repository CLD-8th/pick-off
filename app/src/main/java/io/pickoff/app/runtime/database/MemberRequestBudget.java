package io.pickoff.app.runtime.database;

import io.pickoff.app.common.db.DatabaseBusyException;
import java.time.Duration;

/** 회원 보안 체인 진입부터 같은 단조 시계로 연결 대기·SQL·커밋·재시도의 남은 시간을 계산한다. */
public final class MemberRequestBudget implements AutoCloseable {
    private static final ThreadLocal<Long> deadline = new ThreadLocal<>();
    private final Long previous;
    private final long end;

    private MemberRequestBudget(Duration duration, boolean afterCommit) {
        previous = deadline.get();
        long requestedEnd = System.nanoTime() + duration.toNanos();
        end = previous == null || afterCommit ? requestedEnd : Math.min(previous, requestedEnd);
        deadline.set(end);
    }

    public static MemberRequestBudget open() {
        return open(Duration.ofSeconds(3));
    }

    static MemberRequestBudget open(Duration duration) {
        return new MemberRequestBudget(duration, false);
    }

    /** 이미 커밋된 예약의 반영 확인에는 별도 기한을 적용하고, 닫을 때 원래 요청 기한을 복원한다. */
    public static MemberRequestBudget openAfterCommit(Duration duration) {
        return new MemberRequestBudget(duration, true);
    }

    public long nanosLeft() {
        return Math.max(0L, end - System.nanoTime());
    }

    static boolean active() {
        return deadline.get() != null;
    }

    static long remainingNanos() {
        Long end = deadline.get();
        if (end == null) return Long.MAX_VALUE;
        long left = end - System.nanoTime();
        if (left <= 0) throw new DatabaseBusyException();
        return left;
    }

    @Override
    public void close() {
        if (previous == null) {
            deadline.remove();
        } else {
            deadline.set(previous);
        }
    }
}
