package io.pickoff.app.operations.repository;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.operations.dto.BigMatchReservationReceipt;
import io.pickoff.app.operations.dto.BigMatchReservationView;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Repository
public class BigMatchReservationRepository {
    private final JdbcClient jdbc;
    private final boolean enabled;

    public BigMatchReservationRepository(JdbcClient jdbc, @Value("${pickoff.big-match.enabled:false}") boolean enabled,
                                         @Value("${pickoff.serve.site}") String site) {
        this.jdbc = jdbc;
        this.enabled = enabled && "eks".equals(site);
    }

    private record Reservation(long revision, LocalDateTime start, LocalDateTime end, boolean published) {}
    public record Accepted(BigMatchReservationReceipt receipt, long revision, boolean published) {}

    public record Position(LocalDateTime startsAt, BigInteger fixtureId) {}

    public List<BigMatchReservationView> list(boolean ended, @Nullable Position after, int limit) {
        String comparison = ended ? "<" : ">";
        String order = ended ? " DESC" : " ASC";
        var statement = jdbc.sql("""
                SELECT r.fixture_id,l.name AS league_name,h.name AS home_name,a.name AS away_name,
                       r.starts_at_utc,r.ends_at_utc,r.published_at_utc,
                       CASE WHEN r.ends_at_utc <= UTC_TIMESTAMP(6) THEN 'ENDED'
                            WHEN r.starts_at_utc <= UTC_TIMESTAMP(6) THEN 'ACTIVE' ELSE 'UPCOMING' END AS window_state
                FROM big_match_reservations r JOIN fixtures f USING(fixture_id) JOIN leagues l USING(league_id)
                LEFT JOIN teams h ON h.team_id=f.home_team_id LEFT JOIN teams a ON a.team_id=f.away_team_id
                WHERE r.ends_at_utc """ + (ended ? " <= " : " > ") + "UTC_TIMESTAMP(6)"
                + (after == null ? "" : " AND (r.starts_at_utc,r.fixture_id) " + comparison + " (:start,:id)")
                + " ORDER BY r.starts_at_utc" + order + ",r.fixture_id" + order + " LIMIT :limit")
                .param("limit", limit);
        if (after != null) statement = statement.param("start", after.startsAt()).param("id", after.fixtureId());
        return statement.query((row, i) -> {
            var published = row.getObject("published_at_utc", LocalDateTime.class);
            return new BigMatchReservationView(row.getBigDecimal("fixture_id").toPlainString(), row.getString("league_name"),
                    row.getString("home_name"), row.getString("away_name"),
                    row.getObject("starts_at_utc", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                    row.getObject("ends_at_utc", LocalDateTime.class).toInstant(ZoneOffset.UTC),
                    BigMatchReservationView.Window.valueOf(row.getString("window_state")),
                    published == null ? null : published.toInstant(ZoneOffset.UTC));
        }).list();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Accepted record(MemberId operator, FixtureId fixtureId, Instant startsAt, Instant endsAt) {
        if (!enabled) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "BIG_MATCH_SCHEDULER_UNAVAILABLE");
        var id = fixtureId.value();
        if (jdbc.sql("SELECT 1 FROM fixtures WHERE fixture_id=? FOR UPDATE").param(id).query(Integer.class).optional().isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "FIXTURE_NOT_FOUND");
        }
        var current = jdbc.sql("""
                SELECT revision,starts_at_utc,ends_at_utc,published_at_utc IS NOT NULL
                FROM big_match_reservations WHERE fixture_id=? FOR UPDATE
                """)
                .param(id).query((row, n) -> new Reservation(row.getLong(1), row.getObject(2, LocalDateTime.class),
                        row.getObject(3, LocalDateTime.class), row.getBoolean(4))).optional();
        var start = LocalDateTime.ofInstant(startsAt, ZoneOffset.UTC);
        var end = LocalDateTime.ofInstant(endsAt, ZoneOffset.UTC);
        var receipt = new BigMatchReservationReceipt(id.toString(), startsAt, endsAt);
        var same = current.filter(r -> r.start.equals(start) && r.end.equals(end));
        if (same.isPresent()) return new Accepted(receipt, same.get().revision, same.get().published);
        var now = jdbc.sql("SELECT UTC_TIMESTAMP(6)").query(LocalDateTime.class).single();
        if (!now.isBefore(start) || current.filter(r -> !now.isBefore(r.start)).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "BIG_MATCH_WINDOW_STARTED");
        }
        long revision = current.map(r -> Math.incrementExact(r.revision)).orElse(1L);
        if (current.filter(r -> !r.published).isPresent()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "BIG_MATCH_UPDATE_PENDING");
        }
        if (current.isEmpty()) {
            jdbc.sql("""
                    INSERT INTO big_match_reservations(fixture_id,revision,starts_at_utc,ends_at_utc,operator_member_id,publication_available_at_utc)
                    VALUES (?,?,?,?,?,UTC_TIMESTAMP(6))
                    """)
                    .params(id, revision, start, end, operator.value()).update();
        } else {
            jdbc.sql("""
                    UPDATE big_match_reservations SET revision=?,starts_at_utc=?,ends_at_utc=?,operator_member_id=?,
                        published_at_utc=NULL,publication_available_at_utc=UTC_TIMESTAMP(6),publication_claim_token=NULL
                    WHERE fixture_id=?
                    """).params(revision, start, end, operator.value(), id).update();
        }
        return new Accepted(receipt, revision, false);
    }
}
