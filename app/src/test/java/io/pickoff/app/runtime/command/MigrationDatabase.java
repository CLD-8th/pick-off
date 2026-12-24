package io.pickoff.app.runtime.command;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.mysql.MySQLContainer;

@Isolated("Migration tests recreate the MySQL schema")
abstract class MigrationDatabase {
    static final String MIGRATIONS = "/BOOT-INF/classes/db/migration";
    static final String HISTORY = "SELECT * FROM flyway_schema_history ORDER BY installed_rank";
    final Path releaseJar = Path.of(System.getProperty("pickoff.test.jar"));

    @Container
    static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");
    @TempDir
    Path temp;
    JdbcTemplate jdbc;

    @BeforeEach
    void connectToIsolatedDatabase() {
        String serverUrl = "jdbc:mysql://%s:%d/".formatted(mysql.getHost(), mysql.getMappedPort(MySQLContainer.MYSQL_PORT));
        var admin = new JdbcTemplate(new DriverManagerDataSource(serverUrl, "root", mysql.getPassword()));
        String schema = "`" + mysql.getDatabaseName() + "`";
        // 컨테이너를 공유하면서 각 시험을 빈 스키마와 기존 DB 사용자 권한으로 시작한다.
        admin.execute("DROP DATABASE IF EXISTS " + schema);
        admin.execute("CREATE DATABASE " + schema);
        jdbc = new JdbcTemplate(new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword()));
    }

    void installThrough(int version) throws IOException {
        Path sql = unpackReleaseSql();
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("filesystem:" + sql)
                .target(Integer.toString(version)).load().migrate();
        assertAppliedVersions(version, version > 12);
    }

    Path unpackReleaseSql() throws IOException {
        Path sql = Files.createDirectory(temp.resolve("release-sql"));
        try (FileSystem archive = FileSystems.newFileSystem(releaseJar);
             var files = Files.newDirectoryStream(archive.getPath(MIGRATIONS), "V*__*.sql")) {
            for (Path script : files) {
                Files.copy(script, sql.resolve(script.getFileName().toString()));
            }
        }
        return sql;
    }

    void assertAppliedVersions(int last) {
        assertAppliedVersions(last, false);
    }

    void assertReleaseVersions() {
        assertAppliedVersions(19, true);
    }

    private void assertAppliedVersions(int last, boolean includesPublication) {
        var expected = new ArrayList<>(IntStream.rangeClosed(1, last).mapToObj(Integer::toString).toList());
        if (includesPublication) expected.add(12, "12.1");
        assertEquals(expected, jdbc.queryForList(
                "SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank", String.class));
    }

    void loadData(String filename) {
        var script = new ClassPathResource("migration/" + filename);
        new ResourceDatabasePopulator(script).execute(jdbc.getDataSource());
    }

    // PK 순으로 전체 행을 비교한다. BINARY, JSON, NULL도 JDBC 객체의 참조값이 아닌 저장값으로 비교한다.
    Map<String, List<List<String>>> databaseSnapshot() {
        var primaryKeys = jdbc.queryForList("""
                SELECT table_name, GROUP_CONCAT(column_name ORDER BY ordinal_position) AS pk
                FROM information_schema.key_column_usage
                WHERE table_schema=DATABASE() AND constraint_name='PRIMARY'
                GROUP BY table_name
                """);
        var snapshot = new LinkedHashMap<String, List<List<String>>>();
        for (var key : primaryKeys) {
            String table = key.get("table_name").toString();
            snapshot.put(table, storedRows("SELECT * FROM " + table + " ORDER BY " + key.get("pk")));
        }
        return snapshot;
    }

    List<List<String>> storedRows(String sql) {
        return jdbc.query(sql, (row, index) -> {
            var values = new ArrayList<String>();
            for (int i = 1; i <= row.getMetaData().getColumnCount(); i++) {
                byte[] value = row.getBytes(i);
                values.add(value == null ? null : HexFormat.of().formatHex(value));
            }
            return values;
        });
    }

    void migrate() {
        migrate(mysql.getJdbcUrl());
    }

    void migrate(String jdbcUrl) {
        var writer = new DriverManagerDataSource(jdbcUrl, mysql.getUsername(), mysql.getPassword());
        new MigrationCommand(writer).run(new DefaultApplicationArguments());
    }

    void migrationFailsWith(String message) {
        assertThatThrownBy(this::migrate).hasStackTraceContaining(message);
    }

    AppJarRun runMigrationJar(Path jar) throws IOException, InterruptedException {
        return AppJarRun.run(jar, temp, Map.of("DB_JDBC_URL", mysql.getJdbcUrl(),
                "DB_USERNAME", mysql.getUsername(), "DB_PASSWORD", mysql.getPassword()), "migrate");
    }
}
