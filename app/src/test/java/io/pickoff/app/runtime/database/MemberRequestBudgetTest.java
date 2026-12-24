package io.pickoff.app.runtime.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.pickoff.app.common.db.DatabaseBusyException;
import io.pickoff.app.runtime.serve.ServeProperties;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;

class MemberRequestBudgetTest {
    @Test
    void publicationReadsHaveTheirOwnDeadlineAndRestoreTheRequestDeadline() {
        try (var request = MemberRequestBudget.open(Duration.ZERO)) {
            assertThatThrownBy(MemberRequestBudget::remainingNanos).isInstanceOf(DatabaseBusyException.class);
            try (var publication = MemberRequestBudget.openAfterCommit(Duration.ofSeconds(4))) {
                assertThat(publication.nanosLeft()).isPositive();
                assertThat(MemberRequestBudget.remainingNanos()).isPositive();
            }
            assertThatThrownBy(MemberRequestBudget::remainingNanos).isInstanceOf(DatabaseBusyException.class);
        }
        assertThat(MemberRequestBudget.active()).isFalse();
    }

    @Test
    void aShortRemainingDeadlineInterruptsHikariAndReleasesThePermit() {
        var properties = new DataSourceProperties();
        properties.setUrl("jdbc:mysql://127.0.0.1:1/unused");
        properties.setDriverClassName("com.mysql.cj.jdbc.Driver");
        properties.setUsername("test");
        properties.setPassword("test");
        try (var source = new RoleLimitedDataSource(properties, new ServeProperties("onprem", "test", 1, 1, 1))) {
            source.setInitializationFailTimeout(-1);
            source.setConnectionTimeout(500);
            source.setMinimumIdle(0);
            for (int i = 0; i < 2; i++) {
                try (var budget = MemberRequestBudget.open(Duration.ofMillis(100))) {
                    long start = System.nanoTime();
                    assertThatThrownBy(source::getConnection).isInstanceOf(DatabaseBusyException.class);
                    assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(450));
                    assertThat(Thread.currentThread().isInterrupted()).isFalse();
                }
            }
            assertThatThrownBy(source::getConnection).isInstanceOf(SQLTransientConnectionException.class);
        }
        assertThat(MemberRequestBudget.active()).isFalse();
    }
}
