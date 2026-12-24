package io.pickoff.app.runtime.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;

@Tag("mysql")
@Testcontainers
class ReleaseUpgradeIntegrationTest extends MigrationDatabase {
    private static final String SEALED_ROUNDS = """
            SELECT fixture_id,round_no,closed_at_utc,snapshot FROM prediction_rounds
            WHERE closed_at_utc IS NOT NULL ORDER BY fixture_id,round_no
            """;
    private static final String SCHEDULE_TASKS = "SELECT * FROM big_match_schedule_tasks ORDER BY fixture_id,revision,boundary";

    @Test
    void upgradesV7ReceiptsSealedPreviewAndHoldEvidenceToRoundOne() throws Exception {
        prepareAt(7);
        loadData("v7-holds.sql");
        upgradeAndRerun(7);

        assertEquals(5, count("SELECT COUNT(*) FROM prediction_rounds WHERE round_no=1"));
        assertEquals(2, count("SELECT COUNT(*) FROM fixture_reviews WHERE review_id IN (701,702) AND round_no=1"));
        assertEquals(2, count("SELECT COUNT(*) FROM predictions WHERE round_no=1"));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM prediction_rounds WHERE fixture_id=302 AND reason='NORMAL'
                  AND closed_at_utc='2029-12-30 15:00' AND decided_at_utc='2029-12-30 17:05'
                  AND snapshot->>'$.odds.HOME'='2.550000' AND snapshot->>'$.bookmakerId'='desk'
                  AND snapshot->>'$.sections.STANDINGS.data.rank'='2'
                  AND CAST(snapshot->>'$.sections.STANDINGS.requestedAt' AS DATETIME)='2029-12-29 09:00'
                  AND CAST(snapshot->>'$.sections.STANDINGS.checkedAt' AS DATETIME)='2029-12-29 09:01'
                  AND CAST(snapshot->>'$.sections.STANDINGS.sourceAt' AS DATETIME)='2029-12-29 08:00'
                """));
        assertEquals(1, count("SELECT COUNT(*) FROM fixture_tracking WHERE fixture_id=302 AND started_observed_at_utc='2029-12-30 17:00'"));
        assertEquals(1, count("SELECT COUNT(*) FROM prediction_rounds WHERE fixture_id=303 AND result_hold_since_utc='2029-12-31 17:00'"));
        assertEquals(2, count("""
                SELECT COUNT(*) FROM prediction_rounds WHERE fixture_id IN (304,305)
                  AND result_hold_since_utc='2030-01-01 12:00' AND result_hold_since_utc=created_at_utc
                """));
    }

    @Test
    void upgradesV8AmountsWithoutChangingAChargeOrItsPayout() throws Exception {
        prepareAt(8);
        var oldCap = assertThrows(DataAccessException.class,
                () -> jdbc.update("UPDATE predictions SET stake_points=1001 WHERE prediction_id=501"));
        assertTrue(oldCap.getMessage().contains("predictions_chk_2"), oldCap::getMessage);
        upgradeAndRerun(8);

        assertEquals(4, count("""
                SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                  AND (table_name,column_name) IN (('point_wallets','balance'),('predictions','stake_points'),
                      ('predictions','settled_points'),('point_entries','delta_points'))
                  AND data_type='decimal' AND numeric_precision=38 AND numeric_scale=0
                """));
        // 1,001P와 38자리 값이 구버전 제약에 막히지 않는지 격리된 거래에서 확인한다.
        inRolledBackTransaction(() -> {
            assertEquals(1, jdbc.update("UPDATE predictions SET stake_points=1001 WHERE prediction_id=501"));
            assertEquals(1, jdbc.update("UPDATE point_entries SET delta_points=-1001 WHERE entry_id=602"));
            String amount = "9".repeat(38);
            jdbc.update("UPDATE point_wallets SET balance=? WHERE member_id=401", amount);
            assertEquals(amount, jdbc.queryForObject("SELECT CAST(balance AS CHAR) FROM point_wallets WHERE member_id=401", String.class));
        });

        String walletSql = reconciliation("wallet");
        String picksSql = reconciliation("prediction");
        inRolledBackTransaction(() -> {
            jdbc.update("UPDATE point_wallets SET balance=balance+1 WHERE member_id=401");
            jdbc.update("UPDATE prediction_rounds SET snapshot=JSON_SET(snapshot,'$.odds.HOME','2.560000') WHERE fixture_id=302");
            assertEquals(List.of(401L), jdbc.query(walletSql, (row, index) -> row.getLong("member_id")));
            assertEquals(List.of(502L), jdbc.queryForList(picksSql, Long.class));
        });
        assertReconciled();
    }

    @Test
    void upgradesV9OpeningTimesFromTheEarliestScheduleOrReceipt() throws Exception {
        prepareAt(9);
        loadData("v9-opening.sql");
        upgradeAndRerun(9);

        assertEquals(List.of("301=2029-12-31 12:03", "302=2029-12-29 15:00", "303=2030-01-01 08:00",
                "304=2030-01-01 09:00", "305=NULL"), jdbc.queryForList("""
                SELECT CONCAT(fixture_id,'=',COALESCE(DATE_FORMAT(opens_at_utc,'%Y-%m-%d %H:%i'),'NULL'))
                FROM prediction_rounds ORDER BY fixture_id
                """, String.class));
    }

    @Test
    void upgradesV10PublicationSourcesAndFiveMinuteCutoffsWithoutBackdatingReceipts() throws Exception {
        prepareAt(10);
        loadData("v10-cutoffs.sql");
        upgradeAndRerun(10);

        assertEquals(List.of("301=2030-01-01 12:00", "302=2029-12-30 15:00", "303=2030-01-01 13:55",
                "304=2030-01-01 11:57", "305=2030-01-01 12:00", "306=2029-12-31 18:00",
                "307=2030-01-01 14:00", "308=2030-01-01 14:00", "309=2030-01-01 14:00",
                "310=2030-01-01 14:00"),
                jdbc.queryForList("""
                        SELECT CONCAT(fixture_id,'=',DATE_FORMAT(closes_at_utc,'%Y-%m-%d %H:%i'))
                        FROM fixture_markets ORDER BY fixture_id
                        """, String.class));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM predictions p JOIN fixture_markets m USING (fixture_id,round_no)
                WHERE prediction_id=501 AND p.placed_at_utc < m.closes_at_utc
                """));
        assertEquals(10, count("SELECT COUNT(*) FROM fixtures WHERE origin='STATPAL' AND manual_revision IS NULL"));
        assertEquals(2, count("SELECT COUNT(*) FROM teams WHERE origin='STATPAL'"));
        assertEquals(6, count("SELECT COUNT(*) FROM leagues WHERE origin='STATPAL' AND sport_code='soccer'"));
        assertEquals(2, count("SELECT COUNT(*) FROM fixture_markets WHERE odds_source='STATPAL' AND published_at_utc IS NOT NULL"));
        assertEquals(8, count("SELECT COUNT(*) FROM fixture_markets WHERE odds_source IS NULL AND published_at_utc IS NULL"));
        assertEquals(1, count("""
                SELECT COUNT(*) FROM fixture_markets WHERE fixture_id=303 AND availability='SUSPENDED'
                AND odds_obs_utc IS NOT NULL AND published_at_utc IS NULL AND odds_source IS NULL
                """));
    }

    @Test
    void v8RejectsAMissingMarketBeforeCreatingRounds() throws Exception {
        installThrough(7);
        loadData("legacy-fixtures.sql");
        var history = jdbc.queryForList(HISTORY);
        migrationFailsWith("ck_v8_round_evidence");
        assertAppliedVersions(7);
        assertEquals(history, jdbc.queryForList(HISTORY).subList(0, 7));
        assertEquals(0, count("SELECT COUNT(*) FROM information_schema.tables WHERE table_schema=DATABASE() AND table_name='prediction_rounds'"));
        assertEquals(2, count("SELECT COUNT(*) FROM fixtures"));
    }

    @Test
    void v6RejectsAnOpenIdentityReviewWithoutSupportingTracking() throws Exception {
        installThrough(5);
        jdbc.update("""
                INSERT INTO leagues (sport_code,src_league_id,name,selection_rule,result_basis,market_key)
                VALUES ('soccer','3037','EPL','THREE_WAY','REGULATION','1834')
                """);
        loadData("legacy-fixtures.sql");
        jdbc.update("INSERT INTO fixture_identity_reviews (fixture_id,candidate,opened_at_utc) VALUES (301,JSON_OBJECT(),'2029-12-28')");
        migrationFailsWith("ck_v6_open_identity_review");
        assertAppliedVersions(5);
        assertEquals(1, count("SELECT COUNT(*) FROM fixture_identity_reviews WHERE state='OPEN'"));
    }

    @ParameterizedTest
    @ValueSource(ints = {15, 18})
    void upgradesExistingLeaguesAndKeepsTheirIds(int version) throws Exception {
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("filesystem:" + unpackReleaseSql())
                .target(Integer.toString(version)).load().migrate();
        var before = databaseSnapshot();
        migrate();
        var after = databaseSnapshot();
        assertReleaseVersions();
        for (var table : before.keySet()) {
            if ("flyway_schema_history".equals(table) || "leagues".equals(table))
                assertEquals(before.get(table), after.get(table).subList(0, before.get(table).size()), table);
            else assertEquals(before.get(table), after.get(table), table);
        }
        assertEquals(version == 15 ? 3 : 1, after.get("leagues").size() - before.get("leagues").size());
        assertEquals(List.of("NBA", "NFL", "NHL"), jdbc.queryForList(
                "SELECT name FROM leagues WHERE result_basis='INCLUDING_OVERTIME' ORDER BY name", String.class));
        migrate();
        assertEquals(after, databaseSnapshot());
    }

    @ParameterizedTest
    @ValueSource(ints = {16, 17})
    void preservesReservationsAndEnforcesTheFiveMinuteBoundary(int version) throws Exception {
        installThrough(version);
        seedReservations();
        String reservations = "SELECT * FROM big_match_reservations ORDER BY fixture_id";
        var existingReservations = storedRows(reservations);
        var existingTasks = storedRows(SCHEDULE_TASKS);
        var history = jdbc.queryForList(HISTORY);
        String updateEnd = "UPDATE big_match_reservations SET ends_at_utc=? WHERE fixture_id=301";
        assertThrows(DataAccessException.class, () -> jdbc.update(updateEnd, "2030-01-01 11:38:00"));

        migrate();
        assertReleaseVersions();
        assertEquals(history, jdbc.queryForList(HISTORY).subList(0, history.size()));
        assertEquals(existingReservations, storedRows(reservations));
        assertEquals(existingTasks, storedRows(SCHEDULE_TASKS));

        inRolledBackTransaction(() -> {
            assertEquals(1, jdbc.update(updateEnd, "2030-01-01 11:38:00"));
            var failure = assertThrows(DataAccessException.class,
                    () -> jdbc.update(updateEnd, "2030-01-01 11:37:59.999999"));
            assertTrue(failure.getMessage().contains("ck_big_match_window"), failure::getMessage);
        });
    }

    private void seedReservations() {
        loadData("legacy-fixtures.sql");
        jdbc.update("INSERT INTO members(member_id,oidc_issuer,oidc_subject,created_at_utc) VALUES (401,'issuer','operator','2029-12-28')");
        jdbc.update("""
                INSERT INTO big_match_reservations(fixture_id,revision,starts_at_utc,ends_at_utc,operator_member_id)
                VALUES (301,2,'2030-01-01 11:33','2030-01-01 14:33',401)
                """);
        jdbc.update("""
                INSERT INTO big_match_schedule_tasks(fixture_id,revision,boundary,operation,starts_at_utc,ends_at_utc,
                    pending,available_at_utc,claim_token) VALUES
                (301,1,'START','DELETE','2030-01-01 11:30','2030-01-01 14:30',TRUE,'2029-12-29','existing-lease'),
                (301,2,'END','PUT','2030-01-01 11:33','2030-01-01 14:33',FALSE,'2029-12-28',NULL)
                """);
    }

    private void prepareAt(int version) throws IOException {
        installThrough(version);
        loadData("legacy-fixtures.sql");
        if (version >= 8) {
            loadData("legacy-rounds.sql");
        }
        loadData("legacy-receipts.sql");
        if (version >= 8) {
            jdbc.update("UPDATE fixture_tracking SET started_observed_at_utc='2029-12-30 17:00' WHERE fixture_id=302");
        }
    }

    private void upgradeAndRerun(int version) throws Exception {
        var history = jdbc.queryForList(HISTORY);
        var originalRows = historicalRows();
        var sealed = version >= 8 ? storedRows(SEALED_ROUNDS) : List.of();
        // 이관의 MySQL 세션만 고정한다. 기존 마감과 정확히 같은 시각도 매번 재현할 수 있다.
        String url = mysql.getJdbcUrl();
        String cutoverUrl = url + (url.contains("?") ? "&" : "?") + "sessionVariables=timestamp=1893499200";
        migrate(cutoverUrl);
        assertReleaseVersions();
        assertEquals(history, jdbc.queryForList(HISTORY).subList(0, version));
        assertEquals(originalRows, historicalRows());
        if (version >= 8) {
            assertEquals(sealed, storedRows(SEALED_ROUNDS));
        }
        assertEquals(1, count("SELECT COUNT(*) FROM predictions WHERE prediction_id=501 AND member_id=401 AND stake_points=101"));
        assertEquals(899, count("SELECT balance FROM point_wallets WHERE member_id=401"));
        assertEquals(1, count("SELECT COUNT(*) FROM point_entries WHERE prediction_id=501 AND entry_kind='STAKE' AND delta_points=-101"));
        assertEquals(1, count("SELECT COUNT(*) FROM predictions WHERE prediction_id=502 AND status='WON' AND settled_points=257"));
        assertReconciled();
        var installed = databaseSnapshot();
        migrate();
        assertEquals(installed, databaseSnapshot());
    }

    private Map<String, List<List<String>>> historicalRows() {
        var rows = new LinkedHashMap<String, List<List<String>>>();
        rows.put("members", storedRows("SELECT member_id,oidc_issuer,oidc_subject,nickname,created_at_utc,google_subject FROM members ORDER BY member_id"));
        rows.put("point_wallets", storedRows("SELECT member_id,CAST(balance AS CHAR),updated_at_utc FROM point_wallets ORDER BY member_id"));
        rows.put("predictions", storedRows("""
                SELECT prediction_id,member_id,fixture_id,selection_rule,picked_side,CAST(stake_points AS CHAR),
                       status,CAST(settled_points AS CHAR),placed_at_utc,settled_at_utc FROM predictions ORDER BY prediction_id
                """));
        rows.put("point_entries", storedRows("""
                SELECT entry_id,member_id,prediction_id,entry_kind,CAST(delta_points AS CHAR),created_at_utc,signup_member_id
                FROM point_entries ORDER BY entry_id
                """));
        rows.put("leagues", storedRows("SELECT league_id,sport_code,src_league_id,name,selection_rule,result_basis,market_key,enabled FROM leagues WHERE sport_code='soccer' ORDER BY league_id"));
        rows.put("fixture_source_ids", storedRows("SELECT * FROM fixture_source_ids ORDER BY fixture_id,id_kind,source_value"));
        rows.put("fixture_results", storedRows("SELECT * FROM fixture_results ORDER BY fixture_id"));
        rows.put("fixture_preview_sections", storedRows("SELECT * FROM fixture_preview_sections ORDER BY fixture_id,section_kind"));
        return rows;
    }

    private void assertReconciled() throws IOException {
        assertEquals(List.of(), jdbc.queryForList(reconciliation("wallet")));
        assertEquals(List.of(), jdbc.queryForList(reconciliation("prediction")));
    }

    private String reconciliation(String name) throws IOException {
        return new ClassPathResource("migration/" + name + "-reconciliation.sql").getContentAsString(StandardCharsets.UTF_8);
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }

    private void inRolledBackTransaction(Runnable check) {
        new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource())).executeWithoutResult(status -> {
            check.run();
            status.setRollbackOnly();
        });
    }

    @Nested
    class PublicationBackfill {
        private static final String PUBLICATION_SQL = "V12_1__big_match_routing_publication.sql";
        private static final String ORIGINAL_RESERVATIONS = """
                SELECT fixture_id,revision,starts_at_utc,ends_at_utc,operator_member_id
                FROM big_match_reservations ORDER BY fixture_id
                """;

        @Test
        void concurrentMigrateBackfillsV12PointOneBeforeTheLatestReleaseAndPreservesFeedData() throws Exception {
            installFeedV13();
            seedReservations();
            jdbc.update("INSERT INTO prediction_rounds(fixture_id,round_no,created_at_utc) VALUES (301,1,'2029-12-28')");
            jdbc.update("""
                    INSERT INTO fixture_preview_tasks(fixture_id,round_no,kickoff_at_utc,edition,preview_stage,item,
                        slot_utc,recovery_slot_utc,completed_at_utc,completion,request_id) VALUES
                    (301,1,'2030-01-01 12:03',UNHEX(SHA2('fixture-301',256)),'PREVIEW_30M','LINEUPS',
                        '2030-01-01 11:33','2030-01-01 11:34',NULL,NULL,'lineup-recovery'),
                    (301,1,'2030-01-01 12:03',UNHEX(SHA2('fixture-301',256)),'PREVIEW_24H','STANDINGS',
                        '2029-12-31 12:03',NULL,'2029-12-31 12:04','PUBLISHED','published-standings')
                    """);
            jdbc.update("UPDATE app_operator_policy SET member_ids=JSON_ARRAY(401) WHERE singleton_id=1");
            String memberIdentity = "SELECT member_id,oidc_issuer,oidc_subject,nickname,created_at_utc,google_subject FROM members ORDER BY member_id";
            var oldMembers = storedRows(memberIdentity);
            var before = databaseSnapshot();
            var reservations = storedRows(ORIGINAL_RESERVATIONS);

            try (var clients = Executors.newFixedThreadPool(2)) {
                Callable<AppJarRun> run = () -> runMigrationJar(releaseJar);
                for (var result : clients.invokeAll(List.of(run, run))) {
                    result.get().succeeds();
                }
            }
            var after = databaseSnapshot();
            var oldHistory = before.get("flyway_schema_history");
            var newHistory = after.get("flyway_schema_history");
            assertEquals(oldHistory.size() + 7, newHistory.size());
            assertEquals(oldHistory, newHistory.subList(0, oldHistory.size()));
            assertEquals(List.of("12.1", "14", "15", "16", "17", "18", "19"), jdbc.queryForList("""
                    SELECT version FROM flyway_schema_history WHERE success AND installed_rank > ?
                    ORDER BY installed_rank
                    """, String.class, oldHistory.size()));
            assertEquals(reservations, storedRows(ORIGINAL_RESERVATIONS));
            assertEquals(1, jdbc.queryForObject("""
                    SELECT COUNT(*) FROM big_match_reservations WHERE published_at_utc IS NULL
                    AND publication_claim_token IS NULL AND publication_available_at_utc <= UTC_TIMESTAMP(6)
                    """, Integer.class));
            for (String table : before.keySet()) {
                if (table.equals("leagues")) {
                    assertEquals(before.get(table).size() + 3, after.get(table).size());
                    assertEquals(before.get(table), after.get(table).subList(0, before.get(table).size()));
                } else if (!List.of("flyway_schema_history", "big_match_reservations", "members", "app_operator_policy").contains(table)) {
                    assertEquals(before.get(table), after.get(table), table);
                }
            }
            assertEquals(oldMembers, storedRows(memberIdentity));
            assertEquals(List.of("401"), jdbc.queryForList("SELECT member_id FROM members WHERE is_operator", String.class));
            assertEquals(false, after.containsKey("app_operator_policy"));
            migrate();
            assertEquals(after, databaseSnapshot());
        }

        @Test
        void v12PointOneKeepsPublishedReservationAndAppliesLaterReleases() throws Exception {
            Flyway.configure().dataSource(jdbc.getDataSource()).locations("filesystem:" + unpackReleaseSql())
                    .target("12.1").load().migrate();
            seedReservations();
            jdbc.update("UPDATE big_match_reservations SET published_at_utc='2029-12-28 12:01:02.123456'");
            var history = jdbc.queryForList(HISTORY);
            var reservations = storedRows("SELECT * FROM big_match_reservations");
            var tasks = storedRows(SCHEDULE_TASKS);

            migrate();
            assertReleaseVersions();
            assertEquals(history, jdbc.queryForList(HISTORY).subList(0, history.size()));
            assertEquals(reservations, storedRows("SELECT * FROM big_match_reservations"));
            assertEquals(tasks, storedRows(SCHEDULE_TASKS));
            var installed = databaseSnapshot();
            migrate();
            assertEquals(installed, databaseSnapshot());
            jdbc.execute("DROP INDEX ix_big_match_publication ON big_match_reservations");
            migrationFailsWith("V12.1 빅매치 반영 인덱스");
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("invalidFeedHistories")
        void refusesBackfillBeforeChangingHistorySchemaOrData(String scenario, String alter, String error) throws Exception {
            installFeedV13();
            seedReservations();
            jdbc.execute(alter);
            var before = databaseSnapshot();
            var schema = jdbc.queryForList("SHOW CREATE TABLE big_match_reservations");
            migrationFailsWith(error);
            assertEquals(before, databaseSnapshot(), scenario);
            assertEquals(schema, jdbc.queryForList("SHOW CREATE TABLE big_match_reservations"), scenario);
        }

        static Stream<Arguments> invalidFeedHistories() {
            String addHistory = """
                    INSERT INTO flyway_schema_history(installed_rank,version,description,type,script,checksum,
                        installed_by,execution_time,success) VALUES (14,%s,'historical SQL','SQL','historical.sql',1,'test',0,%s)
                    """;
            return Stream.of(
                    Arguments.of("V13 체크섬 불일치", "UPDATE flyway_schema_history SET checksum=checksum+1 WHERE version='13'",
                            "checksum mismatch"),
                    Arguments.of("다른 과거 버전 누락", "DELETE FROM flyway_schema_history WHERE version='9'", "not applied"),
                    Arguments.of("알 수 없는 상위 이력", addHistory.formatted("'999'", "TRUE"), "not resolved locally"),
                    Arguments.of("V12.1 실패 이력", addHistory.formatted("'12.1'", "FALSE"), "failed migration"),
                    Arguments.of("V12.1 컬럼 잔존", "ALTER TABLE big_match_reservations ADD COLUMN published_at_utc DATETIME(6)",
                            "V12.1 성공 이력 없이"),
                    Arguments.of("V12.1 인덱스 잔존", "CREATE INDEX ix_big_match_publication ON big_match_reservations(revision)",
                            "V12.1 성공 이력 없이"));
        }

        private void installFeedV13() throws IOException {
            var scripts = unpackReleaseSql();
            Files.delete(scripts.resolve(PUBLICATION_SQL));
            Flyway.configure().dataSource(jdbc.getDataSource()).locations("filesystem:" + scripts).target("13").load().migrate();
            assertAppliedVersions(13);
        }

    }

    @Nested
    class OperatorPolicy {
        private void installV14() throws IOException {
            Flyway.configure().dataSource(jdbc.getDataSource()).locations("filesystem:" + unpackReleaseSql())
                    .target("14").load().migrate();
            jdbc.update("""
                    INSERT INTO members(member_id,oidc_issuer,oidc_subject,created_at_utc)
                    VALUES (42,'issuer','approved',UTC_TIMESTAMP(6)), (43,'issuer','regular',UTC_TIMESTAMP(6))
                    """);
        }

        @Test
        void convertsDistinctExistingMembersAndPreservesSubsequentSqlDecisions() throws Exception {
            installV14();
            jdbc.update("""
                    INSERT INTO members(member_id,oidc_issuer,oidc_subject,created_at_utc)
                    VALUES (18446744073709551615,'issuer','unsigned-max',UTC_TIMESTAMP(6))
                    """);
            jdbc.update("UPDATE app_operator_policy SET member_ids=JSON_ARRAY('42',42,18446744073709551615)");
            migrate();
            assertReleaseVersions();
            String approved = "SELECT member_id FROM members WHERE is_operator ORDER BY member_id";
            assertEquals(List.of("42", "18446744073709551615"), jdbc.queryForList(approved, String.class));
            var invalidFlag = assertThrows(DataAccessException.class,
                    () -> jdbc.update("UPDATE members SET is_operator=2 WHERE member_id=43"));
            assertTrue(invalidFlag.getMostSpecificCause().getMessage().contains("ck_members_is_operator"));
            jdbc.update("UPDATE members SET is_operator=FALSE WHERE member_id=42");
            jdbc.update("UPDATE members SET is_operator=TRUE WHERE member_id=43");
            migrate();
            assertEquals(List.of("43", "18446744073709551615"), jdbc.queryForList(approved, String.class));
            jdbc.execute("ALTER TABLE members ALTER COLUMN is_operator DROP DEFAULT");
            migrationFailsWith("V15 회원 운영 권한 스키마 불일치");
        }

        @ParameterizedTest
        @ValueSource(strings = {"DELETE FROM app_operator_policy",
                "UPDATE app_operator_policy SET member_ids=JSON_ARRAY(42,999)",
                "UPDATE app_operator_policy SET member_ids=JSON_ARRAY(42,'042')",
                "UPDATE app_operator_policy SET member_ids=JSON_ARRAY('18446744073709551616')"})
        void rejectsInvalidListsBeforeChangingMembers(String corruptSource) throws Exception {
            installV14();
            jdbc.update(corruptSource);
            var original = storedRows("SELECT * FROM app_operator_policy");
            var members = storedRows("SELECT * FROM members ORDER BY member_id");
            assertThrows(FlywayException.class, ReleaseUpgradeIntegrationTest.this::migrate);
            assertEquals(original, storedRows("SELECT * FROM app_operator_policy"));
            assertEquals(members, storedRows("SELECT * FROM members ORDER BY member_id"));
            assertEquals(0, jdbc.queryForObject("""
                    SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=DATABASE()
                    AND table_name='members' AND column_name='is_operator'
                    """, Integer.class));
            migrationFailsWith("failed migration");
        }
    }
}
