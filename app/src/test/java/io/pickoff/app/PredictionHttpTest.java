package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.micrometer.core.instrument.MeterRegistry;
import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.common.db.DatabaseBusyException;
import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.id.PredictionId;
import io.pickoff.app.common.web.PageResponse;
import io.pickoff.app.identity.repository.SessionRepository;
import io.pickoff.app.match.MarketPrices.Side;
import io.pickoff.app.prediction.PredictionStatus;
import io.pickoff.app.prediction.dto.PlaceCommand;
import io.pickoff.app.prediction.dto.PlaceResult;
import io.pickoff.app.prediction.dto.PredictionReceipt;
import io.pickoff.app.prediction.dto.PredictionReceipt.SettlementStage;
import io.pickoff.app.prediction.dto.PredictionReceiptDetail;
import io.pickoff.app.prediction.dto.PublicPredictionView;
import io.pickoff.app.prediction.service.PredictionService;
import jakarta.servlet.http.Cookie;
import java.math.BigInteger;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.server.ResponseStatusException;

@SpringBootTest(classes = PickoffApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pickoff.oidc.public-origin=https://pickoff.test/")
@ActiveProfiles("contract")
class PredictionHttpTest {
    private static final String PATH = "/api/v1/fixtures/1/prediction";
    private static final String RECEIPT = "/api/v1/me/predictions/42";
    private static final String BODY = "{\"side\":\"HOME\",\"stakePoints\":101}";
    private static final MemberId MEMBER = new MemberId(BigInteger.TWO);
    private static final FixtureId FIXTURE = new FixtureId(BigInteger.ONE);
    private static final Cookie SESSION = new Cookie("__Host-session", "sid");
    private static final BigInteger STAKE = BigInteger.valueOf(101);
    private static final PredictionReceipt OPEN = new PredictionReceipt("42", "1", "홈 팀", "원정 팀", 1, SettlementStage.AWAITING_MATCH,
            null, null, null, Side.HOME, STAKE, PredictionStatus.OPEN, null, null, null,
            Instant.parse("2026-01-01T00:00:00Z"), null);

    @Autowired WebApplicationContext context;
    @Autowired FilterChainProxy security;
    @Autowired MeterRegistry meters;
    @MockitoBean SessionRepository sessions;
    @MockitoBean PredictionService predictions;
    private MockMvc mvc;

    @BeforeEach
    void prepareMvc() {
        mvc = MockMvcBuilders.webAppContextSetup(context).addFilters(security).build();
        when(sessions.readSession("sid")).thenReturn(Optional.of(new SessionPrincipal(MEMBER, "token")));
    }

    @Test
    void createsAndReplaysTheSameReceiptWithTheDefaultRound() throws Exception {
        when(predictions.place(MEMBER, FIXTURE, new PlaceCommand(1, Side.HOME, STAKE)))
                .thenReturn(new PlaceResult(PlaceResult.Kind.CREATED, OPEN), new PlaceResult(PlaceResult.Kind.REPLAYED, OPEN));
        mvc.perform(place(PATH, BODY)).andExpect(status().isCreated()).andExpect(header().string("Location", RECEIPT))
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.predictionId").value("42"));
        mvc.perform(place(PATH, BODY)).andExpect(status().isOk()).andExpect(header().doesNotExist("Location"))
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.predictionId").value("42"));
    }

    @Test
    void countsCreatedReplayRejectionAndWriterFailureSeparately() throws Exception {
        long created = placements("created");
        long replayed = placements("replayed");
        long rejected = placements("rejected");
        long failed = placements("failed");
        when(predictions.place(MEMBER, FIXTURE, new PlaceCommand(1, Side.HOME, STAKE)))
                .thenReturn(new PlaceResult(PlaceResult.Kind.CREATED, OPEN), new PlaceResult(PlaceResult.Kind.REPLAYED, OPEN))
                .thenThrow(new ResponseStatusException(HttpStatus.CONFLICT, "MARKET_CLOSED"), new DatabaseBusyException());
        mvc.perform(place(PATH, BODY)).andExpect(status().isCreated());
        mvc.perform(place(PATH, BODY)).andExpect(status().isOk());
        mvc.perform(place(PATH, BODY)).andExpect(status().isConflict());
        mvc.perform(place(PATH, BODY)).andExpect(status().isServiceUnavailable());
        mvc.perform(place(PATH, "{}")).andExpect(status().isBadRequest());
        assertEquals(created + 1, placements("created"));
        assertEquals(replayed + 1, placements("replayed"));
        assertEquals(rejected + 1, placements("rejected"));
        assertEquals(failed + 1, placements("failed"));
    }

    private long placements(String outcome) {
        return meters.get("pickoff.prediction.place.duration").tag("outcome", outcome).timer().count();
    }

    @Test
    void keepsUnsignedIdsAndLargeStakeIntegersExact() throws Exception {
        var highestId = new BigInteger("18446744073709551615");
        var stake = new BigInteger("90071992547409931234");
        when(predictions.place(MEMBER, new FixtureId(highestId), new PlaceCommand(4_294_967_295L, Side.AWAY, stake)))
                .thenReturn(new PlaceResult(PlaceResult.Kind.CREATED, OPEN));
        mvc.perform(place("/api/v1/fixtures/" + highestId + "/prediction",
                "{\"roundNo\":4294967295,\"side\":\"AWAY\",\"stakePoints\":" + stake + "}"))
                .andExpect(status().isCreated());
        mvc.perform(place("/api/v1/fixtures/18446744073709551616/prediction", BODY)).andExpect(status().isBadRequest());
        mvc.perform(place("/api/v1/fixtures/0/prediction", BODY)).andExpect(status().isBadRequest());
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "[]", "{}", "{\"side\":\"HOME\"}", "{\"stakePoints\":1}",
            "{\"side\":null,\"stakePoints\":1}", "{\"side\":\"HOME\",\"stakePoints\":null}",
            "{\"side\":\"HOME\",\"stakePoints\":101.0}", "{\"side\":\"HOME\",\"stakePoints\":\"101\"}",
            "{\"side\":\"HOME\",\"stakePoints\":101,\"unexpected\":1}",
            "{\"roundNo\":null,\"side\":\"HOME\",\"stakePoints\":101}",
            "{\"roundNo\":\"1\",\"side\":\"HOME\",\"stakePoints\":101}",
            "{\"roundNo\":0,\"side\":\"HOME\",\"stakePoints\":101}",
            "{\"roundNo\":4294967296,\"side\":\"HOME\",\"stakePoints\":101}",
            "{\"roundNo\":18446744073709551617,\"side\":\"HOME\",\"stakePoints\":101}", "{"})
    void rejectsInvalidBodyShapeBeforePlacement(String body) throws Exception {
        mvc.perform(place(PATH, body)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        verifyNoInteractions(predictions);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"side\":\"HOME\",\"side\":\"DRAW\",\"stakePoints\":101}",
            "{\"side\":\"HOME\",\"side\":\"HOME\",\"stakePoints\":101}",
            "{\"side\":\"HOME\",\"stakePoints\":1,\"stakePoints\":101}",
            "{\"roundNo\":2,\"roundNo\":1,\"side\":\"HOME\",\"stakePoints\":101}"
    })
    void rejectsDuplicateFieldsBeforePlacement(String body) throws Exception {
        when(predictions.place(any(), any(), any())).thenReturn(new PlaceResult(PlaceResult.Kind.CREATED, OPEN));
        mvc.perform(place(PATH, body)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        verifyNoInteractions(predictions);
    }

    @Test
    void distinguishesInvalidContentAndSecurityFailures() throws Exception {
        mvc.perform(place(PATH, "{\"side\":\"home\",\"stakePoints\":101}"))
                .andExpect(status().is(422)).andExpect(jsonPath("$.code").value("INVALID_SIDE"));
        mvc.perform(place(PATH, "{\"side\":\"HOME\",\"stakePoints\":0}"))
                .andExpect(status().is(422)).andExpect(jsonPath("$.code").value("INVALID_STAKE"));
        mvc.perform(put(PATH).contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isUnauthorized());
        mvc.perform(put(PATH).cookie(SESSION).header("Origin", "https://other.test").header("X-CSRF-Token", "token")
                .contentType(MediaType.APPLICATION_JSON).content(BODY)).andExpect(status().isForbidden());
        mvc.perform(put(PATH).cookie(SESSION).header("Origin", "https://pickoff.test").header("X-CSRF-Token", "wrong")
                .contentType(MediaType.APPLICATION_JSON).content(BODY)).andExpect(status().isForbidden());
        verifyNoInteractions(predictions);
    }

    @Test
    void bindsPublicQueryAndKeepsMemberResponsesPrivate() throws Exception {
        when(predictions.listPublic(FIXTURE, 2L, "cursor", 1)).thenReturn(
                new PageResponse<>(List.of(new PublicPredictionView("팬", Side.HOME, STAKE)), null));
        mvc.perform(get(PATH + "s").param("roundNo", "2").param("cursor", "cursor").param("limit", "1"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].nickname").value("팬"))
                .andExpect(jsonPath("$.items[0].predictionId").doesNotExist());
        mvc.perform(get(PATH + "s").param("roundNo", "0")).andExpect(status().isBadRequest());
        when(predictions.listMine(MEMBER, null, 20)).thenReturn(new PageResponse<>(List.of(OPEN), null));
        when(predictions.getReceipt(MEMBER, new PredictionId(BigInteger.valueOf(42))))
                .thenReturn(new PredictionReceiptDetail(OPEN, null));
        mvc.perform(get("/api/v1/me/predictions").cookie(SESSION)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"));
        mvc.perform(get(RECEIPT).cookie(SESSION)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store")).andExpect(jsonPath("$.predictionId").value("42"));
        mvc.perform(get(RECEIPT)).andExpect(status().isUnauthorized());
    }

    private static MockHttpServletRequestBuilder place(String path, String body) {
        return put(path).cookie(SESSION).header("Origin", "https://pickoff.test").header("X-CSRF-Token", "token")
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }
}
