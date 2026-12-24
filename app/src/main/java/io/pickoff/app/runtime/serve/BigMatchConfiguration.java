package io.pickoff.app.runtime.serve;

import io.pickoff.app.operations.repository.BigMatchScheduleQueue;
import io.pickoff.app.operations.scheduler.BigMatchRoutingStore;
import io.pickoff.app.operations.scheduler.BigMatchScheduler;
import io.pickoff.app.runtime.worker.BigMatchDispatch;
import java.time.Clock;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import software.amazon.awssdk.services.scheduler.SchedulerClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "pickoff.big-match.enabled", havingValue = "true")
@ConditionalOnProperty(name = "pickoff.serve.site", havingValue = "eks")
public class BigMatchConfiguration {
    @Bean(destroyMethod = "close")
    SchedulerClient bigMatchSchedulerClient() {
        return SchedulerClient.builder().overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(8))
                .apiCallAttemptTimeout(Duration.ofSeconds(3))).build();
    }

    @Bean
    BigMatchDispatch bigMatchDispatch(BigMatchScheduleQueue queue, SchedulerClient client, DynamoDbClient dynamo, Clock clock, JsonMapper json,
                                     @Value("${pickoff.big-match.group}") String group,
                                     @Value("${pickoff.big-match.execution-role}") String role,
                                     @Value("${pickoff.big-match.target}") String target,
                                     @Value("${pickoff.big-match.routing-table}") String table) {
        return new BigMatchDispatch(queue, new BigMatchScheduler(client, group, role, target, clock, json),
                new BigMatchRoutingStore(dynamo, table));
    }

    @Bean(destroyMethod = "close")
    DynamoDbClient bigMatchDynamoClient() {
        return DynamoDbClient.builder().overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(8))
                .apiCallAttemptTimeout(Duration.ofSeconds(3))).build();
    }
}
