package io.pickoff.app;

import io.pickoff.app.runtime.LaunchMode;
import io.pickoff.app.runtime.command.MigrationConfiguration;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class PickoffApplication {
    public static void main(String[] args) {
        var mode = LaunchMode.from(System.getenv("APP_MODE"), new DefaultApplicationArguments(args));
        if (mode == LaunchMode.SERVE) {
            SpringApplication.run(PickoffApplication.class, args);
            return;
        }
        var command = new SpringApplication(MigrationConfiguration.class);
        command.setWebApplicationType(WebApplicationType.NONE);
        command.run(args).close();
    }
}
