package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.match.ManualFixtureCommand;
import io.pickoff.app.match.ObservedFixture.Phase;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.dto.ManualFixtureRequests;
import io.pickoff.app.match.dto.ManualFixtureRequests.EntityRef;
import io.pickoff.app.match.dto.ManualFixtureRequests.ResultAction;
import io.pickoff.app.match.dto.ManualFixtureRequests.ScheduleAction;
import io.pickoff.app.match.dto.ManualFixtureViews;
import io.pickoff.app.match.repository.ManualFixtureRepository;
import io.pickoff.app.match.repository.MatchRepository;
import io.pickoff.app.match.service.MatchService;
import io.pickoff.app.operations.controller.OperationsController;
import io.pickoff.app.operations.repository.BigMatchReservationRepository;
import io.pickoff.app.operations.repository.OperatorAccessRepository;
import io.pickoff.app.operations.repository.ReviewQueryRepository;
import io.pickoff.app.operations.service.OperationsService;
import jakarta.validation.Validation;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

class ManualFixtureContractTest {
    private static final UUID COMMAND = UUID.fromString("c7de7985-aa73-4037-b72b-1a0493544e5e");
    private static final Instant KICKOFF = Instant.parse("2026-12-12T10:00:00Z");
    private static final MemberId OPERATOR = new MemberId(BigInteger.valueOf(42));

    private static ManualFixtureRequests.Registration registration() {
        return new ManualFixtureRequests.Registration(COMMAND, new EntityRef(null, "친선전"),
                new EntityRef("2", null), new EntityRef(null, "시민팀"), "2026", KICKOFF, "주최 측 일정표");
    }

    @Test
    void fixtureRegistrationAcceptsExactlyOneInternalReferencePerEntity() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            assertTrue(validator.validate(registration()).isEmpty());
            assertTrue(validator.validate(new EntityRef("18446744073709551615", null)).isEmpty());
            String fullName = "🏟".repeat(160);
            var padded = new EntityRef(null, "　" + fullName + " ");
            assertTrue(validator.validate(padded).isEmpty());
            assertEquals(fullName, padded.newName());
            for (var ref : List.of(new EntityRef(null, null), new EntityRef("2", "다른 팀"),
                    new EntityRef("0", null), new EntityRef("18446744073709551616", null), new EntityRef(null, " "))) {
                assertFalse(validator.validate(ref).isEmpty(), ref.toString());
            }
        }
    }

    @Test
    void oddsScheduleAndResultPreserveTheirInputBoundaries() {
        try (var factory = Validation.buildDefaultValidatorFactory()) {
            var validator = factory.getValidator();
            assertTrue(validator.validate(new ManualFixtureRequests.Odds(COMMAND, 1L,
                    "1", "3.25", "9999999999.999999", "게시 배당표")).isEmpty());
            for (String odds : List.of("0.99", "2.1234567", "10000000000", "1e1")) {
                assertFalse(validator.validate(new ManualFixtureRequests.Odds(COMMAND, 1L,
                        "2.55", odds, "4", "게시 배당표")).isEmpty(), odds);
            }
            assertTrue(validator.validate(new ManualFixtureRequests.Schedule(COMMAND, 1L,
                    ScheduleAction.RESCHEDULE, KICKOFF, "변경 공지")).isEmpty());
            assertTrue(validator.validate(new ManualFixtureRequests.Schedule(COMMAND, 1L,
                    ScheduleAction.POSTPONE, null, "연기 공지")).isEmpty());
            assertFalse(validator.validate(new ManualFixtureRequests.Schedule(COMMAND, 1L,
                    ScheduleAction.RESCHEDULE, null, "변경 공지")).isEmpty());
            assertFalse(validator.validate(new ManualFixtureRequests.Schedule(COMMAND, 1L,
                    ScheduleAction.START, KICKOFF, "진행 확인")).isEmpty());
            assertTrue(validator.validate(new ManualFixtureRequests.Result(COMMAND, 1L,
                    ResultAction.HOLD, null, null, "기록 불일치")).isEmpty());
            assertTrue(validator.validate(new ManualFixtureRequests.Result(COMMAND, 1L,
                    ResultAction.CONFIRM, 0, 0, "경기 기록지")).isEmpty());
            assertFalse(validator.validate(new ManualFixtureRequests.Result(COMMAND, 1L,
                    ResultAction.CONFIRM, null, 0, "경기 기록지")).isEmpty());
            assertFalse(validator.validate(new ManualFixtureRequests.Result(COMMAND, 1L,
                    ResultAction.CONFIRM, 65536, 0, "경기 기록지")).isEmpty());
            assertFalse(validator.validate(new ManualFixtureRequests.Result(COMMAND, 1L,
                    ResultAction.HOLD, 2, 1, "기록 불일치")).isEmpty());
        }
    }

    @Test
    void manualCommandLookupRequiresTheCallingTransaction() throws Exception {
        var lookup = ManualFixtureRepository.class.getMethod("findCommand", ManualFixtureCommand.class);
        assertEquals(Propagation.MANDATORY, lookup.getAnnotation(Transactional.class).propagation());
        assertEquals(ManualFixtureRepository.StoredCommand.class,
                org.springframework.core.ResolvableType.forMethodReturnType(lookup).getGeneric(0).resolve());
    }

    @Test
    void observedManualFinishDoesNotRequireAResultOrEitherScore() throws Exception {
        var observation = MatchRepository.class.getMethod("observeManualFinish",
                RoundKey.class, ManualFixtureCommand.class, Instant.class);
        assertEquals(Propagation.MANDATORY, observation.getAnnotation(Transactional.class).propagation());
        assertEquals(void.class, observation.getReturnType());
    }

    @Test
    void registrationResponseDistinguishesCreationFromReplayAndChecksOperatorBothTimes() {
        var operators = mock(OperatorAccessRepository.class);
        var matches = mock(MatchService.class);
        var controller = new OperationsController(new OperationsService(operators, mock(ReviewQueryRepository.class), matches,
                mock(BigMatchReservationRepository.class)), mock(io.pickoff.app.operations.service.BigMatchPublicationWaiter.class));
        var request = registration();
        var key = new ManualFixtureCommand(OPERATOR, COMMAND);
        var state = new ManualFixtureViews.State("301", "7", "2", "11", 1, 1, Phase.SCHEDULED, KICKOFF,
                Instant.parse("2026-12-12T09:55:00Z"));
        var receipt = new ManualFixtureViews.Receipt(COMMAND, ManualFixtureViews.Action.REGISTER, state,
                Instant.parse("2026-12-12T01:00:00Z"));
        when(matches.registerManualFixture(key, request)).thenReturn(new MatchService.ManualRegistration(receipt, true),
                new MatchService.ManualRegistration(receipt, false));

        var principal = new SessionPrincipal(OPERATOR, "test-csrf");
        var created = controller.registerManualFixture(principal, request);
        var replayed = controller.registerManualFixture(principal, request);
        assertEquals(HttpStatus.CREATED, created.getStatusCode());
        assertEquals("/api/v1/ops/fixtures/301", created.getHeaders().getLocation().toString());
        assertEquals(HttpStatus.OK, replayed.getStatusCode());
        assertNull(replayed.getHeaders().getLocation());
        assertEquals("no-store", created.getHeaders().getCacheControl());
        assertEquals("no-store", replayed.getHeaders().getCacheControl());
        assertEquals(created.getBody(), replayed.getBody());

        var order = inOrder(operators, matches);
        order.verify(operators).requireOperatorForUpdate(OPERATOR);
        order.verify(matches).registerManualFixture(key, request);
        order.verify(operators).requireOperatorForUpdate(OPERATOR);
        order.verify(matches).registerManualFixture(key, request);
    }

    @Test
    void deniedOperatorDoesNotReachMatchServiceAndWritesRequireAnExistingTransaction() throws Exception {
        var operators = mock(OperatorAccessRepository.class);
        var matches = mock(MatchService.class);
        var operations = new OperationsService(operators, mock(ReviewQueryRepository.class), matches,
                mock(BigMatchReservationRepository.class));
        doThrow(new ResponseStatusException(HttpStatus.FORBIDDEN)).when(operators).requireOperatorForUpdate(OPERATOR);
        assertThrows(ResponseStatusException.class, () -> operations.registerManualFixture(OPERATOR, registration()));
        verifyNoInteractions(matches);

        for (var method : List.of(
                MatchService.class.getMethod("getManualFixture", FixtureId.class),
                MatchService.class.getMethod("registerManualFixture", ManualFixtureCommand.class, ManualFixtureRequests.Registration.class),
                MatchService.class.getMethod("publishManualOdds", FixtureId.class, ManualFixtureCommand.class, ManualFixtureRequests.Odds.class),
                MatchService.class.getMethod("changeManualSchedule", FixtureId.class, ManualFixtureCommand.class, ManualFixtureRequests.Schedule.class),
                MatchService.class.getMethod("recordManualResult", FixtureId.class, ManualFixtureCommand.class, ManualFixtureRequests.Result.class))) {
            assertEquals(Propagation.MANDATORY, method.getAnnotation(Transactional.class).propagation());
        }
    }
}
