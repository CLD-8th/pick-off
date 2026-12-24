package io.pickoff.app.feed;

import static io.pickoff.app.feed.service.FeedService.Outcome.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.pickoff.app.feed.client.StatPalClient;
import io.pickoff.app.feed.repository.FeedCacheRepository;
import io.pickoff.app.feed.repository.FeedCacheRepository.SendPermission;
import io.pickoff.app.feed.service.FeedService;
import io.pickoff.app.match.ObservedFixture;
import io.pickoff.app.match.service.MatchService;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.ResourceAccessException;
import tools.jackson.databind.json.JsonMapper;

class FeedCollectionRetryTest {
    static final Instant HOUR = Instant.parse("2026-12-06T10:00:00Z");
    static final FeedJob JOB = new FeedJob(new FeedScope.Schedule("3037"), HOUR, List.of());
    static final StatPalClient.Response GOOD = new StatPalClient.Response(200, null,
            JsonMapper.builder().build().readTree("{\"matches\":{\"tournament\":{\"id\":\"3037\",\"season\":\"2026\",\"match\":[]}}}"));
    final FeedCacheRepository cache = mock(FeedCacheRepository.class);
    final StatPalClient http = mock(StatPalClient.class);
    final MatchService matches = mock(MatchService.class);
    final FeedService feed = new FeedService(http, cache, matches);

    @BeforeEach void ready() {
        when(cache.acquire(eq(JOB), anyString())).thenReturn(FeedCacheRepository.Claim.ACQUIRED);
        when(cache.sendPermission(eq(JOB), anyString())).thenReturn(SendPermission.ALLOWED);
        when(cache.completeIfOwned(eq(JOB), anyString(), any())).thenReturn(true);
        when(cache.failIfOwned(eq(JOB), anyString())).thenReturn(true);
        when(matches.readWriterTime()).thenReturn(HOUR.plusSeconds(1), HOUR.plusSeconds(2), HOUR.plusSeconds(3));
    }

    @ParameterizedTest @ValueSource(strings = {"transport","5xx","body","row","date"})
    void transientErrorsTryOnceMoreAndOnlySecondGetSuppliesWriterTimes(String kind) {
        var attempts = new AtomicInteger();
        when(http.fetch(JOB.scope())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            if (attempts.incrementAndGet() == 2) return GOOD;
            return switch (kind) {
                case "transport" -> throw new ResourceAccessException("incomplete");
                case "body" -> throw new IllegalArgumentException("invalid JSON");
                case "row", "date" -> {
                    String rows = kind.equals("date") ? "[{\"main_id\":\"id\",\"date\":\"31.02.2026\"}]" : "[{\"main_id\":\"id\"},{}]";
                    yield new StatPalClient.Response(200, null,
                            JsonMapper.builder().build().readTree(GOOD.body().toString().replace("[]", rows)));
                }
                default -> new StatPalClient.Response(502, null, null);
            };
        });
        assertEquals(APPLIED, feed.collectDue(JOB));
        assertEquals(2, attempts.get());
        var raw = org.mockito.ArgumentCaptor.forClass(SharedFeed.class);
        verify(cache).completeIfOwned(eq(JOB), anyString(), raw.capture());
        assertEquals(HOUR.plusSeconds(2), raw.getValue().request().startedAt());
        assertEquals(HOUR.plusSeconds(3), raw.getValue().request().checkedAt());
        assertFalse(raw.getValue().request().requestId().isBlank());
        verify(matches, never()).publishScheduledFixture(any(), anySet());
    }

    @ParameterizedTest @ValueSource(ints = {400, 404, 503})
    void ordinaryFailureClosesTheSlotWithoutPublication(int status) {
        when(http.fetch(JOB.scope())).thenReturn(new StatPalClient.Response(status, null, null));
        assertEquals(FAILED, feed.collectDue(JOB));
        verify(http, times(status == 503 ? 2 : 1)).fetch(JOB.scope());
        verify(cache).failIfOwned(eq(JOB), anyString());
        verify(cache, never()).completeIfOwned(any(), anyString(), any());
    }

    @Test void leaseLossBeforeRetryStopsAfterTheFirstGet() {
        when(cache.sendPermission(eq(JOB), anyString())).thenReturn(SendPermission.ALLOWED, SendPermission.DEFERRED);
        when(http.fetch(JOB.scope())).thenThrow(new ResourceAccessException("disconnect"));
        assertEquals(DEFERRED, feed.collectDue(JOB));
        verify(http).fetch(JOB.scope());
        verify(cache, never()).failIfOwned(any(), anyString());
    }

    @Test void scheduleFailureClosesTheSlotWhenTheLeaseCannotFitARetry() {
        when(cache.sendPermission(eq(JOB), anyString()))
                .thenReturn(SendPermission.ALLOWED, SendPermission.INSUFFICIENT_TIME);
        when(http.fetch(JOB.scope())).thenThrow(new ResourceAccessException("disconnect"));
        assertEquals(FAILED, feed.collectDue(JOB));
        verify(http).fetch(JOB.scope());
        verify(cache).failIfOwned(eq(JOB), anyString());
    }

    @Test void stateUnavailableBetweenWriterSampleAndSendStartsNoHttp() {
        when(cache.sendPermission(eq(JOB), anyString())).thenThrow(new RedisConnectionFailureException("offline"));
        assertEquals(DEFERRED, feed.collectDue(JOB));
        verifyNoInteractions(http);
    }

    @Test void unusableWriterTimeDoesNotLaunchOrRetryTheGet() {
        when(matches.readWriterTime()).thenReturn(HOUR.minusNanos(1));
        assertEquals(DEFERRED, feed.collectDue(JOB));
        verifyNoInteractions(http);
        when(matches.readWriterTime()).thenReturn(HOUR.plusSeconds(1)).thenThrow(new DataAccessResourceFailureException("writer"));
        when(http.fetch(JOB.scope())).thenReturn(GOOD);
        assertEquals(DEFERRED, feed.collectDue(JOB));
        verify(http).fetch(JOB.scope());
        verify(cache, never()).failIfOwned(any(), anyString());
        verify(cache, never()).completeIfOwned(any(), anyString(), any());
    }

    @Test void interruptPreservesShutdownAndDoesNotMarkSlotFailed() {
        when(http.fetch(JOB.scope())).thenAnswer(call -> {
            Thread.currentThread().interrupt();
            throw new ResourceAccessException("interrupted");
        });
        try {
            assertEquals(DEFERRED, feed.collectDue(JOB));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        verify(http).fetch(JOB.scope());
        verify(cache, never()).failIfOwned(any(), anyString());
    }

    @Test void existingTransactionCannotSpanNetworkOrMultipleFixtures() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertEquals(DEFERRED, feed.collectDue(JOB));
            verifyNoInteractions(http, cache, matches);
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    @Test void rawThatAppearsAfterClaimIsAppliedWithoutAnotherGet() {
        var request = new ObservedFixture.Request(ObservedFixture.Endpoint.SCHEDULE, "first", "3037", null,
                HOUR.plusSeconds(1), HOUR.plusSeconds(2), null);
        var saved = new SharedFeed(JOB.scope(), HOUR, request, 200, GOOD.body());
        when(cache.findReusable(JOB)).thenReturn(Optional.empty()).thenReturn(Optional.of(saved));
        assertEquals(REUSED, feed.collectDue(JOB));
        verifyNoInteractions(http);
        verify(matches, never()).readWriterTime();
        var order = inOrder(cache, matches);
        order.verify(cache).releaseIfOwned(eq(JOB), anyString());
        order.verify(matches).findHourlyWaiters(eq("3037"), eq("2026"), eq(HOUR), any());
    }

    @Test void lostCompletionWithOnlyDoneDoesNotRetry() {
        when(http.fetch(JOB.scope())).thenReturn(GOOD);
        when(cache.completeIfOwned(eq(JOB), anyString(), any())).thenThrow(new RedisConnectionFailureException("lost reply"));
        when(cache.hasCompletion(JOB)).thenReturn(true);
        assertEquals(FAILED, feed.collectDue(JOB));
        verify(http).fetch(JOB.scope());
        verify(cache, times(3)).findReusable(JOB);
        verify(cache).hasCompletion(JOB);
        verify(matches, never()).findHourlyWaiters(anyString(), anyString(), any(), any());
    }
}
