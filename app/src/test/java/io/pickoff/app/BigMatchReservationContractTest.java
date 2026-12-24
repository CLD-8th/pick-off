package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.web.ApiExceptionHandler;
import io.pickoff.app.match.service.MatchService;
import io.pickoff.app.operations.controller.OperationsController;
import io.pickoff.app.operations.dto.BigMatchReservationReceipt;
import io.pickoff.app.operations.dto.BigMatchReservationRequest;
import io.pickoff.app.operations.repository.BigMatchReservationRepository;
import io.pickoff.app.operations.repository.BigMatchReservationRepository.Accepted;
import io.pickoff.app.operations.repository.BigMatchScheduleQueue;
import io.pickoff.app.operations.service.BigMatchPublicationWaiter;
import io.pickoff.app.operations.repository.OperatorAccessRepository;
import io.pickoff.app.operations.repository.ReviewQueryRepository;
import io.pickoff.app.operations.service.OperationsService;
import jakarta.validation.Validation;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

class BigMatchReservationContractTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final MemberId OPERATOR = new MemberId(BigInteger.valueOf(42));
    private static final String FIXTURE = "18446744073709551615";
    private static final Instant START = Instant.parse("2026-12-12T10:00:00Z");
    private static final Instant END = Instant.parse("2026-12-12T12:00:00.123456Z");

    private final OperatorAccessRepository operators = mock(OperatorAccessRepository.class);
    private final BigMatchReservationRepository reservations = mock(BigMatchReservationRepository.class);
    private final OperationsService operations = new OperationsService(operators, mock(ReviewQueryRepository.class),
            mock(MatchService.class), reservations);
    private final BigMatchPublicationWaiter publication = new BigMatchPublicationWaiter(mock(BigMatchScheduleQueue.class), Duration.ZERO);

    @Test
    void invalidWindowHasAnApiProblemAndNeverReachesTheWriter() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(new OperationsController(operations, publication))
                .setControllerAdvice(new ApiExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver()).build();
        for (String body : List.of("{}", "{\"startsAt\":null}", """
                {"startsAt":"2026-12-12T10:00:00Z","endsAt":"2026-12-12T10:04:59.999999Z"}
                """, """
                {"startsAt":"9999-12-31T23:00:00Z","endsAt":"9999-12-31T23:30:00-01:00"}
                """)) {
            var result = mvc.perform(put("/api/v1/ops/fixtures/301/big-match").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().is(422)).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andReturn().getResponse();
            assertEquals("INVALID_BIG_MATCH_WINDOW", JSON.readTree(result.getContentAsByteArray()).path("code").asString());
        }
        mvc.perform(put("/api/v1/ops/fixtures/301/big-match").contentType(MediaType.APPLICATION_JSON)
                .content("{\"startsAt\":\"tomorrow\"}")).andExpect(status().isBadRequest());
        verifyNoInteractions(reservations);
    }

    @Test
    void aZonedWindowReachesTheWriterWithTheSessionOperatorAndReturnsItsReceipt() throws Exception {
        var fixtureId = new FixtureId(new BigInteger(FIXTURE));
        when(reservations.record(OPERATOR, fixtureId, START, END))
                .thenReturn(new Accepted(new BigMatchReservationReceipt(FIXTURE, START, END), 1, true));
        var mvc = MockMvcBuilders.standaloneSetup(new OperationsController(operations, publication))
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver()).build();
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new TestingAuthenticationToken(new SessionPrincipal(OPERATOR, "test-csrf"), null));
        SecurityContextHolder.setContext(context);
        try {
            var response = mvc.perform(put("/api/v1/ops/fixtures/{fixtureId}/big-match", FIXTURE)
                            .contentType(MediaType.APPLICATION_JSON).content("""
                                    {"startsAt":"2026-12-12T19:00:00+09:00","endsAt":"2026-12-12T12:00:00.123456Z"}
                                    """))
                    .andExpect(status().isAccepted()).andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
                    .andReturn().getResponse();
            assertEquals(JSON.readTree("""
                    {"fixtureId":"18446744073709551615","startsAt":"2026-12-12T10:00:00Z","endsAt":"2026-12-12T12:00:00.123456Z"}
                    """), JSON.readTree(response.getContentAsByteArray()));
        } finally {
            SecurityContextHolder.clearContext();
        }
        var order = inOrder(operators, reservations);
        order.verify(operators).requireOperatorForShare(OPERATOR);
        order.verify(reservations).record(OPERATOR, fixtureId, START, END);
    }

    @Test
    void deniedOperatorCannotRecordAReservation() {
        doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN)).when(operators).requireOperatorForShare(OPERATOR);
        var denied = assertThrows(ResponseStatusException.class, () -> operations.reserveBigMatch(OPERATOR,
                new FixtureId(new BigInteger(FIXTURE)), new BigMatchReservationRequest(START, END)));
        assertEquals(HttpStatus.FORBIDDEN, denied.getStatusCode());
        verifyNoInteractions(reservations);
    }

    @Test
    void timestampsMustBeZonedStringsAndOnlyTheTwoWindowFieldsAreAccepted() {
        for (String body : List.of("[]", """
                {"startsAt":1797069600}
                """, """
                {"startsAt":"2026-12-12T10:00:00"}
                """, """
                {"endsAt":"2026-12-12T12:00:00.1234567Z"}
                """, """
                {"startsAt":"2026-02-30T10:00:00Z"}
                """, """
                {"startsAt":"2026-12-12T10:00:00Z","endsAt":"2026-12-12T12:00:00Z","operatorId":"42"}
                """)) {
            assertThrows(JacksonException.class, () -> JSON.readValue(body, BigMatchReservationRequest.class), body);
        }
    }

    @Test
    void bothDatesMustFitMysqlDatetimeAfterConvertingToUtc() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            var supported = JSON.readValue("""
                    {"startsAt":"1000-01-01T01:00:00+01:00","endsAt":"9999-12-31T23:59:59.999999Z"}
                    """, BigMatchReservationRequest.class);
            assertTrue(validator.validate(supported).isEmpty());

            for (String body : List.of("""
                    {"startsAt":"1000-01-01T00:00:00+01:00","endsAt":"1000-01-01T01:00:00Z"}
                    """, """
                    {"startsAt":"9999-12-31T23:00:00Z","endsAt":"9999-12-31T23:30:00-01:00"}
                    """)) {
                assertFalse(validator.validate(JSON.readValue(body, BigMatchReservationRequest.class)).isEmpty(), body);
            }
        }
    }

    @Test
    void bothEndsAreRequiredAndTheWindowMustLastAtLeastFiveMinutes() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            for (String body : List.of("{}", """
                    {"endsAt":"2026-12-12T12:00:00Z"}
                    """, """
                    {"startsAt":"2026-12-12T10:00:00Z","endsAt":null}
                    """)) {
                assertFalse(validator.validate(JSON.readValue(body, BigMatchReservationRequest.class)).isEmpty(), body);
            }
            assertFalse(validator.validate(new BigMatchReservationRequest(START, START)).isEmpty());
            assertFalse(validator.validate(new BigMatchReservationRequest(END, START)).isEmpty());
            var minimumEnd = START.plus(Duration.ofMinutes(5));
            assertFalse(validator.validate(new BigMatchReservationRequest(START, minimumEnd.minusNanos(1_000))).isEmpty());
            assertTrue(validator.validate(new BigMatchReservationRequest(START, minimumEnd)).isEmpty());
        }
    }
}
