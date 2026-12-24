package io.pickoff.app.match.repository;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.match.ManualFixtureCommand;
import io.pickoff.app.match.ObservedFixture.Phase;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.dto.ManualFixtureRequests.EntityRef;
import io.pickoff.app.match.dto.ManualFixtureRequests.Registration;
import io.pickoff.app.match.dto.ManualFixtureViews.Receipt;
import io.pickoff.app.match.dto.ManualFixtureViews.State;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 운영자 권한을 확인한 writer 거래에서 수동 경기와 명령 영수증을 읽고 쓴다. */
@Repository
public class ManualFixtureRepository {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final JdbcClient jdbc;

    public ManualFixtureRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<State> findState(FixtureId fixtureId) {
        return jdbc.sql("""
                SELECT f.fixture_id,f.league_id,f.home_team_id,f.away_team_id,f.phase,f.manual_revision,
                       f.starts_at_utc,m.round_no,m.closes_at_utc
                FROM fixtures f JOIN fixture_markets m USING(fixture_id)
                WHERE f.fixture_id=? AND f.origin='MANUAL'
                """).param(fixtureId.value())
                .query((row, index) -> new State(row.getString("fixture_id"), row.getString("league_id"),
                        row.getString("home_team_id"), row.getString("away_team_id"), row.getLong("round_no"),
                        row.getLong("manual_revision"), Phase.valueOf(row.getString("phase")),
                        TrackingRepository.instant(row, "starts_at_utc"), TrackingRepository.instant(row, "closes_at_utc")))
                .optional();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public State lockCurrentState(FixtureId fixtureId) {
        var state = findState(fixtureId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "FIXTURE_NOT_FOUND"));
        if (!TrackingRepository.lockRound(jdbc, new RoundKey(fixtureId, state.roundNo()))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "MANUAL_FIXTURE_CHANGED");
        }
        return findState(fixtureId).orElseThrow();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Optional<StoredCommand> findCommand(ManualFixtureCommand key) {
        // 운영 API가 권한 확인에 사용한 회원 PK 배타 잠금을 같은 거래에서 보유한다.
        return jdbc.sql("""
                SELECT canonical_request,receipt FROM manual_fixture_commands
                WHERE operator_member_id=? AND command_id=UUID_TO_BIN(?)
                """).params(key.operator().value(), key.commandId().toString())
                .query((row, index) -> new StoredCommand(JSON.readTree(row.getString("canonical_request")),
                        JSON.readValue(row.getString("receipt"), Receipt.class)))
                .optional();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void lockRegistrationNames(Registration request) {
        if (request.league().newName() == null && request.home().newName() == null && request.away().newName() == null) return;
        jdbc.sql("SELECT sport_code FROM manual_fixture_registry WHERE sport_code='soccer' FOR UPDATE")
                .query(String.class).single();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public State insertFixture(Registration request, Instant writerNow) {
        var league = league(request.league());
        var home = team(request.home(), writerNow);
        var away = team(request.away(), writerNow);
        if (home.equals(away)) throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_CONTENT, "INVALID_MANUAL_FIXTURE");

        var kickoff = request.startsAt();
        var utcNow = TrackingRepository.utc(writerNow);
        var kickoffUtc = TrackingRepository.utc(kickoff);
        var id = insert(jdbc.sql("""
                INSERT INTO fixtures(league_id,sport_code,season_key,home_team_id,away_team_id,starts_at_utc,
                    phase,schedule_obs_utc,origin,manual_revision)
                VALUES(?,'soccer',?,?,?,?,'SCHEDULED',?,'MANUAL',1)
                """).params(league, request.seasonKey(), home, away, kickoffUtc, utcNow));
        jdbc.sql("""
                INSERT INTO prediction_rounds(fixture_id,round_no,base_starts_at_utc,opens_at_utc,created_at_utc)
                VALUES(?,1,?,?,?)
                """).params(id, kickoffUtc, TrackingRepository.utc(kickoff.minus(Duration.ofHours(24))), utcNow).update();
        jdbc.sql("""
                INSERT INTO fixture_markets(fixture_id,round_no,selection_rule,result_basis,closes_at_utc)
                VALUES(?,1,'THREE_WAY','REGULATION',?)
                """).params(id, TrackingRepository.utc(kickoff.minus(Duration.ofMinutes(5)))).update();
        jdbc.sql("INSERT INTO fixture_tracking(fixture_id) VALUES(?)").param(id).update();
        return findState(new FixtureId(id)).orElseThrow();
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public boolean advanceRevision(FixtureId fixtureId, long expectedRevision) {
        return jdbc.sql("""
                UPDATE fixtures SET manual_revision=manual_revision+1
                WHERE fixture_id=? AND origin='MANUAL' AND manual_revision=? AND manual_revision<4294967295
                """).params(fixtureId.value(), expectedRevision).update() == 1;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void saveCommand(ManualFixtureCommand key, StoredCommand command) {
        var receipt = command.receipt();
        jdbc.sql("""
                INSERT INTO manual_fixture_commands(operator_member_id,command_id,fixture_id,action,canonical_request,receipt,recorded_at_utc)
                VALUES(?,UUID_TO_BIN(?),?,?,CAST(? AS JSON),CAST(? AS JSON),?)
                """).params(key.operator().value(), key.commandId().toString(), new BigInteger(receipt.state().fixtureId()),
                receipt.action().name(), JSON.writeValueAsString(command.canonicalRequest()), JSON.writeValueAsString(receipt),
                TrackingRepository.utc(receipt.recordedAt())).update();
    }

    private BigInteger league(EntityRef ref) {
        if (ref.existingId() != null) {
            return jdbc.sql("SELECT league_id FROM leagues WHERE league_id=? AND sport_code='soccer'")
                    .param(new BigInteger(ref.existingId())).query(BigInteger.class).optional()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "LEAGUE_NOT_FOUND"));
        }
        if (jdbc.sql("SELECT 1 FROM leagues WHERE sport_code='soccer' AND name=? LIMIT 1").param(ref.newName())
                .query(Integer.class).optional().isPresent()) throw entityConflict();
        return insert(jdbc.sql("""
                INSERT INTO leagues(sport_code,name,selection_rule,result_basis,origin)
                VALUES('soccer',?,'THREE_WAY','REGULATION','MANUAL')
                """).param(ref.newName()));
    }

    private BigInteger team(EntityRef ref, Instant writerNow) {
        if (ref.existingId() != null) {
            return jdbc.sql("SELECT team_id FROM teams WHERE team_id=? AND sport_code='soccer'")
                    .param(new BigInteger(ref.existingId())).query(BigInteger.class).optional()
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "TEAM_NOT_FOUND"));
        }
        if (jdbc.sql("SELECT 1 FROM teams WHERE sport_code='soccer' AND name=? LIMIT 1").param(ref.newName())
                .query(Integer.class).optional().isPresent()) throw entityConflict();
        return insert(jdbc.sql("""
                INSERT INTO teams(sport_code,name,observed_at_utc,origin) VALUES('soccer',?,?,'MANUAL')
                """).params(ref.newName(), TrackingRepository.utc(writerNow)));
    }

    private static BigInteger insert(JdbcClient.StatementSpec statement) {
        var generated = new GeneratedKeyHolder();
        statement.update(generated);
        return new BigInteger(Objects.requireNonNull(generated.getKey()).toString());
    }

    private static ResponseStatusException entityConflict() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "MANUAL_ENTITY_CONFLICT");
    }

    public record StoredCommand(JsonNode canonicalRequest, Receipt receipt) {}
}
