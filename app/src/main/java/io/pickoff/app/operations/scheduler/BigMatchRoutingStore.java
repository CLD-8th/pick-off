package io.pickoff.app.operations.scheduler;

import io.pickoff.app.operations.repository.BigMatchScheduleQueue.Publication;
import java.time.Instant;
import java.util.Map;
import org.springframework.util.Assert;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

public final class BigMatchRoutingStore {
    private static final String RESERVATIONS = "reservations";
    private static final Map<String, AttributeValue> KEY = Map.of("id", string("big-match-reservations"));

    private final DynamoDbClient client;
    private final String table;

    public BigMatchRoutingStore(DynamoDbClient client, String table) {
        Assert.hasText(table, "빅매치 DynamoDB 테이블 이름이 필요합니다");
        this.client = client;
        this.table = table;
    }

    public void publish(Publication publication) {
        String fixture = publication.fixture().toString();
        var window = AttributeValue.fromM(Map.of("revision", number(publication.revision()),
                "starts_at_us", number(micros(publication.start())), "ends_at_us", number(micros(publication.end()))));
        client.updateItem(UpdateItemRequest.builder().tableName(table).key(KEY)
                .updateExpression("SET #reservations = if_not_exists(#reservations, :empty)")
                .expressionAttributeNames(Map.of("#reservations", RESERVATIONS))
                .expressionAttributeValues(Map.of(":empty", AttributeValue.fromM(Map.of()))).build());
        try {
            client.updateItem(UpdateItemRequest.builder().tableName(table).key(KEY)
                    .updateExpression("SET #reservations.#fixture = :window")
                    .conditionExpression("attribute_not_exists(#reservations.#fixture) OR #reservations.#fixture.#revision < :revision")
                    .expressionAttributeNames(Map.of("#reservations", RESERVATIONS, "#fixture", fixture, "#revision", "revision"))
                    .expressionAttributeValues(Map.of(":window", window, ":revision", number(publication.revision()))).build());
        } catch (SdkException failure) {
            // 완료 응답 유실과 같은 개정의 재전송은 실제 값까지 확인한 뒤 완료한다.
            var item = client.getItem(GetItemRequest.builder().tableName(table).key(KEY).consistentRead(true).build()).item();
            var reservations = item.get(RESERVATIONS);
            if (reservations == null || !window.equals(reservations.m().get(fixture))) throw failure;
        }
    }

    private static long micros(Instant value) {
        return Math.addExact(Math.multiplyExact(value.getEpochSecond(), 1_000_000), value.getNano() / 1_000);
    }

    private static AttributeValue string(String value) { return AttributeValue.fromS(value); }
    private static AttributeValue number(long value) { return AttributeValue.fromN(Long.toString(value)); }
}
