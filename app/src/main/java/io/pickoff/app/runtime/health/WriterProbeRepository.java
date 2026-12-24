package io.pickoff.app.runtime.health;

import static io.pickoff.app.common.db.DatabaseRole.Kind.PROBE;

import io.pickoff.app.common.db.DatabaseRole;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@DatabaseRole(PROBE)
@Repository
public class WriterProbeRepository {
    private final JdbcClient jdbc;

    public WriterProbeRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public void commitSiteProbe(String site) {
        jdbc.sql("""
                INSERT INTO app_write_probe (site, checked_at_utc) VALUES (:site, UTC_TIMESTAMP(6))
                ON DUPLICATE KEY UPDATE checked_at_utc = UTC_TIMESTAMP(6)
                """).param("site", site).update();
    }
}
