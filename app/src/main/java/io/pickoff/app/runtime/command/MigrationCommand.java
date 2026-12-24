package io.pickoff.app.runtime.command;

import io.pickoff.app.runtime.ReleaseSchemaVerifier;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.CoreMigrationType;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.callback.BaseCallback;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

public class MigrationCommand implements ApplicationRunner {
    private static final int LAST_REQUIRED_VERSION = 19;
    private static final MigrationVersion PUBLICATION = MigrationVersion.fromVersion("12.1");
    private static final MigrationVersion FEED_RELEASE = MigrationVersion.fromVersion("13");
    private final DataSource writer;

    public MigrationCommand(DataSource writer) {
        this.writer = writer;
    }

    @Override
    public void run(ApplicationArguments args) {
        Flyway flyway = configuration().load();
        var migrations = flyway.info().all();
        requirePackagedVersions(migrations);
        if (isFeedV13WithoutPublication(migrations)) {
            // validateOnMigrate는 보충 직전에도 V13을 포함한 모든 기존 SQL의 체크섬을 검사한다.
            configuration().target("13").outOfOrder(true).callbacks(new PublicationBackfillGuard()).load().migrate();
        }
        flyway.migrate();
        new ReleaseSchemaVerifier(writer).verify();
    }

    private FluentConfiguration configuration() {
        return Flyway.configure()
                .dataSource(writer)
                .locations("classpath:db/migration")
                .failOnMissingLocations(true)
                .baselineOnMigrate(false)
                .outOfOrder(false)
                .validateOnMigrate(true)
                // DB 이력에만 남은 상위 버전도 검증 오류로 처리한다.
                .ignoreMigrationPatterns(new String[0]);
    }

    private static boolean isFeedV13WithoutPublication(MigrationInfo[] migrations) {
        // 기존 Feed V13에서 V12.1만 보충한다. V13보다 나중에 출시한 SQL은 모두 미적용이어야 한다.
        return migrations.length == LAST_REQUIRED_VERSION + 1 && Arrays.stream(migrations).allMatch(migration -> {
            if (migration.getVersion() == null) return false;
            if (PUBLICATION.equals(migration.getVersion())) return migration.getState() == MigrationState.IGNORED;
            if (migration.getVersion().compareTo(FEED_RELEASE) > 0) return migration.getState() == MigrationState.PENDING;
            return migration.getState() == MigrationState.SUCCESS;
        });
    }

    private static void requirePackagedVersions(MigrationInfo[] migrations) {
        Set<MigrationVersion> versions = Arrays.stream(migrations)
                .filter(migration -> migration.getState().isResolved() && migration.getType() == CoreMigrationType.SQL)
                .map(MigrationInfo::getVersion)
                .collect(Collectors.toSet());
        for (int version = 1; version <= LAST_REQUIRED_VERSION; version++) {
            if (!versions.contains(MigrationVersion.fromVersion(Integer.toString(version)))) {
                throw new IllegalStateException("classpath:db/migration에서 필수 이관 SQL(V%d)을 찾을 수 없습니다.".formatted(version));
            }
        }
        if (!versions.contains(PUBLICATION)) {
            throw new IllegalStateException("classpath:db/migration에서 필수 이관 SQL(V12.1)을 찾을 수 없습니다.");
        }
    }

    private static final class PublicationBackfillGuard extends BaseCallback {
        @Override
        public boolean supports(Event event, Context context) {
            return event == Event.BEFORE_EACH_MIGRATE;
        }

        @Override
        public void handle(Event event, Context context) {
            if (!PUBLICATION.equals(context.getMigrationInfo().getVersion())) {
                throw new IllegalStateException("Feed V13에서 자동 보충할 수 있는 이관은 V12.1뿐입니다.");
            }
            // Flyway가 이관 잠금을 잡고 실제 실행 대상을 다시 고른 뒤 같은 연결에서 확인한다.
            var jdbc = JdbcClient.create(new SingleConnectionDataSource(context.getConnection(), true));
            boolean hasPublicationObjects = jdbc.sql("""
                    SELECT EXISTS (SELECT 1 FROM information_schema.columns
                        WHERE table_schema=DATABASE() AND table_name='big_match_reservations'
                        AND column_name IN ('published_at_utc','publication_available_at_utc','publication_claim_token'))
                    OR EXISTS (SELECT 1 FROM information_schema.statistics
                        WHERE table_schema=DATABASE() AND table_name='big_match_reservations'
                        AND index_name='ix_big_match_publication')
                    """).query(Boolean.class).single();
            if (hasPublicationObjects) {
                throw new IllegalStateException("V12.1 성공 이력 없이 반영 컬럼 또는 인덱스가 이미 존재합니다.");
            }
        }
    }
}
