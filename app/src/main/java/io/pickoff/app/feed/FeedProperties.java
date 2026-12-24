package io.pickoff.app.feed;

import jakarta.validation.constraints.NotBlank;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("pickoff.feed")
public record FeedProperties(@NotBlank String accountAlias, @NotBlank String sourceEpoch, @NotBlank String accessKey) {
    private static final Duration DEFAULT_GET_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration SCHEDULE_GET_TIMEOUT = Duration.ofSeconds(6);

    public static Duration requestTimeout(FeedScope scope) {
        if (scope.bulk()) return Duration.ofSeconds(90);
        return scope instanceof FeedScope.Schedule ? SCHEDULE_GET_TIMEOUT : DEFAULT_GET_TIMEOUT;
    }

    @Override
    public String toString() {
        return "FeedProperties[redacted]";
    }
}
