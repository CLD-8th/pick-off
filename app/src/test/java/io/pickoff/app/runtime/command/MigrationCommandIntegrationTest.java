package io.pickoff.app.runtime.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.dao.DataAccessException;
import org.springframework.util.FileSystemUtils;
import org.testcontainers.junit.jupiter.Testcontainers;

@Tag("mysql")
@Testcontainers
class MigrationCommandIntegrationTest extends MigrationDatabase {
    @Test
    void installsReleaseSchemaAndRerunsWithoutChangingAnyRow() throws Exception {
        runMigrationJar(releaseJar).succeeds();
        assertReleaseVersions();
        var snapshot = databaseSnapshot();
        assertEquals(22, jdbc.queryForList("SHOW TABLES").size()); // 업무 21개와 Flyway 이력
        assertEquals(22, snapshot.size());
        var foreignKeys = jdbc.queryForList("""
                SELECT CONCAT(table_name,'(',GROUP_CONCAT(column_name ORDER BY ordinal_position),')->',
                              referenced_table_name,'(',GROUP_CONCAT(referenced_column_name ORDER BY ordinal_position),')')
                FROM information_schema.key_column_usage
                WHERE table_schema=DATABASE() AND referenced_table_name IS NOT NULL
                GROUP BY table_name,constraint_name,referenced_table_name
                """, String.class);
        assertEquals(26, foreignKeys.size());
        assertEquals(Set.of(
                "big_match_reservations(fixture_id)->fixtures(fixture_id)",
                "big_match_reservations(operator_member_id)->members(member_id)",
                "big_match_schedule_tasks(fixture_id)->big_match_reservations(fixture_id)",
                "team_emblems(team_id)->teams(team_id)",
                "fixtures(league_id,sport_code)->leagues(league_id,sport_code)",
                "fixtures(home_team_id,sport_code)->teams(team_id,sport_code)",
                "fixtures(away_team_id,sport_code)->teams(team_id,sport_code)",
                "fixture_source_ids(fixture_id)->fixtures(fixture_id)",
                "fixture_markets(fixture_id)->fixtures(fixture_id)",
                "fixture_tracking(fixture_id)->fixtures(fixture_id)",
                "fixture_results(fixture_id)->fixtures(fixture_id)",
                "fixture_preview_sections(fixture_id)->fixture_markets(fixture_id)",
                "fixture_preview_tasks(fixture_id,round_no)->prediction_rounds(fixture_id,round_no)",
                "point_wallets(member_id)->members(member_id)",
                "predictions(member_id)->point_wallets(member_id)",
                "predictions(fixture_id,selection_rule)->fixture_markets(fixture_id,selection_rule)",
                "point_entries(member_id)->point_wallets(member_id)",
                "point_entries(prediction_id,member_id)->predictions(prediction_id,member_id)",
                "fixture_reviews(fixture_id)->fixtures(fixture_id)",
                "fixture_reviews(operator_member_id)->members(member_id)",
                "prediction_rounds(fixture_id)->fixtures(fixture_id)",
                "fixture_markets(fixture_id,round_no)->prediction_rounds(fixture_id,round_no)",
                "predictions(fixture_id,round_no)->prediction_rounds(fixture_id,round_no)",
                "fixture_reviews(fixture_id,round_no)->prediction_rounds(fixture_id,round_no)",
                "manual_fixture_commands(operator_member_id)->members(member_id)",
                "manual_fixture_commands(fixture_id)->fixtures(fixture_id)"), Set.copyOf(foreignKeys));

        var uniqueKeys = jdbc.queryForList("""
                SELECT CONCAT(table_name,'(',GROUP_CONCAT(column_name ORDER BY seq_in_index),')')
                FROM information_schema.statistics
                WHERE table_schema=DATABASE() AND non_unique=0 AND table_name<>'flyway_schema_history'
                GROUP BY table_name,index_name
                """, String.class);
        assertEquals(Set.of("leagues(league_id)", "leagues(sport_code,src_league_id)", "leagues(league_id,sport_code)",
                "teams(team_id)", "teams(sport_code,src_team_id)", "teams(team_id,sport_code)", "team_emblems(team_id)", "fixtures(fixture_id)",
                "fixture_source_ids(fixture_id,id_kind,source_value)", "fixture_markets(fixture_id)",
                "fixture_markets(fixture_id,selection_rule)", "fixture_preview_sections(fixture_id,section_kind)",
                "fixture_preview_tasks(task_id)", "fixture_preview_tasks(fixture_id,round_no,kickoff_at_utc,edition,preview_stage,item)",
                "fixture_tracking(fixture_id)", "fixture_results(fixture_id)", "members(member_id)",
                "members(oidc_issuer,oidc_subject)", "members(google_subject)", "point_wallets(member_id)",
                "predictions(prediction_id)", "predictions(prediction_id,member_id)", "predictions(member_id,fixture_id,round_no)",
                "point_entries(entry_id)", "point_entries(signup_member_id)", "point_entries(prediction_id,entry_kind)",
                "prediction_rounds(fixture_id,round_no)", "fixture_reviews(review_id)", "fixture_reviews(open_fixture_id)",
                "app_write_probe(site)", "manual_fixture_registry(sport_code)",
                "big_match_reservations(fixture_id)", "big_match_schedule_tasks(fixture_id,revision,boundary)",
                "manual_fixture_commands(operator_member_id,command_id)"), Set.copyOf(uniqueKeys));
        runMigrationJar(releaseJar).succeeds();
        assertEquals(snapshot, databaseSnapshot());
    }

    @Test
    void upgradesV16AndPreservesLedgerRowsAndChecksums() throws Exception {
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("filesystem:" + unpackReleaseSql())
                .target("16").load().migrate();
        jdbc.update("""
                INSERT INTO members (member_id,oidc_issuer,oidc_subject,created_at_utc)
                VALUES (401,'test-issuer','test-member',UTC_TIMESTAMP(6))
                """);
        jdbc.update("INSERT INTO point_wallets VALUES (401,1000,UTC_TIMESTAMP(6))");
        jdbc.update("""
                INSERT INTO point_entries (member_id,entry_kind,delta_points,created_at_utc)
                VALUES (401,'SIGNUP',1000,UTC_TIMESTAMP(6))
                """);
        var history = jdbc.queryForList(HISTORY);
        var ledger = storedRows("SELECT * FROM point_entries ORDER BY entry_id");
        migrate();
        assertReleaseVersions();
        assertEquals(history, jdbc.queryForList(HISTORY).subList(0, history.size()));
        assertEquals(ledger, storedRows("SELECT * FROM point_entries ORDER BY entry_id"));
        String grant = """
                INSERT INTO point_entries (member_id,entry_kind,delta_points,created_at_utc)
                VALUES (401,'REPLENISHMENT',?,UTC_TIMESTAMP(6))
                """;
        assertThrows(DataAccessException.class, () -> jdbc.update(grant, 51));
        assertEquals(1, jdbc.update(grant, 50));
    }

    @Test
    void upgradesV12WithoutChangingPriorHistoryAndRequiresTheReservationTable() throws Exception {
        installThrough(12);
        var prior = jdbc.queryForList(HISTORY);
        migrate();
        assertReleaseVersions();
        assertEquals(prior, jdbc.queryForList(HISTORY).subList(0, 12));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM fixture_preview_tasks", Integer.class));
        var installed = databaseSnapshot();
        migrate();
        assertEquals(installed, databaseSnapshot());
        jdbc.execute("ALTER TABLE fixture_preview_tasks RENAME COLUMN request_id TO removed_request_id");
        migrationFailsWith("V13");
    }

    @Test
    void upgradesV11AndPreservesPreviouslyAppliedChecksums() throws Exception {
        installThrough(11);
        var prior = jdbc.queryForList(HISTORY);
        migrate();
        assertReleaseVersions();
        assertEquals(prior, jdbc.queryForList(HISTORY).subList(0, 11));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM big_match_reservations", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM big_match_schedule_tasks", Integer.class));
        jdbc.execute("RENAME TABLE big_match_schedule_tasks TO missing_schedule_tasks");
        migrationFailsWith("V12 빅매치 예약 또는 전송 컬럼 누락");
    }

    @Test
    void rejectsChangedAppliedSqlAndPreservesOriginalHistory() throws Exception {
        migrate();
        var snapshot = databaseSnapshot();
        Path copy = jarCopy();
        try (var archive = FileSystems.newFileSystem(copy)) {
            Files.writeString(archive.getPath(MIGRATIONS, "V2__google_subject.sql"), "SELECT 1;");
        }
        runMigrationJar(copy).failsWith("checksum mismatch");
        assertEquals(snapshot, databaseSnapshot());
    }

    @Test
    void stopsAtFailedSqlAndDoesNotRepairItOnRetry() throws Exception {
        Path copy = jarCopy();
        try (var archive = FileSystems.newFileSystem(copy)) {
            Files.writeString(archive.getPath(MIGRATIONS, "V2__google_subject.sql"), "SELECT * FROM missing_fixture_table;");
        }
        runMigrationJar(copy).failsWith("missing_fixture_table");
        var history = jdbc.queryForList(HISTORY);
        assertAppliedVersions(1);
        assertEquals(List.of("2"), jdbc.queryForList("SELECT version FROM flyway_schema_history WHERE NOT success", String.class));
        runMigrationJar(copy).failsWith("failed migration");
        assertEquals(history, jdbc.queryForList(HISTORY));
    }

    @Test
    void refusesToBaselineAnUntrackedSchema() throws Exception {
        jdbc.execute("CREATE TABLE existing_data (id INT PRIMARY KEY)");
        jdbc.update("INSERT INTO existing_data VALUES (7)");
        migrationFailsWith("non-empty schema");
        assertEquals(List.of("existing_data"), jdbc.queryForList("SHOW TABLES", String.class));
        assertEquals(7, jdbc.queryForObject("SELECT id FROM existing_data", Integer.class));
    }

    @Test
    void missingDirectoryAndEmptyDirectoryBothFail() throws Exception {
        Path copy = jarCopy();
        try (var archive = FileSystems.newFileSystem(copy)) {
            FileSystemUtils.deleteRecursively(archive.getPath(MIGRATIONS));
        }
        runMigrationJar(copy).failsWith("db/migration");
        try (var archive = FileSystems.newFileSystem(copy)) {
            Files.createDirectories(archive.getPath(MIGRATIONS));
        }
        runMigrationJar(copy).failsWith("필수 이관 SQL(V1)");
        assertTrue(jdbc.queryForList("SHOW TABLES").isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"V12_1__big_match_routing_publication.sql,12.1", "V15__member_operator.sql,15",
            "V17__point_replenishment.sql,17", "V18__big_match_five_minute_window.sql,18", "V19__nhl_league.sql,19"})
    void missingRequiredSqlFailsBeforeAndAfterInstallation(String script, String version) throws Exception {
        Path copy = jarCopy();
        try (var archive = FileSystems.newFileSystem(copy)) {
            Files.delete(archive.getPath(MIGRATIONS, script));
        }
        String message = "필수 이관 SQL(V" + version + ")";
        runMigrationJar(copy).failsWith(message);
        assertTrue(jdbc.queryForList("SHOW TABLES").isEmpty());
        migrate();
        var snapshot = databaseSnapshot();
        runMigrationJar(copy).failsWith(message);
        assertEquals(snapshot, databaseSnapshot());
    }

    @Test
    void rejectsDriftInTheManualSchemaAndInitialSeedsEvenWithAllMigrationsRecorded() throws Exception {
        migrate();
        jdbc.update("UPDATE leagues SET enabled=FALSE WHERE src_league_id='3037'");
        migrationFailsWith("활성 StatPal 축구 대회 불일치");
        jdbc.update("UPDATE leagues SET enabled=TRUE, market_key='other' WHERE src_league_id='3037'");
        migrationFailsWith("3037의 시장 규칙");
        jdbc.update("UPDATE leagues SET market_key='1834' WHERE src_league_id='3037'");
        jdbc.update("UPDATE leagues SET market_key='1500' WHERE sport_code='hockey' AND src_league_id='nhl'");
        migrationFailsWith("V19 NHL 리그");
        jdbc.update("UPDATE leagues SET market_key='1501' WHERE sport_code='hockey' AND src_league_id='nhl'");
        jdbc.update("DELETE FROM manual_fixture_registry WHERE sport_code='soccer'");
        migrationFailsWith("soccer 등록 행");
        jdbc.update("INSERT INTO manual_fixture_registry VALUES ('soccer')");
        jdbc.execute("RENAME TABLE manual_fixture_commands TO moved_fixture_commands");
        migrationFailsWith("V11 수동 경기 컬럼 누락");
        assertReleaseVersions();
    }

    private Path jarCopy() throws IOException {
        return Files.copy(releaseJar, temp.resolve("altered.jar"));
    }

    @Test
    void seedsExistingCompetitionWithoutChangingItsInternalId() throws Exception {
        installThrough(6);
        jdbc.update("""
                INSERT INTO leagues (league_id,sport_code,src_league_id,name,selection_rule,result_basis,market_key,enabled)
                VALUES (1701,'soccer','3037','이전 표시명','TWO_WAY','PREVIOUS','old',FALSE)
                """);
        migrate();
        assertEquals("잉글랜드 프리미어리그(EPL)", jdbc.queryForObject(
                "SELECT name FROM leagues WHERE league_id=1701 AND src_league_id='3037' AND enabled", String.class));
        assertEquals(6, jdbc.queryForObject("SELECT COUNT(*) FROM leagues WHERE sport_code='soccer'", Integer.class));
        assertEquals(2, jdbc.queryForObject("""
                SELECT COUNT(*) FROM leagues WHERE (sport_code,src_league_id) IN (('basketball','nba'),('american_football','nfl'))
                AND selection_rule='TWO_WAY' AND result_basis='INCLUDING_OVERTIME' AND market_key='1501' AND enabled
                """, Integer.class));
    }

    @Test
    void manualMarketsAndReviewsAcceptOperatorEvidenceAndRejectMissingProvenance() throws Exception {
        migrate();
        loadData("manual-market.sql");
        jdbc.update("""
                UPDATE fixture_markets SET odds_source='MANUAL', availability='OPEN',
                       home_odds=2.55,draw_odds=3.2,away_odds=2.8,quote_checked_at_utc='2030-01-01 10:00',
                       published_at_utc='2030-01-01 10:00',manual_odds_operator_member_id=401,
                       manual_odds_command_id=UNHEX('00000000000000000000000000000001') WHERE fixture_id=301
                """);
        assertThrows(DataAccessException.class,
                () -> jdbc.update("UPDATE fixture_markets SET odds_source=NULL WHERE fixture_id=301"));
        assertThrows(DataAccessException.class,
                () -> jdbc.update("UPDATE fixture_markets SET manual_odds_command_id=NULL WHERE fixture_id=301"));
        assertThrows(DataAccessException.class,
                () -> jdbc.update("UPDATE fixture_markets SET odds_obs_utc='2030-01-01 10:00' WHERE fixture_id=301"));
        assertThrows(DataAccessException.class,
                () -> jdbc.update("UPDATE fixtures SET manual_revision=NULL WHERE fixture_id=301"));
        jdbc.update("""
                INSERT INTO fixture_reviews (fixture_id,review_kind,state,candidate,opened_at_utc,operator_member_id,reason,resolution,decided_at_utc)
                VALUES (301,'RESULT','MANUAL_CLOSED',JSON_OBJECT(),'2030-01-01 13:00',401,'정규시간 결과 확인',
                        JSON_OBJECT('operatorMemberId','401','commandId','00000000-0000-0000-0000-000000000002'),'2030-01-01 14:00')
                """);
        assertThrows(DataAccessException.class,
                () -> jdbc.update("UPDATE fixture_reviews SET operator_member_id=NULL WHERE fixture_id=301"));
        assertThrows(DataAccessException.class,
                () -> jdbc.update("UPDATE fixture_reviews SET review_kind='IDENTITY' WHERE fixture_id=301"));
        var snapshot = databaseSnapshot();
        migrate(); // 새 수동 대회는 StatPal 6개 시드 검사에서 제외된다.
        assertEquals(snapshot, databaseSnapshot());
    }
}
