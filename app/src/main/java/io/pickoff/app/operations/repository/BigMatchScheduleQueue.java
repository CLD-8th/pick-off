package io.pickoff.app.operations.repository;

import io.pickoff.app.common.db.DatabaseRole;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
@DatabaseRole(DatabaseRole.Kind.WORKER)
@Transactional(isolation = Isolation.READ_COMMITTED)
public class BigMatchScheduleQueue {
    private final JdbcClient jdbc;

    public BigMatchScheduleQueue(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public enum Boundary { START, END }
    public enum Operation { PUT, DELETE }
    public record Publication(BigInteger fixture, long revision, Instant start, Instant end, String token) {}
    public record Task(BigInteger fixture, long revision, Boundary boundary, Operation operation,
                       Instant start, Instant end, String token) {
        public String name() {
            return "pickoff-f" + fixture + "-r" + revision + (boundary == Boundary.START ? "-start" : "-end");
        }
    }

    public Optional<Task> claim() {
        String token = UUID.randomUUID().toString();
        var next = jdbc.sql("""
                SELECT fixture_id,revision,boundary,operation,starts_at_utc,ends_at_utc
                FROM big_match_schedule_tasks AS task FORCE INDEX (ix_big_match_pending)
                WHERE pending=TRUE AND available_at_utc<=UTC_TIMESTAMP(6)
                AND EXISTS (SELECT 1 FROM big_match_reservations AS reservation
                            WHERE reservation.fixture_id=task.fixture_id AND reservation.published_at_utc IS NOT NULL
                              AND (task.operation='DELETE' OR task.revision=reservation.revision))
                ORDER BY available_at_utc,fixture_id,revision,boundary LIMIT 1 FOR UPDATE SKIP LOCKED
                """).query((row, n) -> new Task(row.getBigDecimal(1).toBigIntegerExact(), row.getLong(2),
                        Boundary.valueOf(row.getString(3)), Operation.valueOf(row.getString(4)),
                        row.getObject(5, LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        row.getObject(6, LocalDateTime.class).toInstant(ZoneOffset.UTC), token)).optional();
        next.ifPresent(t -> jdbc.sql("""
                UPDATE big_match_schedule_tasks SET claim_token=?,available_at_utc=UTC_TIMESTAMP(6)+INTERVAL 60 SECOND
                WHERE fixture_id=? AND revision=? AND boundary=?
                """).params(token, t.fixture, t.revision, t.boundary.name()).update());
        return next;
    }

    public Optional<Publication> claimPublication() {
        var token = UUID.randomUUID().toString();
        var next = jdbc.sql("""
                SELECT fixture_id,revision,starts_at_utc,ends_at_utc FROM big_match_reservations
                WHERE published_at_utc IS NULL AND publication_available_at_utc<=UTC_TIMESTAMP(6)
                ORDER BY publication_available_at_utc,fixture_id LIMIT 1 FOR UPDATE SKIP LOCKED
                """).query((row, n) -> new Publication(row.getBigDecimal(1).toBigIntegerExact(), row.getLong(2),
                        row.getObject(3, LocalDateTime.class).toInstant(ZoneOffset.UTC),
                        row.getObject(4, LocalDateTime.class).toInstant(ZoneOffset.UTC), token)).optional();
        next.ifPresent(p -> jdbc.sql("""
                UPDATE big_match_reservations SET publication_claim_token=?,
                    publication_available_at_utc=UTC_TIMESTAMP(6)+INTERVAL 60 SECOND
                WHERE fixture_id=? AND revision=?
                """).params(token, p.fixture, p.revision).update());
        return next;
    }

    public boolean finishPublication(Publication publication, boolean delivered) {
        var updated = jdbc.sql("""
                UPDATE big_match_reservations
                SET published_at_utc=IF(?,UTC_TIMESTAMP(6),NULL),publication_claim_token=NULL,
                    publication_available_at_utc=UTC_TIMESTAMP(6)+INTERVAL 15 SECOND
                WHERE fixture_id=? AND revision=? AND published_at_utc IS NULL AND publication_claim_token=?
                """).params(delivered, publication.fixture, publication.revision, publication.token).update();
        if (updated == 0 || !delivered) return updated == 1;

        // 이전 PUT의 임대를 보존한다. 이미 전송 중인 일정도 같은 이름으로 재시도해 삭제한다.
        jdbc.sql("""
                UPDATE big_match_schedule_tasks SET operation='DELETE',pending=TRUE,
                    available_at_utc=IF(claim_token IS NULL,UTC_TIMESTAMP(6),available_at_utc)
                WHERE fixture_id=? AND revision<? AND operation='PUT'
                """).params(publication.fixture, publication.revision).update();
        var start = LocalDateTime.ofInstant(publication.start, ZoneOffset.UTC);
        var end = LocalDateTime.ofInstant(publication.end, ZoneOffset.UTC);
        jdbc.sql("""
                INSERT INTO big_match_schedule_tasks(fixture_id,revision,boundary,operation,starts_at_utc,ends_at_utc,available_at_utc)
                VALUES (?,?,'START','PUT',?,?,UTC_TIMESTAMP(6)), (?,?,'END','PUT',?,?,UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE pending=big_match_schedule_tasks.pending
                """).params(publication.fixture, publication.revision, start, end,
                        publication.fixture, publication.revision, start, end).update();
        return true;
    }

    @DatabaseRole(DatabaseRole.Kind.MEMBER)
    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public boolean isPublished(String fixtureId, long revision) {
        return jdbc.sql("""
                SELECT 1 FROM big_match_reservations WHERE fixture_id=?
                AND (revision>? OR (revision=? AND published_at_utc IS NOT NULL))
                """).params(new BigInteger(fixtureId), revision, revision).query(Integer.class).optional().isPresent();
    }

    /** 재시도 때는 15초 뒤에 재선점한다. 다른 임대나 개정 교체 뒤 도착한 확인은 0행이다. */
    public boolean finish(Task task, boolean delivered) {
        return jdbc.sql("""
                UPDATE big_match_schedule_tasks SET pending=?,claim_token=NULL,available_at_utc=UTC_TIMESTAMP(6)+INTERVAL 15 SECOND
                WHERE fixture_id=? AND revision=? AND boundary=? AND operation=? AND pending AND claim_token=?
                """).params(!delivered, task.fixture, task.revision, task.boundary.name(), task.operation.name(), task.token).update() == 1;
    }
}
