package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.pickoff.app.feed.client.StatPalClient;
import io.pickoff.app.identity.controller.AuthController;
import io.pickoff.app.runtime.LaunchMode;
import io.pickoff.app.runtime.command.MigrationCommand;
import io.pickoff.app.runtime.command.MigrationConfiguration;
import io.pickoff.app.runtime.worker.FeedWorker;
import io.pickoff.app.runtime.worker.SettlementWorker;
import io.pickoff.app.runtime.worker.WorkerSchedule;
import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;

class LaunchModesTest {
    @Test
    void selectsOneSupportedModeBeforeStartingSpring() {
        assertEquals(LaunchMode.SERVE, mode(null));
        assertEquals(LaunchMode.MIGRATE, mode("migrate"));
        assertEquals(LaunchMode.MIGRATE, mode(null, "migrate"));
        assertEquals(LaunchMode.SERVE, mode("serve", "serve"));
        assertThrows(IllegalArgumentException.class, () -> mode("serve", "migrate"));
        assertThrows(IllegalArgumentException.class, () -> mode(null, "other"));
        assertThrows(IllegalArgumentException.class, () -> mode(null, "migrate", "serve"));
    }

    @Test
    void rejectsTheRetiredPolicyCommandAndRestoreOptions() {
        assertThrows(IllegalArgumentException.class, () -> mode("policy"));
        assertThrows(IllegalArgumentException.class, () -> mode(null, "policy"));
        assertThrows(IllegalArgumentException.class, () -> mode("serve", "--restore"));
        assertThrows(IllegalArgumentException.class, () -> mode("migrate", "--expect-revision=3"));
    }

    @Test
    void migrateLoadsOnlyItsDatabaseCommand() {
        new ApplicationContextRunner()
                .withPropertyValues("spring.datasource.url=jdbc:mysql://127.0.0.1:1/unused")
                .withUserConfiguration(MigrationConfiguration.class).run(context -> {
                    assertNull(context.getStartupFailure());
                    assertIsolated(context);
                    assertEquals(1, context.getBeansOfType(MigrationCommand.class).size());
                });
    }

    private static LaunchMode mode(String configured, String... args) {
        return LaunchMode.from(configured, new DefaultApplicationArguments(args));
    }

    private static void assertIsolated(ListableBeanFactory context) {
        for (Class<?> type : new Class<?>[]{FeedWorker.class, SettlementWorker.class, WorkerSchedule.class, StatPalClient.class, AuthController.class,
                RedisConnectionFactory.class, ClientRegistrationRepository.class}) {
            assertEquals(0, context.getBeanNamesForType(type).length, type.getSimpleName());
        }
        assertEquals(1, context.getBeanNamesForType(DataSource.class).length);
        assertNull(context.getBean(HikariDataSource.class).getConnectionInitSql());
    }
}
