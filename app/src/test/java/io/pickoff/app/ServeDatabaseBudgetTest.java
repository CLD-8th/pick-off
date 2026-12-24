package io.pickoff.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import io.pickoff.app.runtime.serve.ServeConfiguration;
import io.pickoff.app.runtime.serve.ServeProperties;
import java.sql.SQLTransientConnectionException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class ServeDatabaseBudgetTest {
    private final ApplicationContextRunner serve = new ApplicationContextRunner()
            .withPropertyValues("spring.profiles.active=contract")
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class))
            .withUserConfiguration(ServeConfiguration.class);

    @Test
    void failedWriterBorrowReturnsTheOnlyMemberPermit() {
        serve.withPropertyValues("HTTP_DB_CONCURRENCY=1").run(context -> {
            var pool = context.getBean(HikariDataSource.class);
            for (int i = 0; i < 2; i++) {
                assertThatThrownBy(pool::getConnection).isInstanceOf(SQLTransientConnectionException.class);
            }
        });
    }

    @Test
    void smallerPoolStartsWhenTheBudgetsIncludingTheWriteProbeFit() {
        serve.withPropertyValues("DB_POOL_MAX=8", "HTTP_DB_CONCURRENCY=4",
                "PUBLIC_DB_CONCURRENCY=1", "WORKER_DB_CONCURRENCY=2").run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(HikariDataSource.class).getMaximumPoolSize()).isEqualTo(8);
            var settings = context.getBean(ServeProperties.class);
            assertThat(settings.httpDbConcurrency()).isEqualTo(4);
            assertThat(settings.publicDbConcurrency()).isEqualTo(1);
            assertThat(settings.workerDbConcurrency()).isEqualTo(2);
        });
    }

    @Test
    void reducingOnlyThePoolFailsStartupWhenTheDefaultBudgetsExceedIt() {
        serve.withPropertyValues("DB_POOL_MAX=8").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .hasRootCauseMessage("쓰기 점검을 포함한 DB 연결 예산(16)이 Hikari 풀 상한(8)을 초과합니다.");
        });
    }

    @Test
    void oneConnectionIsReservedForTheWriteProbe() {
        serve.withPropertyValues("DB_POOL_MAX=8", "HTTP_DB_CONCURRENCY=5",
                "PUBLIC_DB_CONCURRENCY=1", "WORKER_DB_CONCURRENCY=2").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure())
                    .hasRootCauseMessage("쓰기 점검을 포함한 DB 연결 예산(9)이 Hikari 풀 상한(8)을 초과합니다.");
        });
    }
}
