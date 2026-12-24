package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@ActiveProfiles("contract")
@SpringBootTest(classes = PickoffApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessHttpContractTest {
    @Autowired WebApplicationContext context;
    @Autowired JsonMapper json;
    private final Map<String, JsonNode> operations = new HashMap<>();
    private JsonNode document;

    @BeforeAll
    void readGeneratedOpenApi() throws Exception {
        var mvc = MockMvcBuilders.webAppContextSetup(context).build();
        var bytes = mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsByteArray();
        document = json.readTree(bytes);
        document.required("paths").properties().forEach(path -> {
            assertTrue(path.getKey().startsWith("/api/v1/"), path.getKey());
            path.getValue().properties().forEach(verb -> operations.put(
                    verb.getKey().toUpperCase(Locale.ROOT) + " " + path.getKey().substring("/api/v1".length()), verb.getValue()));
        });
    }

    @Test
    void publishesExactlyTheBusinessOperationsAndTheirSessionCookieScheme() {
        assertEquals(BusinessEndpoint.ALL.stream().map(BusinessEndpoint::route).collect(Collectors.toSet()), operations.keySet());
        assertTrue(document.path("security").isEmpty());
        var scheme = document.at("/components/securitySchemes/memberSession");
        assertEquals("apiKey", scheme.required("type").asString());
        assertEquals("cookie", scheme.required("in").asString());
        assertEquals("__Host-session", scheme.required("name").asString());
    }

    @TestFactory
    Stream<DynamicTest> statusHeadersAndBodyForEveryOperation() {
        return BusinessEndpoint.ALL.stream().map(endpoint -> dynamicTest(endpoint.route(), () -> {
            var operation = operations.get(endpoint.route());
            var responses = operation.required("responses");
            assertEquals(endpoint.codes(), Set.copyOf(responses.propertyNames()));
            if (endpoint.access().requiresSession()) {
                assertEquals(json.readTree("[{\"memberSession\":[]}]"), operation.required("security"));
            } else {
                assertTrue(operation.path("security").isEmpty());
            }
            assertRequestHeaders(endpoint, operation);
            responses.properties().forEach(entry -> assertResponse(endpoint, entry.getKey(), entry.getValue()));
        }));
    }

    private static void assertRequestHeaders(BusinessEndpoint endpoint, JsonNode operation) {
        var headers = new HashMap<String, Boolean>();
        for (var parameter : operation.path("parameters")) {
            if ("header".equals(parameter.path("in").asString())) {
                assertEquals("string", parameter.at("/schema/type").asString());
                var name = parameter.required("name").asString();
                assertNull(headers.put(name, parameter.path("required").asBoolean(false)), name);
            }
        }
        if (endpoint.route().startsWith("GET ")) {
            assertTrue(headers.isEmpty());
        } else {
            boolean required = endpoint.access().requiresSession();
            assertEquals(Map.of("Origin", required, "X-CSRF-Token", required), headers);
        }
    }

    private static void assertResponse(BusinessEndpoint endpoint, String code, JsonNode response) {
        var headers = response.path("headers");
        var expected = new HashSet<String>();
        if (endpoint.access() != BusinessEndpoint.Access.PUBLIC) {
            expected.add(HttpHeaders.CACHE_CONTROL);
            assertEquals("no-store", headers.at("/Cache-Control/schema/enum/0").asString(), code);
        }
        boolean emblem = "GET /teams/{teamId}/emblem".equals(endpoint.route());
        if (emblem && Set.of("200", "304").contains(code)) {
            expected.add(HttpHeaders.ETAG);
            expected.add(HttpHeaders.CACHE_CONTROL);
        }
        if (Set.of("201", "302", "303").contains(code)) {
            expected.add(HttpHeaders.LOCATION);
        }
        boolean successfulOrFailedCallback = "303".equals(code) && "GET /auth/{provider}/callback".equals(endpoint.route());
        if (Set.of("204", "302").contains(code) || successfulOrFailedCallback) {
            expected.add(HttpHeaders.SET_COOKIE);
        }
        if ("503".equals(code)) {
            expected.add(HttpHeaders.RETRY_AFTER);
            assertEquals(1, headers.at("/Retry-After/schema/default").asInt(), code);
        }
        assertEquals(expected, Set.copyOf(headers.propertyNames()), code);
        for (String name : expected) {
            var header = headers.required(name);
            assertEquals(!successfulOrFailedCallback || !HttpHeaders.SET_COOKIE.equals(name),
                    header.path("required").asBoolean(), code + " " + name);
            assertEquals(name.equals(HttpHeaders.RETRY_AFTER) ? "integer" : "string", header.at("/schema/type").asString(), name);
        }
        if (code.startsWith("4") || code.startsWith("5")) {
            var problem = response.required("content").required(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            assertEquals("#/components/schemas/ApiProblem", problem.at("/schema/$ref").asString(), code);
        } else if (Set.of("204", "302", "303", "304").contains(code)) {
            assertFalse(response.has("content"), code);
        } else if (emblem) {
            var schema = response.required("content").required(MediaType.IMAGE_PNG_VALUE).required("schema");
            assertEquals("string", schema.required("type").asString());
            assertEquals("binary", schema.required("format").asString());
        } else {
            assertTrue(response.required("content").required(MediaType.APPLICATION_JSON_VALUE).required("schema").has("$ref"), code);
        }
    }

    @Test
    void callbackStateRemainsRequiredInOpenApi() {
        var parameters = operations.get("GET /auth/{provider}/callback").required("parameters");
        var state = parameters.valueStream().filter(param -> "state".equals(param.path("name").asString()))
                .findFirst().orElseThrow();
        assertTrue(state.path("required").asBoolean());
    }

    @Test
    void leaderboardSchemaDocumentsOnlyItsRequiredPublicFieldsAndBounds() {
        var operation = operations.get("GET /leaderboard");
        assertTrue(operation.path("parameters").isEmpty());
        assertFalse(operation.has("requestBody"));
        var success = operation.at("/responses/200/content").required(MediaType.APPLICATION_JSON_VALUE);
        assertEquals("#/components/schemas/LeaderboardView", success.at("/schema/$ref").asString());
        var view = document.at("/components/schemas/LeaderboardView");
        var entry = document.at("/components/schemas/LeaderboardEntry");
        assertRequiredProperties(view, Set.of("asOf", "items"));
        assertRequiredProperties(entry, Set.of("rank", "nickname", "score"));
        assertEquals("date-time", view.at("/properties/asOf/format").asString());
        assertEquals(100, view.at("/properties/items/maxItems").asInt());
        assertEquals("#/components/schemas/LeaderboardEntry", view.at("/properties/items/items/$ref").asString());
        assertEquals("integer", entry.at("/properties/rank/type").asString());
        assertEquals(1, entry.at("/properties/rank/minimum").asInt());
        assertEquals(100, entry.at("/properties/rank/maximum").asInt());
        assertEquals("string", entry.at("/properties/score/type").asString());
    }

    @Test
    void manualRegistrationAndCutoffKeepTheExpectedOpenApiTypes() {
        var register = operations.get("POST /ops/fixtures");
        assertEquals("#/components/schemas/ManualFixtureReceipt", responseSchemaRef(register, "201"));
        assertEquals("#/components/schemas/ManualFixtureReceipt", responseSchemaRef(register, "200"));
        var state = document.at("/components/schemas/ManualFixtureState");
        assertEquals("string", state.at("/properties/fixtureId/type").asString());
        assertEquals("date-time", nonNullAlternative(state, "closesAt").at("/format").asString());
        var entity = document.at("/components/schemas/ManualFixtureEntityRef");
        assertEquals(Set.of("existingId", "newName"), Set.copyOf(entity.required("properties").propertyNames()));
        assertTrue(entity.path("required").isEmpty());
        var odds = document.at("/components/schemas/ManualFixtureOdds");
        assertEquals("string", odds.at("/properties/home/type").asString());
        assertEquals("integer", odds.at("/properties/expectedRevision/type").asString());
        var kickoff = document.at("/components/schemas/ManualFixtureRegistration/properties/startsAt");
        assertEquals("date-time", kickoff.path("format").asString());
        var timestamp = Pattern.compile(kickoff.path("pattern").asString());
        assertTrue(timestamp.matcher("2030-01-01T09:00:00.123456+09:00").matches());
        assertFalse(timestamp.matcher("2030-01-01T09:00:00.1234567Z").matches());
        assertFalse(timestamp.matcher("2030-01-01T09:00:00").matches());
        assertTrue(nonNullAlternative(document.at("/components/schemas/Market"), "closesAt")
                .required("description").asString().contains("5분 전"));
    }

    private static void assertRequiredProperties(JsonNode schema, Set<String> expected) {
        assertEquals(expected, Set.copyOf(schema.required("properties").propertyNames()));
        var required = new HashSet<String>();
        schema.required("required").forEach(field -> required.add(field.asString()));
        assertEquals(expected, required);
    }

    @Test
    void bigMatchReservationPublishesItsInputAndAcceptanceReceipt() {
        var operation = operations.get("PUT /ops/fixtures/{fixtureId}/big-match");
        var body = operation.required("requestBody");
        assertTrue(body.required("required").asBoolean());
        assertEquals("#/components/schemas/BigMatchReservationRequest",
                body.required("content").required(MediaType.APPLICATION_JSON_VALUE).at("/schema/$ref").asString());
        var request = document.at("/components/schemas/BigMatchReservationRequest");
        assertRequiredProperties(request, Set.of("startsAt", "endsAt"));
        assertFalse(request.required("additionalProperties").asBoolean());
        assertEquals("#/components/schemas/BigMatchReservationReceipt", responseSchemaRef(operation, "202"));
        var receipt = document.at("/components/schemas/BigMatchReservationReceipt");
        assertRequiredProperties(receipt, Set.of("fixtureId", "startsAt", "endsAt"));
        assertEquals("string", receipt.at("/properties/fixtureId/type").asString());
        for (String field : Set.of("startsAt", "endsAt")) {
            assertEquals("date-time", request.required("properties").required(field).required("format").asString());
            assertEquals("date-time", receipt.required("properties").required(field).required("format").asString());
        }
    }

    @Test
    void manualInputsPublishTheSameFieldCombinationsAsTheirDtoConstraints() {
        var schemas = document.at("/components/schemas");
        for (String name : Set.of("Registration", "EntityRef", "Odds", "Schedule", "Result")) {
            assertFalse(schemas.required("ManualFixture" + name).required("additionalProperties").asBoolean());
        }
        var ref = schemas.required("ManualFixtureEntityRef");
        var options = ref.required("oneOf").valueStream().map(item -> stringSet(item.required("required"))).toList();
        assertEquals(Set.of(Set.of("existingId"), Set.of("newName")), Set.copyOf(options));
        assertFieldsForAction(schemas.required("ManualFixtureSchedule"), "RESCHEDULE", Set.of("startsAt"));
        assertFieldsForAction(schemas.required("ManualFixtureResult"), "CONFIRM", Set.of("homeGoals", "awayGoals"));
    }

    private static void assertFieldsForAction(JsonNode schema, String action, Set<String> fields) {
        assertEquals(Set.of(action), stringSet(schema.at("/if/properties/action/enum")));
        assertEquals(fields, stringSet(schema.at("/then/required")));
        var forbidden = schema.at("/else/not/anyOf").valueStream()
                .map(item -> stringSet(item.required("required"))).collect(Collectors.toSet());
        assertEquals(fields.stream().map(Set::of).collect(Collectors.toSet()), forbidden);
    }

    @Test
    void manualInputSchemaChecksTheWholeDecimalStringAndNormalizedName() {
        var ref = document.at("/components/schemas/ManualFixtureEntityRef/properties");
        var ids = Pattern.compile(ref.at("/existingId/pattern").asString());
        assertTrue(ids.matcher("18446744073709551615").find());
        assertFalse(ids.matcher("18446744073709551616").find());
        assertFalse(ids.matcher("ID2").find());
        var odds = Pattern.compile(document.at("/components/schemas/ManualFixtureOdds/properties/home/pattern").asString());
        assertTrue(odds.matcher("9999999999.999999").find());
        for (String invalid : Set.of("0.99", "2.1234567", "2\n")) assertFalse(odds.matcher(invalid).find());
        var names = Pattern.compile(ref.at("/newName/pattern").asString());
        assertTrue(names.matcher(" " + "⚽".repeat(160) + "　").find());
        assertFalse(names.matcher("가".repeat(161)).find());
        assertFalse(names.matcher("　 ").find());
    }

    @Test
    void predictionAndNicknameInputsPublishTheirWireTypesAndDistinguishMissingFromNull() throws Exception {
        var place = document.at("/components/schemas/PlacePredictionRequest");
        assertEquals(Set.of("side", "stakePoints"), stringSet(place.required("required")));
        assertFalse(place.required("additionalProperties").asBoolean());
        var round = place.at("/properties/roundNo");
        var stake = place.at("/properties/stakePoints");
        assertEquals("integer", round.required("type").asString());
        assertEquals(json.readTree("1"), round.required("default"));
        assertEquals(1, round.required("minimum").asLong());
        assertEquals(4_294_967_295L, round.required("maximum").asLong());
        assertEquals("integer", stake.required("type").asString());
        assertEquals(1, stake.required("minimum").asInt());
        assertFalse(stake.has("maximum"));
        assertEquals(json.readTree("[\"HOME\",\"DRAW\",\"AWAY\"]"), place.at("/properties/side/enum"));
        assertEquals("string", place.at("/properties/side/type").asString());

        var patch = document.at("/components/schemas/NicknamePatchRequest");
        assertRequiredProperties(patch, Set.of("nickname"));
        assertFalse(patch.required("additionalProperties").asBoolean());
        var nickname = patch.at("/properties/nickname");
        assertEquals(Set.of("string", "null"), stringSet(nickname.required("type")));
        assertFalse(nickname.has("$ref"));
    }

    @Test
    void receiptsPublicPredictionsAndLedgerPagesDescribeRequiredKeysAndExplicitNulls() {
        var receipt = document.at("/components/schemas/PredictionReceipt");
        assertRequiredProperties(receipt, Set.of("predictionId", "fixtureId", "homeTeamName", "awayTeamName", "roundNo", "settlementStage",
                "holdReason", "nextCheckAt", "refundEligibleAt", "side", "stakePoints", "status", "appliedOdds",
                "result", "settledPoints", "placedAt", "settledAt"));
        for (String name : Set.of("homeTeamName", "awayTeamName", "holdReason", "nextCheckAt", "refundEligibleAt", "appliedOdds",
                "result", "settledPoints", "settledAt")) {
            nonNullAlternative(receipt, name);
        }
        assertEquals("#/components/schemas/RoundResult", nonNullAlternative(receipt, "result").required("$ref").asString());
        assertEquals("date-time", nonNullAlternative(receipt, "settledAt").required("format").asString());
        assertEquals(Set.of("HOME", "DRAW", "AWAY"), stringSet(nonNullAlternative(
                document.at("/components/schemas/RoundResult"), "winner").required("enum")));
        assertRequiredProperties(document.at("/components/schemas/PublicPredictionView"), Set.of("nickname", "side", "stakePoints"));
        var page = document.at("/components/schemas/PageResponseLedgerEntryView");
        assertRequiredProperties(page, Set.of("items", "nextCursor"));
        assertEquals("string", nonNullAlternative(page, "nextCursor").required("type").asString());
        assertEquals("string", nonNullAlternative(document.at("/components/schemas/LedgerEntryView"),
                "predictionId").required("type").asString());
        assertEquals("#/components/schemas/Result", nonNullAlternative(document.at("/components/schemas/FixtureDetail"),
                "result").required("$ref").asString());
        assertEquals("#/components/schemas/Standings", nonNullAlternative(document.at("/components/schemas/SectionStandings"),
                "data").required("$ref").asString());
        assertEquals(Set.of("reviewId", "fixtureId", "action", "evidenceVersion"),
                stringSet(document.at("/components/schemas/IdentityReceipt/required")));
    }

    private static Set<String> stringSet(JsonNode array) {
        var values = new HashSet<String>();
        array.forEach(value -> values.add(value.asString()));
        return values;
    }

    @Test
    void sealedRoundIsOnlyPublishedOnTheOwnerScopedDetailAndPreservesTheFlatReceiptFields() {
        var detailGet = operations.get("GET /me/predictions/{predictionId}");
        assertEquals("#/components/schemas/PredictionReceiptDetail", responseSchemaRef(detailGet, "200"));
        assertEquals("영수증 부재 또는 타인 소유", detailGet.at("/responses/404/description").asString());
        var receipt = document.at("/components/schemas/PredictionReceipt");
        var detail = document.at("/components/schemas/PredictionReceiptDetail");
        var fields = new HashSet<>(receipt.required("properties").propertyNames());
        fields.add("sealedRound");
        assertRequiredProperties(detail, fields);
        receipt.required("properties").properties().forEach(field ->
                assertEquals(field.getValue(), detail.required("properties").required(field.getKey())));
        assertEquals("#/components/schemas/SealedRound", nonNullAlternative(detail, "sealedRound").required("$ref").asString());
        var snapshot = document.at("/components/schemas/SealedRound");
        assertRequiredProperties(snapshot, Set.of("market", "preview"));
        var market = snapshot.at("/properties/market/allOf");
        assertEquals("#/components/schemas/Market", market.get(0).required("$ref").asString());
        assertEquals(Set.of("CLOSED"), stringSet(market.at("/1/properties/state/enum")));
        assertEquals("date-time", market.at("/1/properties/closedAt/format").asString());
        assertEquals("#/components/schemas/FixturePreview", snapshot.at("/properties/preview/$ref").asString());
        assertTrue(stringSet(document.at("/components/schemas/Market/properties/state/enum")).contains("OPEN"));
        var place = operations.get("PUT /fixtures/{fixtureId}/prediction");
        for (String code : Set.of("200", "201")) assertEquals("#/components/schemas/PredictionReceipt", responseSchemaRef(place, code));
        assertEquals("#/components/schemas/PageResponsePredictionReceipt", responseSchemaRef(operations.get("GET /me/predictions"), "200"));
        assertEquals("#/components/schemas/PredictionReceipt",
                document.at("/components/schemas/PageResponsePredictionReceipt/properties/items/items/$ref").asString());
        assertFalse(receipt.required("properties").has("sealedRound"));
    }

    private static String responseSchemaRef(JsonNode operation, String status) {
        return operation.required("responses").required(status).required("content")
                .required(MediaType.APPLICATION_JSON_VALUE).at("/schema/$ref").asString();
    }

    private static JsonNode nonNullAlternative(JsonNode schema, String field) {
        var alternatives = schema.required("properties").required(field).required("anyOf");
        assertEquals(2, alternatives.size(), field);
        var nulls = alternatives.valueStream().filter(value -> "null".equals(value.path("type").asString(""))).toList();
        assertEquals(1, nulls.size(), field);
        return alternatives.valueStream().filter(value -> !nulls.contains(value)).findFirst().orElseThrow();
    }
}
