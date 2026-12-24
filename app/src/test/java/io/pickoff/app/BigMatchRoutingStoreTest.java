package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.pickoff.app.operations.dto.BigMatchReservationReceipt;
import io.pickoff.app.operations.repository.BigMatchReservationRepository.Accepted;
import io.pickoff.app.operations.repository.BigMatchScheduleQueue;
import io.pickoff.app.operations.repository.BigMatchScheduleQueue.Publication;
import io.pickoff.app.operations.scheduler.BigMatchRoutingStore;
import io.pickoff.app.operations.service.BigMatchPublicationWaiter;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemResponse;

class BigMatchRoutingStoreTest {
    private static final Instant START = Instant.ofEpochSecond(1_800_000_000, 123_456_000);
    private static final Publication JOB = new Publication(BigInteger.valueOf(301), 2, START, START.plusSeconds(3600), "lease");

    @Test void ambiguousUpdateIsConfirmedOnlyForTheExactVersionAndWindow() {
        var dynamo = mock(DynamoDbClient.class);
        var request = new AtomicReference<UpdateItemRequest>();
        var conflict = ConditionalCheckFailedException.builder().build();
        when(dynamo.updateItem(any(UpdateItemRequest.class))).thenAnswer(call -> {
            UpdateItemRequest item = call.getArgument(0);
            assertEquals(Map.of("id", AttributeValue.fromS("big-match-reservations")), item.key());
            if (item.conditionExpression() == null) {
                assertTrue(item.updateExpression().contains("if_not_exists"));
                return UpdateItemResponse.builder().build();
            }
            assertEquals("301", item.expressionAttributeNames().get("#fixture"));
            assertTrue(item.conditionExpression().contains("#revision < :revision"));
            request.set(item);
            throw conflict;
        });
        var correctWindow = Map.of(
                "revision", AttributeValue.fromN("2"),
                "starts_at_us", AttributeValue.fromN("1800000000123456"),
                "ends_at_us", AttributeValue.fromN("1800003600123456"));
        var stored = new AtomicReference<>(correctWindow);
        when(dynamo.getItem(any(GetItemRequest.class))).thenAnswer(call -> {
            GetItemRequest get = call.getArgument(0);
            assertTrue(get.consistentRead());
            return GetItemResponse.builder().item(Map.of("reservations",
                    AttributeValue.fromM(Map.of("301", AttributeValue.fromM(stored.get()))))).build();
        });
        var store = new BigMatchRoutingStore(dynamo, "switch-state");
        store.publish(JOB);
        assertEquals(correctWindow, request.get().expressionAttributeValues().get(":window").m());
        stored.set(Map.of("revision", AttributeValue.fromN("3")));
        assertSame(conflict, assertThrows(ConditionalCheckFailedException.class, () -> store.publish(JOB)));
        stored.set(Map.of("revision", AttributeValue.fromN("2"), "starts_at_us", AttributeValue.fromN("0")));
        assertSame(conflict, assertThrows(ConditionalCheckFailedException.class, () -> store.publish(JOB)));
    }

    @Test void receiptIsReturnedOnlyOncePublicationCanBeConfirmed() {
        var receipt = new BigMatchReservationReceipt("301", JOB.start(), JOB.end());
        var queue = mock(BigMatchScheduleQueue.class);
        var waiter = new BigMatchPublicationWaiter(queue, Duration.ZERO);
        assertEquals(receipt, waiter.await(new Accepted(receipt, 2, true)));
        verifyNoInteractions(queue);

        var pending = new Accepted(receipt, 2, false);
        when(queue.isPublished("301", 2)).thenReturn(false, true);
        var delay = assertThrows(ResponseStatusException.class, () -> waiter.await(pending));
        assertEquals(503, delay.getStatusCode().value());
        assertEquals("BIG_MATCH_PUBLICATION_PENDING", delay.getReason());
        assertEquals(receipt, waiter.await(pending));
    }
}
