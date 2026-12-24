package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zaxxer.hikari.HikariDataSource;
import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.pickoff.app.common.cache.CacheEpochProperties;
import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.identity.LoginState;
import io.pickoff.app.identity.OidcProvider;
import io.pickoff.app.identity.repository.SessionRepository;
import java.io.IOException;
import java.math.BigInteger;
import java.net.HttpCookie;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import tools.jackson.databind.json.JsonMapper;

@Tag("mysql")
@Testcontainers
class MemberBrowserIntegrationTest {
    private static final String ORIGIN = "https://app.example.test";
    private static final String GOOGLE_ISSUER = "https://accounts.google.com";
    private static final String KAKAO_ISSUER = "https://kauth.kakao.com";
    private static final String REDIS_PASSWORD = "test-password";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Container
    static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");
    @Container
    static final GenericContainer<?> valkey = new GenericContainer<>("valkey/valkey:8.1")
            .withCommand("valkey-server", "--requirepass", REDIS_PASSWORD).withExposedPorts(6379);

    private static ConfigurableApplicationContext appA;
    private static ConfigurableApplicationContext appB;
    private static HttpServer provider;
    private static RSAKey kakaoKey;
    private static volatile RSAKey googleKey;
    private static volatile boolean googleKeysUnavailable;
    private static JdbcTemplate sql;
    private static HttpClient browser;
    private static final Map<String, TokenReply> replies = new ConcurrentHashMap<>();
    private static final Map<String, TokenRequest> exchanges = new ConcurrentHashMap<>();

    @BeforeAll
    static void startReplicasAndProvider() throws Exception {
        var writer = new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
        Flyway.configure().dataSource(writer).load().migrate();
        sql = new JdbcTemplate(writer);
        redisCommand("ACL", "SETUSER", "member-app", "on", ">" + REDIS_PASSWORD, "~*", "+@all");

        googleKey = signingKey();
        kakaoKey = signingKey();
        provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.createContext("/token", MemberBrowserIntegrationTest::token);
        provider.createContext("/keys/google", exchange -> {
            if (googleKeysUnavailable) {
                respond(exchange, 503, "{}");
            } else {
                respond(exchange, 200, new JWKSet(googleKey.toPublicJWK()).toString());
            }
        });
        provider.createContext("/keys/kakao", exchange ->
                respond(exchange, 200, new JWKSet(kakaoKey.toPublicJWK()).toString()));
        provider.start();

        var registrations = new InMemoryClientRegistrationRepository(
                registration("google", GOOGLE_ISSUER, ClientAuthenticationMethod.CLIENT_SECRET_BASIC),
                registration("kakao", KAKAO_ISSUER, ClientAuthenticationMethod.CLIENT_SECRET_POST));
        browser = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
        appA = app(registrations, 0, "--POINTS_REPLENISHMENT_ENABLED=false");
        appB = app(registrations, 0, "--pickoff.points.replenishment-enabled=true");
    }

    @AfterAll
    static void closeReplicasAndProvider() {
        if (appB != null) appB.close();
        if (appA != null) appA.close();
        if (provider != null) provider.stop(0);
        if (browser != null) browser.close();
    }

    @Test
    void sharedStateIsBoundToTheBrowserAndCanOnlyBeExchangedOnce() throws Exception {
        Flow first = authorize(appA, "google", null);
        Flow otherTab = authorize(appA, "google", first.binding());
        assertEquals(first.binding(), otherTab.binding());
        assertNotEquals(first.state(), otherTab.state());

        String code = signedReply(claims(first, "accounts.google.com", "google-id", "shared-google"), googleKey);
        requireProblem(send(callback(appB, first, "kakao", first.binding(), code)), 400, "OAUTH_STATE_INVALID");
        requireProblem(send(callback(appB, first, "google", authorize(appA, "google", null).binding(), code)),
                400, "OAUTH_STATE_INVALID");
        requireProblem(send(get(appB, "/api/v1/auth/GOOGLE/authorize", null)), 404, "PROVIDER_NOT_FOUND");
        requireProblem(send(get(appB, "/api/v1/auth/google/callback?state=" + first.state()
                + "&code=ignored&error=access_denied", "__Host-oauth=" + first.binding())), 400, "INVALID_REQUEST");
        assertFalse(exchanges.containsKey(code));

        HttpRequest callback = callback(appB, first, "google", first.binding(), code);
        var one = browser.sendAsync(callback, HttpResponse.BodyHandlers.ofString());
        var two = browser.sendAsync(callback, HttpResponse.BodyHandlers.ofString());
        var results = List.of(one.get(12, TimeUnit.SECONDS), two.get(12, TimeUnit.SECONDS));
        var success = results.stream().filter(result -> result.statusCode() == 303).findFirst().orElseThrow();
        requireProblem(results.stream().filter(result -> result.statusCode() != 303).findFirst().orElseThrow(),
                400, "OAUTH_STATE_INVALID");
        assertEquals("/", success.headers().firstValue("Location").orElseThrow());
        String sid = cookie(success, "__Host-session");
        var session = sessions(appA).readSession(sid).orElseThrow();
        assertEquals("accounts.google.com", sql.queryForObject("SELECT oidc_issuer FROM members WHERE member_id=?",
                String.class, session.memberId().value()));
        assertSignup("shared-google");
        requireTokenPost(first, code, "google");

        requireProblem(send(get(appB, "/api/v1/auth/google/callback?state=" + otherTab.state()
                + "&error=access_denied", "__Host-oauth=" + first.binding())), 403, "LOGIN_DENIED");
        requireProblem(send(get(appB, "/api/v1/auth/google/callback?state=" + otherTab.state()
                + "&error=access_denied", "__Host-oauth=" + first.binding())), 400, "OAUTH_STATE_INVALID");
    }

    @ParameterizedTest
    @ValueSource(strings = {"google", "kakao"})
    void browserCancellationReturnsToTheLoginChooserWithoutCreatingASession(String providerId) throws Exception {
        Flow flow = authorize(appA, providerId, null);
        var call = get(appB, "/api/v1/auth/" + providerId + "/callback?state=" + flow.state() + "&error=access_denied",
                "__Host-oauth=" + flow.binding());
        var html = HttpRequest.newBuilder(call, (name, value) -> true).header("Accept", "text/html").build();

        var cancelled = send(html);
        assertEquals(303, cancelled.statusCode());
        assertEquals("/?login=cancelled", cancelled.headers().firstValue("Location").orElseThrow());
        assertTrue(cancelled.headers().allValues("Set-Cookie").isEmpty());
        requireProblem(send(call), 400, "OAUTH_STATE_INVALID");
    }

    @Test
    void kakaoUsesPostCredentialsAndRotationAndLogoutOnlyAffectTheirSession() throws Exception {
        Flow first = authorize(appA, "kakao", null);
        String oldSid = login(first, "kakao-rotation", null);
        var unrelated = authorize(appA, "kakao", null);
        String otherSid = login(unrelated, "kakao-rotation", null);
        Flow next = authorize(appA, "kakao", first.binding());
        String newSid = login(next, "kakao-rotation", oldSid);

        assertNotEquals(newSid, oldSid);
        assertTrue(sessions(appA).readSession(oldSid).isEmpty());
        var principal = sessions(appA).readSession(newSid).orElseThrow();
        assertSignup("kakao-rotation");
        requireProblem(logout(newSid, "incorrect"), 403, "CSRF_INVALID");
        assertTrue(sessions(appA).readSession(newSid).isPresent());
        var loggedOut = logout(newSid, principal.csrfToken());
        assertEquals(204, loggedOut.statusCode());
        assertEquals("", cookie(loggedOut, "__Host-session"));
        assertTrue(loggedOut.headers().firstValue("Set-Cookie").orElseThrow().contains("Max-Age=0"));
        assertTrue(sessions(appA).readSession(newSid).isEmpty());
        assertEquals(principal.memberId(), sessions(appA).readSession(otherSid).orElseThrow().memberId());
        assertEquals(204, logout(newSid, null).statusCode());
    }

    @ParameterizedTest
    @ValueSource(strings = {"issuer", "audience", "extra-audience", "azp", "nonce", "expiry", "future-iat",
            "missing-iat", "signature", "subject", "non-ascii-subject", "no-id-token"})
    void refusesInvalidIdTokensBeforeCreatingAMember(String invalid) throws Exception {
        Flow flow = authorize(appA, "google", null);
        int memberCount = sql.queryForObject("SELECT COUNT(*) FROM members", Integer.class);
        String subject = "invalid-" + invalid;
        var claims = claims(flow, GOOGLE_ISSUER, "google-id", subject);
        switch (invalid) {
            case "issuer" -> claims.issuer(KAKAO_ISSUER);
            case "audience" -> claims.audience("other-client");
            case "extra-audience" -> claims.audience(List.of("google-id", "unregistered")).claim("azp", "google-id");
            case "azp" -> claims.claim("azp", "wrong-client");
            case "nonce" -> claims.claim("nonce", "different");
            case "expiry" -> claims.expirationTime(Date.from(Instant.now().minusSeconds(1)));
            case "future-iat" -> claims.issueTime(Date.from(Instant.now().plusSeconds(30)));
            case "missing-iat" -> claims.issueTime(null);
            case "subject" -> claims.subject(" ");
            case "non-ascii-subject" -> claims.subject("잘못된주체");
        }
        String code = invalid.equals("no-id-token") ? reply(200, null)
                : signedReply(claims, invalid.equals("signature") ? kakaoKey : googleKey, googleKey.getKeyID());
        requireProblem(send(callback(appB, flow, "google", flow.binding(), code)), 401, "OIDC_TOKEN_INVALID");
        assertEquals(memberCount, sql.queryForObject("SELECT COUNT(*) FROM members", Integer.class));
    }

    @Test
    void providerFailuresAndKeyRotationAreHandledOnTheFixedEndpoints() throws Exception {
        Flow initial = authorize(appA, "google", null);
        login(initial, "before-rotation", null);
        var previous = googleKey;
        googleKey = signingKey();
        try {
            Flow unavailable = authorize(appA, "google", null);
            String code = signedReply(claims(unavailable, GOOGLE_ISSUER, "google-id", "key-outage"), googleKey);
            googleKeysUnavailable = true;
            requireProblem(send(callback(appB, unavailable, "google", unavailable.binding(), code)),
                    503, "AUTH_PROVIDER_UNAVAILABLE");
            googleKeysUnavailable = false;
            assertEquals(0, countMembers("key-outage"));

            login(authorize(appA, "google", null), "after-rotation", null);
            var tokenFailure = authorize(appA, "google", null);
            requireProblem(send(callback(appB, tokenFailure, "google", tokenFailure.binding(), reply(503, null))),
                    503, "AUTH_PROVIDER_UNAVAILABLE");
        } finally {
            googleKeysUnavailable = false;
            googleKey = previous;
        }
    }

    @Test
    void valkeySessionFailureAfterSignupReturnsNoCookieAndRetryDoesNotPayTwice() throws Exception {
        Flow flow = authorize(appA, "google", null);
        String subject = "committed-before-session";
        String code = signedReply(claims(flow, GOOGLE_ISSUER, "google-id", subject), googleKey);
        redisCommand("ACL", "SETUSER", "member-app", "-hset");
        try {
            requireProblem(send(callback(appB, flow, "google", flow.binding(), code)), 503, "AUTH_STORE_UNAVAILABLE");
            requireProblem(send(get(appA, "/api/v1/auth/google/authorize", null)), 503, "AUTH_STORE_UNAVAILABLE");
            assertSignup(subject);
        } finally {
            redisCommand("ACL", "SETUSER", "member-app", "+hset");
        }
        login(authorize(appA, "google", flow.binding()), subject, null);
        assertSignup(subject);
    }

    @Test
    void stateStoresItsBindingHashAndKeepsTheOriginalTtlOnCollisionOrMismatch() throws Exception {
        var redis = appA.getBean(StringRedisTemplate.class);
        var sessions = sessions(appA);
        var state = new LoginState(OidcProvider.GOOGLE, GOOGLE_ISSUER,
                URI.create(ORIGIN + "/api/v1/auth/google/callback"), "test-nonce", "test-verifier");
        String key = "auth:test-auth:oidc:" + HexFormat.of().formatHex(digest("test-state"));
        assertTrue(sessions.saveStateIfAbsent("test-state", "test-binding", state));
        assertTrue(redis.getExpire(key) > 290 && redis.getExpire(key) <= 300);
        assertEquals(HexFormat.of().formatHex(digest("test-binding")), redis.opsForHash().get(key, "binding"));
        redis.expire(key, Duration.ofSeconds(70));
        assertFalse(sessions.saveStateIfAbsent("test-state", "new-binding", state));
        assertTrue(sessions.consumeState("test-state", "test-binding", state.provider(), URI.create(ORIGIN)).isEmpty());
        assertTrue(redis.getExpire(key) > 60 && redis.getExpire(key) <= 70);
        redis.expire(key, Duration.ZERO);
        assertTrue(sessions.consumeState("test-state", "test-binding", state.provider(), state.callbackUri()).isEmpty());
    }

    @Test
    void readsOnlyLiveSessionsAndBoundsIdleTtlByAbsoluteExpiry() throws Exception {
        var redis = appA.getBean(StringRedisTemplate.class);
        var sessions = appA.getBean(SessionRepository.class);
        String authEpoch = appA.getBean(CacheEpochProperties.class).authEpoch();
        String sid = "session-read-contract";
        String key = "auth:" + authEpoch + ":session:" + HexFormat.of().formatHex(digest(sid));
        try {
            assertTrue(sessions.readSession(sid).isEmpty());
            var member = new MemberId(new BigInteger("18446744073709551615"));
            assertTrue(sessions.createSessionIfAbsent(sid, new SessionPrincipal(member, "token")));
            assertFalse(sessions.createSessionIfAbsent(sid, new SessionPrincipal(member, "other")));
            redis.opsForHash().put(key, "absolute_exp", Long.toString(Instant.now().getEpochSecond() + 90));
            var principal = sessions.readSession(sid).orElseThrow();
            assertEquals(member, principal.memberId());
            assertEquals("token", principal.csrfToken());
            Long ttl = redis.getExpire(key);
            assertTrue(ttl != null && ttl > 0 && ttl <= 90);
            redis.opsForHash().put(key, "absolute_exp", "1");
            assertTrue(sessions.readSession(sid).isEmpty());
            assertFalse(redis.hasKey(key));
        } finally {
            redis.delete(key);
        }
    }

    @Test
    void profileAndNicknameUseTheSessionOwnerAndValidateTheOriginalJson() throws Exception {
        String ownerSid = login(authorize(appA, "google", null), "profile-owner", null);
        String otherSid = login(authorize(appA, "google", null), "profile-other", null);
        var owner = sessions(appA).readSession(ownerSid).orElseThrow();
        var other = sessions(appA).readSession(otherSid).orElseThrow();
        var profile = JSON.readTree(memberGet("/api/v1/me", ownerSid).body());
        assertEquals(owner.memberId().value().toString(), profile.path("memberId").stringValue());
        assertEquals("팬-" + owner.memberId().value(), profile.path("nickname").stringValue());
        assertEquals(owner.csrfToken(), profile.path("csrfToken").stringValue());
        assertTrue(profile.path("isOperator").isBoolean());
        assertFalse(profile.path("isOperator").booleanValue());
        sql.update("UPDATE members SET is_operator=TRUE WHERE member_id=?", owner.memberId().value());
        assertTrue(JSON.readTree(memberGet("/api/v1/me", ownerSid).body()).path("isOperator").booleanValue());
        assertFalse(JSON.readTree(memberGet("/api/v1/me", otherSid).body()).path("isOperator").booleanValue());
        sql.update("UPDATE members SET is_operator=FALSE WHERE member_id=?", owner.memberId().value());
        assertFalse(JSON.readTree(memberGet("/api/v1/me", ownerSid).body()).path("isOperator").booleanValue());

        for (String body : List.of("{}", "[]", "{\"nickname\":1}", "{\"nickname\":\"A\",\"nickname\":\"B\"}",
                "{\"nickname\":\"A\",\"memberId\":\"3\"}", "{\"nickname\":\"A\"}{}")) {
            requireProblem(patch(ownerSid, ORIGIN, owner.csrfToken(), body), 400, "INVALID_REQUEST");
        }
        for (String field : List.of("isOperator", "is_operator")) {
            var body = JSON.writeValueAsString(Map.of("nickname", "fan", field, true));
            requireProblem(patch(ownerSid, ORIGIN, owner.csrfToken(), body), 400, "INVALID_REQUEST");
        }
        assertFalse(sql.queryForObject("SELECT is_operator FROM members WHERE member_id=?", Boolean.class, owner.memberId().value()));
        requireProblem(send(get(appB, "/api/v1/ops/holds", "__Host-session=" + ownerSid)), 403, "OPERATOR_REQUIRED");
        for (String nickname : List.of(" ", "팬".repeat(41), "팬\u0007닉")) {
            requireProblem(patch(ownerSid, ORIGIN, owner.csrfToken(), JSON.writeValueAsString(Map.of("nickname", nickname))),
                    422, "INVALID_NICKNAME");
        }
        requireProblem(patch(ownerSid, ORIGIN, owner.csrfToken(), "{\"nickname\":\"\\uD800\"}"), 422, "INVALID_NICKNAME");
        String name = "🏟".repeat(40);
        String input = JSON.writeValueAsString(Map.of("nickname", " " + name + " "));
        requireProblem(patch(ownerSid, "https://other.example.test", owner.csrfToken(), input), 403, "CSRF_INVALID");
        requireProblem(patch(ownerSid, ORIGIN, other.csrfToken(), input), 403, "CSRF_INVALID");
        assertEquals("팬-" + owner.memberId().value(), JSON.readTree(memberGet("/api/v1/me", ownerSid).body())
                .path("nickname").stringValue());

        for (int i = 0; i < 2; i++) {
            var updated = patch(ownerSid, ORIGIN, owner.csrfToken(), input);
            assertPrivateSuccess(updated);
            assertEquals(name, JSON.readTree(updated.body()).path("nickname").stringValue());
        }
        assertEquals(name, JSON.readTree(memberGet("/api/v1/me", ownerSid).body()).path("nickname").stringValue());
        assertEquals("팬-" + other.memberId().value(), JSON.readTree(memberGet("/api/v1/me", otherSid).body())
                .path("nickname").stringValue());

        var restored = patch(ownerSid, ORIGIN, owner.csrfToken(), "{\"nickname\":null}");
        assertPrivateSuccess(restored);
        assertEquals("팬-" + owner.memberId().value(), JSON.readTree(restored.body()).path("nickname").stringValue());
        assertNull(sql.queryForObject("SELECT nickname FROM members WHERE member_id=?", String.class, owner.memberId().value()));
    }

    @Test
    void replenishmentUsesTheCurrentSessionAndSharedWriterAcrossReplicas() throws Exception {
        String path = "/api/v1/me/wallet/replenishment";
        String sid = login(authorize(appA, "google", null), "replenishment-owner", null);
        var session = sessions(appA).readSession(sid).orElseThrow();
        String cookie = "__Host-session=" + sid;
        sql.update("UPDATE point_wallets SET balance=10 WHERE member_id=?", session.memberId().value());

        assertEquals("DISABLED", JSON.readTree(send(get(appA, path, cookie)).body()).path("state").asString());
        requireProblem(send(get(appB, path, null)), 401, "AUTH_REQUIRED");
        requireProblem(send(HttpRequest.newBuilder(uri(appB, path)).POST(HttpRequest.BodyPublishers.noBody())
                .header("Cookie", cookie).header("Origin", ORIGIN).build()), 403, "CSRF_INVALID");
        assertEquals("ELIGIBLE", JSON.readTree(memberGet(path, sid).body()).path("state").asString());
        assertEquals("10", JSON.readTree(memberGet("/api/v1/me/wallet", sid).body()).path("balance").asString());
        var request = HttpRequest.newBuilder(uri(appB, path)).POST(HttpRequest.BodyPublishers.noBody())
                .header("Cookie", cookie).header("Origin", ORIGIN).header("X-CSRF-Token", session.csrfToken()).build();
        var awarded = send(request);
        assertPrivateSuccess(awarded);
        assertEquals("GRANTED", JSON.readTree(awarded.body()).path("state").asString());
        assertEquals("COOLDOWN", JSON.readTree(send(request).body()).path("state").asString());

        var ledger = send(get(appA, "/api/v1/me/ledger", cookie));
        assertPrivateSuccess(ledger);
        assertEquals("REPLENISHMENT", JSON.readTree(ledger.body()).at("/items/0/kind").asString());
        assertEquals("60", JSON.readTree(send(get(appA, "/api/v1/me/wallet", cookie)).body()).path("balance").asString());
    }

    @Test
    void walletAndLedgerPreserveExactAmountsAndPageByNumericIdWithinTheMember() throws Exception {
        var prediction = new BigInteger("18446744073709551615");
        var nextPredictionId = new BigInteger(sql.queryForObject("""
                SELECT CAST(AUTO_INCREMENT AS CHAR) FROM information_schema.TABLES
                WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='predictions'
                """, String.class));
        new ResourceDatabasePopulator(new ClassPathResource("migration/manual-market.sql")).execute(sql.getDataSource());
        String ownerSid = login(authorize(appA, "google", null), "ledger-owner", null);
        String otherSid = login(authorize(appA, "google", null), "ledger-other", null);
        var owner = sessions(appA).readSession(ownerSid).orElseThrow().memberId().value();
        var other = sessions(appA).readSession(otherSid).orElseThrow().memberId().value();
        try {
            var smaller = new BigInteger("2000000000");
            var larger = new BigInteger("10000000000");
            String time = "2030-01-01 00:00:00.123456";
            sql.update("UPDATE point_entries SET entry_id=?, created_at_utc=? WHERE member_id=?", smaller, time, owner);
            sql.update("""
                    INSERT INTO predictions (prediction_id, member_id, fixture_id, round_no, selection_rule, picked_side,
                                             stake_points, placed_at_utc)
                    VALUES (?, ?, 301, 1, 'THREE_WAY', 'HOME', 101, ?)
                    """, prediction, owner, time);
            sql.update("""
                    INSERT INTO point_entries (entry_id, member_id, prediction_id, entry_kind, delta_points, created_at_utc)
                    VALUES (?, ?, ?, 'STAKE', -101, ?)
                    """, larger, owner, prediction, time);
            sql.update("UPDATE point_wallets SET balance=899 WHERE member_id=?", owner);
            BigInteger highBalance = BigInteger.TEN.pow(38).subtract(BigInteger.ONE);
            sql.update("UPDATE point_wallets SET balance=? WHERE member_id=?", highBalance, other);

            var wallet = JSON.readTree(memberGet("/api/v1/me/wallet", ownerSid).body());
            assertEquals("899", wallet.path("balance").stringValue());
            assertTrue(wallet.path("updatedAt").stringValue().endsWith("Z"));
            assertEquals(highBalance.toString(), JSON.readTree(memberGet("/api/v1/me/wallet", otherSid).body())
                    .path("balance").stringValue());

            var first = JSON.readTree(memberGet("/api/v1/me/ledger?limit=1", ownerSid).body());
            assertEquals(1, first.path("items").size());
            var stake = first.path("items").get(0);
            assertEquals(larger.toString(), stake.path("entryId").stringValue());
            assertEquals(prediction.toString(), stake.path("predictionId").stringValue());
            assertEquals("-101", stake.path("deltaPoints").stringValue());
            assertEquals("2030-01-01T00:00:00.123456Z", stake.path("createdAt").stringValue());
            String cursor = first.path("nextCursor").stringValue();
            var second = JSON.readTree(memberGet("/api/v1/me/ledger?limit=1&cursor=" + cursor, ownerSid).body());
            assertEquals(1, second.path("items").size());
            var signup = second.path("items").get(0);
            assertEquals(smaller.toString(), signup.path("entryId").stringValue());
            assertEquals("1000", signup.path("deltaPoints").stringValue());
            assertTrue(signup.get("predictionId").isNull());
            assertTrue(second.get("nextCursor").isNull());

            assertEquals(1, JSON.readTree(memberGet("/api/v1/me/ledger", otherSid).body()).path("items").size());
            requireProblem(send(get(appB, "/api/v1/me/ledger?cursor=" + cursor, "__Host-session=" + otherSid)),
                    400, "INVALID_REQUEST");
            String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.US_ASCII);
            for (String changed : List.of(decoded.replace(larger.toString(), "10000000001"),
                    decoded.replace(".123456Z", ".123455Z"), "2" + decoded.substring(1), decoded + "|extra",
                    decoded.replace(larger.toString(), "18446744073709551616"))) {
                String tampered = Base64.getUrlEncoder().withoutPadding().encodeToString(changed.getBytes(StandardCharsets.US_ASCII));
                requireProblem(send(get(appB, "/api/v1/me/ledger?cursor=" + tampered, "__Host-session=" + ownerSid)),
                        400, "INVALID_REQUEST");
            }
            for (String invalid : List.of("limit=0", "limit=101", "limit=1.0", "cursor=", "cursor=!")) {
                requireProblem(send(get(appB, "/api/v1/me/ledger?" + invalid, "__Host-session=" + ownerSid)),
                        400, "INVALID_REQUEST");
            }
            sessions(appA).deleteSession(ownerSid);
            requireProblem(send(get(appB, "/api/v1/me/wallet", "__Host-session=" + ownerSid)), 401, "AUTH_REQUIRED");
        } finally {
            // The explicit UNSIGNED maximum also advances the shared InnoDB sequence.
            sessions(appA).deleteSession(ownerSid);
            sessions(appA).deleteSession(otherSid);
            sql.update("DELETE FROM point_entries WHERE member_id IN (?,?)", owner, other);
            sql.update("DELETE FROM predictions WHERE prediction_id=?", prediction);
            sql.update("DELETE FROM point_wallets WHERE member_id IN (?,?)", owner, other);
            sql.update("DELETE FROM members WHERE member_id IN (?,?)", owner, other);
            sql.execute("ALTER TABLE predictions AUTO_INCREMENT = " + nextPredictionId);
        }
    }

    @Test
    void settlesLeagueGamesThroughTheSharedWriter() throws Exception {
        var scenario = new LeaguePredictionScenario(appA, sql);
        scenario.open();
        scenario.placeFan();
        scenario.finish();
        scenario.rejectImpossibleFinalTies();
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "PICKOFF_LIVE_CHROME", matches = "true")
    void chromeUsesTheRealHttpsAppWithIsolatedMemberAndFixtures(@TempDir Path directory) throws Exception {
        String subject = "isolated-chrome-member";
        String sid = login(authorize(appA, "kakao", null), subject, null);
        String expired = login(authorize(appA, "kakao", null), subject, null);
        var member = sessions(appA).readSession(sid).orElseThrow().memberId();
        assertSignup(subject);
        var redis = appA.getBean(StringRedisTemplate.class);
        String key = "auth:" + appA.getBean(CacheEpochProperties.class).authEpoch() + ":session:"
                + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(expired.getBytes(StandardCharsets.UTF_8)));
        assertEquals(Boolean.TRUE, redis.expire(key, Duration.ofMillis(1)));
        Thread.sleep(15);
        assertTrue(sessions(appA).readSession(expired).isEmpty());

        Instant kickoff = Instant.now().plusSeconds(3_600);
        sql.update("""
                INSERT INTO teams(team_id,sport_code,name,observed_at_utc,origin)
                VALUES(9041,'soccer','격리 홈',UTC_TIMESTAMP(6),'MANUAL'),
                      (9042,'soccer','격리 원정',UTC_TIMESTAMP(6),'MANUAL'),
                      (9043,'soccer','격리 원정 B',UTC_TIMESTAMP(6),'MANUAL')
                """);
        seedChromeFixture(9021, 9042, kickoff, member);
        seedChromeFixture(9022, 9043, kickoff, member);
        String grantSid = login(authorize(appA, "kakao", null), "chrome-low-wallet", null);
        var assisted = sessions(appA).readSession(grantSid).orElseThrow().memberId();
        seedSettledLoss(kickoff.minus(Duration.ofDays(1)), member, assisted);

        Path keystore = directory.resolve("isolated.p12");
        String password = "pickoff-test-only";
        var keytool = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "pickoff", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-dname", "CN=127.0.0.1", "-ext", "SAN=ip:127.0.0.1", "-keystore", keystore.toString(),
                "-storetype", "PKCS12", "-storepass", password)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(keytool.waitFor(12, TimeUnit.SECONDS));
        assertEquals(0, keytool.exitValue());
        var trust = KeyStore.getInstance("PKCS12");
        try (var reader = Files.newInputStream(keystore)) {
            trust.load(reader, password.toCharArray());
        }
        byte[] publicKey = trust.getCertificate("pickoff").getPublicKey().getEncoded();
        String pin = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(publicKey));
        int port;
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        String origin = "https://127.0.0.1:" + port;
        var registrations = new InMemoryClientRegistrationRepository(
                registration("kakao", KAKAO_ISSUER, ClientAuthenticationMethod.CLIENT_SECRET_POST));
        try (var serve = app(registrations, port, "--server.ssl.enabled=true",
                "--server.ssl.key-store=" + keystore.toUri(), "--server.ssl.key-store-password=" + password,
                "--pickoff.oidc.public-origin=" + origin, "--GOOGLE_LOGIN_ENABLED=false",
                "--pickoff.points.replenishment-enabled=true")) {
            var process = new ProcessBuilder("node", "src/test/frontend/serve-member.mjs")
                    .redirectErrorStream(true).start();
            try {
                try (var stdin = process.getOutputStream()) {
                    JSON.writeValue(stdin, Map.of("origin", origin, "certificatePin", pin,
                            "sid", sid, "expiredSid", expired, "grantSid", grantSid,
                            "fixtureDate", kickoff.atZone(ZoneId.of("Asia/Seoul")).toLocalDate().toString(),
                            "fixtureIds", List.of("9021", "9022")));
                }
                assertTrue(process.waitFor(60, TimeUnit.SECONDS), "Chrome 회원 동선 제한 시간 초과");
                String observation = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertEquals(0, process.exitValue(), observation);
                System.out.print(observation);
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
            }
            assertTrue(sessions(serve).readSession(sid).isEmpty(), "로그아웃 시 세션이 Valkey에서 삭제된다");
            var scenario = new LeaguePredictionScenario(serve, sql);
            scenario.open();
            leagueBrowser(origin, pin, scenario, "place");
            scenario.finish();
            leagueBrowser(origin, pin, scenario, "receipts");
        }
        assertEquals("격리 브라우저 팬", sql.queryForObject(
                "SELECT nickname FROM members WHERE member_id=?", String.class, member.value()));
        assertEquals(BigInteger.ZERO, sql.queryForObject(
                "SELECT balance FROM point_wallets WHERE member_id=?", BigInteger.class, member.value()));
        assertEquals(List.of("1", "999"), sql.queryForList("""
                SELECT stake_points FROM predictions WHERE member_id=? ORDER BY fixture_id
                """, String.class, member.value()));
        assertEquals(List.of("1000", "-1", "-999"), sql.queryForList("""
                SELECT delta_points FROM point_entries WHERE member_id=? ORDER BY entry_id
                """, String.class, member.value()));
        assertEquals(BigInteger.valueOf(60), sql.queryForObject(
                "SELECT balance FROM point_wallets WHERE member_id=?", BigInteger.class, assisted.value()));
        assertEquals(List.of("1000", "-990", "50"), sql.queryForList("""
                SELECT delta_points FROM point_entries WHERE member_id=? ORDER BY entry_id
                """, String.class, assisted.value()));
    }

    private static void seedSettledLoss(Instant kickoff, MemberId operator, MemberId member) {
        long fixture = 9023;
        seedChromeFixture(fixture, 9042, kickoff, operator);
        var closed = LocalDateTime.ofInstant(kickoff.minusSeconds(300), ZoneOffset.UTC);
        var decided = LocalDateTime.ofInstant(kickoff.plusSeconds(7_200), ZoneOffset.UTC);
        sql.update("UPDATE fixtures SET phase='FINISHED' WHERE fixture_id=?", fixture);
        var published = closed.minusMinutes(10);
        sql.update("""
                UPDATE fixture_markets SET quote_checked_at_utc=?, published_at_utc=?, closed_at_utc=?
                WHERE fixture_id=?
                """, published, published, closed, fixture);
        sql.update("""
                UPDATE prediction_rounds SET closed_at_utc=?, decided_at_utc=?, reason='NORMAL',
                    snapshot=JSON_OBJECT('odds',JSON_OBJECT('HOME','2.55','DRAW','3.20','AWAY','2.80'),
                                         'availability','OPEN','basis','REGULATION')
                WHERE fixture_id=? AND round_no=1
                """, closed, decided, fixture);
        sql.update("""
                INSERT INTO fixture_results (fixture_id,decision,reason,winner,score_home,score_away,decided_at_utc,evidence)
                VALUES (?,'FINAL','NORMAL','AWAY',0,1,?,JSON_OBJECT())
                """, fixture, decided);
        sql.update("""
                INSERT INTO predictions (member_id,fixture_id,round_no,selection_rule,picked_side,stake_points,status,
                                         placed_at_utc,settled_at_utc,settled_points)
                VALUES (?,?,1,'THREE_WAY','HOME',990,'LOST',DATE_SUB(?,INTERVAL 1 HOUR),?,0)
                """, member.value(), fixture, closed, decided);
        sql.update("""
                INSERT INTO point_entries (member_id,prediction_id,entry_kind,delta_points,created_at_utc)
                SELECT member_id,prediction_id,'STAKE',-stake_points,placed_at_utc
                FROM predictions WHERE member_id=? AND fixture_id=?
                """, member.value(), fixture);
        sql.update("UPDATE point_wallets SET balance=10 WHERE member_id=?", member.value());
    }

    private static void leagueBrowser(String origin, String pin, LeaguePredictionScenario scenario, String phase) throws Exception {
        var process = new ProcessBuilder("node", "src/test/frontend/serve-leagues.mjs").redirectErrorStream(true).start();
        try {
            try (var stdin = process.getOutputStream()) {
                JSON.writeValue(stdin, Map.of("origin", origin, "pin", pin, "sid", scenario.sid, "phase", phase,
                        "fanBalance", scenario.fanBalance(),
                        "date", scenario.games.getFirst().start().atZone(ZoneId.of("Asia/Seoul")).toLocalDate().toString(),
                        "games", scenario.games.stream().map(g -> Map.of("league", g.league(), "id", g.id().value().toString(),
                                "side", g.fanSide().name(), "score", g.ending().home() + " : " + g.ending().away(),
                                "payout", g.fanPayout())).toList()));
            }
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "NBA·NFL·NHL 브라우저 제한 시간 초과");
            var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, process.exitValue(), output);
            System.out.print(output);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static void seedChromeFixture(long fixture, long away, Instant kickoff, MemberId member) {
        var startsAt = LocalDateTime.ofInstant(kickoff, ZoneOffset.UTC);
        sql.update("""
                INSERT INTO fixtures(fixture_id,league_id,sport_code,season_key,home_team_id,away_team_id,
                    starts_at_utc,phase,schedule_obs_utc,origin,manual_revision)
                SELECT ?,league_id,'soccer','browser',9041,?,?,'SCHEDULED',UTC_TIMESTAMP(6),'MANUAL',1
                FROM leagues WHERE src_league_id='3037'
                """, fixture, away, startsAt);
        sql.update("""
                INSERT INTO prediction_rounds(fixture_id,round_no,base_starts_at_utc,created_at_utc,opens_at_utc)
                VALUES(?,1,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """, fixture, startsAt);
        sql.update("""
                INSERT INTO fixture_markets(fixture_id,round_no,selection_rule,result_basis,closes_at_utc,
                    availability,home_odds,draw_odds,away_odds,quote_checked_at_utc,published_at_utc,odds_source,
                    manual_odds_operator_member_id,manual_odds_command_id)
                VALUES(?,1,'THREE_WAY','REGULATION',?,'OPEN',2.55,3.20,2.80,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),'MANUAL',
                    ?,UUID_TO_BIN(UUID()))
                """, fixture, startsAt.minusMinutes(5), member.value());
        sql.update("INSERT INTO fixture_tracking(fixture_id) VALUES (?)", fixture);
    }

    @Test
    void memberEndpointsKeepTheCommonProblemContractForInternalAndWriterFailures() throws Exception {
        String missingSid = "session-without-member";
        var missing = new MemberId(BigInteger.valueOf(99_999));
        assertTrue(sessions(appA).createSessionIfAbsent(missingSid, new SessionPrincipal(missing, "missing-tkn")));
        for (String path : List.of("/api/v1/me", "/api/v1/me/wallet")) {
            var response = send(get(appB, path, "__Host-session=" + missingSid));
            requireProblem(response, 500, "INTERNAL_ERROR");
            assertFalse(response.body().contains(missing.value().toString()));
            assertFalse(response.body().contains("IllegalStateException"));
        }

        String sid = login(authorize(appA, "google", null), "db-failure", null);
        var member = sessions(appA).readSession(sid).orElseThrow().memberId();
        sql.update("UPDATE members SET is_operator=TRUE WHERE member_id=?", member.value());
        assertPrivateSuccess(send(get(appB, "/api/v1/ops/holds", "__Host-session=" + sid)));
        var admin = new JdbcTemplate(new DriverManagerDataSource(mysql.getJdbcUrl(), "root", mysql.getPassword()));
        admin.execute("ALTER USER 'test'@'%' ACCOUNT LOCK");
        try {
            appB.getBean(HikariDataSource.class).getHikariPoolMXBean().softEvictConnections();
            requireProblem(send(get(appB, "/api/v1/me/wallet", "__Host-session=" + sid)), 503, "DB_UNAVAILABLE");
            requireProblem(send(get(appB, "/api/v1/ops/holds", "__Host-session=" + sid)), 503, "DB_UNAVAILABLE");
        } finally {
            admin.execute("ALTER USER 'test'@'%' ACCOUNT UNLOCK");
        }
        assertEquals("1000", JSON.readTree(memberGet("/api/v1/me/wallet", sid).body()).path("balance").stringValue());
    }

    private static HttpResponse<String> memberGet(String path, String sid) throws Exception {
        var response = send(get(appB, path, "__Host-session=" + sid));
        assertPrivateSuccess(response);
        return response;
    }

    private static void assertPrivateSuccess(HttpResponse<String> response) {
        assertEquals(200, response.statusCode(), response.body());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
    }

    private static HttpResponse<String> patch(String sid, String origin, String csrfToken, String body) throws Exception {
        return send(HttpRequest.newBuilder(uri(appB, "/api/v1/me")).timeout(Duration.ofSeconds(10))
                .header("Cookie", "__Host-session=" + sid).header("Origin", origin).header("X-CSRF-Token", csrfToken)
                .header("Content-Type", "application/json").method("PATCH", HttpRequest.BodyPublishers.ofString(body)).build());
    }

    private static ConfigurableApplicationContext app(ClientRegistrationRepository registrations, int port, String... overrides) {
        var application = new SpringApplication(PickoffApplication.class);
        application.setAdditionalProfiles("contract");
        application.addInitializers(context -> ((GenericApplicationContext) context)
                .registerBean("stubProviderRegistrations", ClientRegistrationRepository.class, () -> registrations,
                        definition -> definition.setPrimary(true)));
        var args = new ArrayList<>(List.of("--server.port=" + port, "--spring.jmx.enabled=false",
                "--spring.datasource.url=" + mysql.getJdbcUrl(), "--spring.datasource.username=" + mysql.getUsername(),
                "--spring.datasource.password=" + mysql.getPassword(), "--spring.data.redis.host=" + valkey.getHost(),
                "--spring.data.redis.port=" + valkey.getMappedPort(6379), "--spring.data.redis.username=member-app",
                "--spring.data.redis.password=" + REDIS_PASSWORD, "--spring.data.redis.ssl.enabled=false"));
        args.addAll(List.of(overrides));
        return application.run(args.toArray(String[]::new));
    }

    private static ClientRegistration registration(String id, String issuer, ClientAuthenticationMethod method) {
        String base = "http://127.0.0.1:" + provider.getAddress().getPort();
        return ClientRegistration.withRegistrationId(id).clientId(id + "-id").clientSecret(id + "-secret")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).clientAuthenticationMethod(method)
                .scope("openid").authorizationUri(base + "/authorize/" + id).tokenUri(base + "/token/" + id)
                .jwkSetUri(base + "/keys/" + id).issuerUri(issuer)
                .redirectUri(ORIGIN + "/api/v1/auth/" + id + "/callback").build();
    }

    private static Flow authorize(ConfigurableApplicationContext app, String registration, String binding) throws Exception {
        var response = send(get(app, "/api/v1/auth/" + registration + "/authorize", binding == null ? null : "__Host-oauth=" + binding));
        assertEquals(302, response.statusCode());
        URI location = URI.create(response.headers().firstValue("Location").orElseThrow());
        assertEquals("/authorize/" + registration, location.getPath());
        var query = fields(location.getRawQuery());
        assertEquals(registration + "-id", query.get("client_id"));
        assertEquals("code", query.get("response_type"));
        assertEquals("openid", query.get("scope"));
        assertEquals("S256", query.get("code_challenge_method"));
        assertEquals(ORIGIN + "/api/v1/auth/" + registration + "/callback", query.get("redirect_uri"));
        assertEquals(43, query.get("nonce").length());
        assertEquals(43, query.get("state").length());
        return new Flow(registration, cookie(response, "__Host-oauth"), query.get("state"),
                query.get("nonce"), query.get("code_challenge"));
    }

    private static HttpRequest callback(ConfigurableApplicationContext app, Flow flow, String registration,
                                        String binding, String code) {
        return get(app, "/api/v1/auth/" + registration + "/callback?state=" + flow.state() + "&code=" + code,
                "__Host-oauth=" + binding);
    }

    private static String login(Flow flow, String subject, String previousSid) throws Exception {
        boolean google = flow.registration().equals("google");
        String code = signedReply(claims(flow, google ? GOOGLE_ISSUER : KAKAO_ISSUER,
                flow.registration() + "-id", subject), google ? googleKey : kakaoKey);
        String cookies = "__Host-oauth=" + flow.binding() + (previousSid == null ? "" : "; __Host-session=" + previousSid);
        var response = send(get(appB, "/api/v1/auth/" + flow.registration() + "/callback?state="
                + flow.state() + "&code=" + code, cookies));
        assertEquals(303, response.statusCode(), response.body());
        requireTokenPost(flow, code, flow.registration());
        return cookie(response, "__Host-session");
    }

    private static HttpResponse<String> logout(String sid, String csrfToken) throws Exception {
        var request = HttpRequest.newBuilder(uri(appB, "/api/v1/auth/logout")).timeout(Duration.ofSeconds(10))
                .header("Cookie", "__Host-session=" + sid).header("Origin", ORIGIN);
        if (csrfToken != null) request.header("X-CSRF-Token", csrfToken);
        return send(request.POST(HttpRequest.BodyPublishers.noBody()).build());
    }

    private static HttpRequest get(ConfigurableApplicationContext app, String path, String cookies) {
        var request = HttpRequest.newBuilder(uri(app, path)).timeout(Duration.ofSeconds(10));
        if (cookies != null) request.header("Cookie", cookies);
        return request.GET().build();
    }

    private static URI uri(ConfigurableApplicationContext app, String path) {
        return URI.create("http://127.0.0.1:" + app.getEnvironment().getRequiredProperty("local.server.port") + path);
    }

    private static HttpResponse<String> send(HttpRequest request) throws Exception {
        return browser.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static String cookie(HttpResponse<String> response, String name) {
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        String header = response.headers().firstValue("Set-Cookie").orElseThrow();
        var cookie = HttpCookie.parse(header).getFirst();
        assertEquals(name, cookie.getName());
        assertEquals("/", cookie.getPath());
        assertTrue(cookie.getSecure());
        assertTrue(cookie.isHttpOnly());
        assertNull(cookie.getDomain());
        assertTrue(header.contains("SameSite=Lax"));
        return cookie.getValue();
    }

    private static void requireProblem(HttpResponse<String> response, int status, String code) {
        assertEquals(status, response.statusCode(), response.body());
        var problem = JSON.readTree(response.body());
        assertEquals(Set.of("type", "title", "status", "code", "requestId"), problem.propertyNames());
        assertEquals(code, problem.path("code").stringValue());
        assertEquals(status, problem.path("status").intValue());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
        assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("application/problem+json"));
        assertEquals(problem.path("requestId").stringValue(), response.headers().firstValue("X-Request-Id").orElseThrow());
        assertTrue(response.headers().allValues("Set-Cookie").isEmpty());
        if (status == 503) assertEquals("1", response.headers().firstValue("Retry-After").orElseThrow());
    }

    private static SessionRepository sessions(ConfigurableApplicationContext app) {
        return app.getBean(SessionRepository.class);
    }

    private static int countMembers(String subject) {
        return sql.queryForObject("SELECT COUNT(*) FROM members WHERE oidc_subject=?", Integer.class, subject);
    }

    private static void assertSignup(String subject) {
        assertEquals(1, countMembers(subject));
        assertEquals(BigInteger.valueOf(1000), sql.queryForObject("""
                SELECT w.balance FROM point_wallets w JOIN members m USING (member_id) WHERE m.oidc_subject=?
                """, BigInteger.class, subject));
        assertEquals(List.of("1000"), sql.queryForList("""
                SELECT e.delta_points FROM point_entries e JOIN members m USING (member_id)
                WHERE m.oidc_subject=? AND e.entry_kind='SIGNUP'
                """, String.class, subject));
    }

    private static void redisCommand(String... command) throws Exception {
        String[] auth = {"valkey-cli", "--no-auth-warning", "-a", REDIS_PASSWORD};
        String[] request = java.util.Arrays.copyOf(auth, auth.length + command.length);
        System.arraycopy(command, 0, request, auth.length, command.length);
        var result = valkey.execInContainer(request);
        assertEquals(0, result.getExitCode(), result.getStderr());
        assertEquals("OK", result.getStdout().strip());
    }

    private static JWTClaimsSet.Builder claims(Flow flow, String issuer, String audience, String subject) {
        Instant now = Instant.now();
        return new JWTClaimsSet.Builder().issuer(issuer).audience(audience).subject(subject)
                .issueTime(Date.from(now.minusSeconds(2))).expirationTime(Date.from(now.plusSeconds(120)))
                .claim("nonce", flow.nonce());
    }

    private static RSAKey signingKey() throws Exception {
        return new RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString()).generate();
    }

    private static String signedReply(JWTClaimsSet.Builder claims, RSAKey key) throws Exception {
        return signedReply(claims, key, key.getKeyID());
    }

    private static String signedReply(JWTClaimsSet.Builder claims, RSAKey key, String kid) throws Exception {
        var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).type(JOSEObjectType.JWT).keyID(kid).build(),
                claims.build());
        token.sign(new RSASSASigner(key));
        return reply(200, token.serialize());
    }

    private static String reply(int status, String token) {
        String code = UUID.randomUUID().toString();
        replies.put(code, new TokenReply(status, token));
        return code;
    }

    private static void token(HttpExchange exchange) throws IOException {
        var form = fields(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        String code = form.get("code");
        if (code == null || !replies.containsKey(code)) {
            respond(exchange, 400, "{}");
            return;
        }
        var current = exchanges.compute(code, (ignored, previous) -> new TokenRequest(exchange.getRequestMethod(),
                exchange.getRequestURI().getPath(), exchange.getRequestHeaders().getFirst("Authorization"),
                form, previous == null ? 1 : previous.calls() + 1));
        var reply = replies.get(code);
        var response = JSON.createObjectNode().put("access_token", "test-access-token").put("token_type", "Bearer")
                .put("expires_in", 120);
        if (reply.token() != null) response.put("id_token", reply.token());
        respond(exchange, current.calls() == 1 ? reply.status() : 400, response.toString());
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        try (exchange) {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    private static void requireTokenPost(Flow flow, String code, String registration) throws Exception {
        var request = exchanges.get(code);
        assertEquals(1, request.calls());
        assertEquals("POST", request.method());
        assertEquals("/token/" + registration, request.path());
        assertEquals("authorization_code", request.form().get("grant_type"));
        assertEquals(ORIGIN + "/api/v1/auth/" + registration + "/callback", request.form().get("redirect_uri"));
        assertEquals(flow.challenge(), Base64.getUrlEncoder().withoutPadding()
                .encodeToString(digest(request.form().get("code_verifier"))));
        if ("google".equals(registration)) {
            assertEquals("Basic " + Base64.getEncoder().encodeToString("google-id:google-secret".getBytes(StandardCharsets.UTF_8)),
                    request.authorization());
            assertFalse(request.form().containsKey("client_secret"));
        } else {
            assertNull(request.authorization());
            assertEquals("kakao-id", request.form().get("client_id"));
            assertEquals("kakao-secret", request.form().get("client_secret"));
        }
    }

    private static Map<String, String> fields(String urlEncoded) {
        var values = new HashMap<String, String>();
        for (String entry : urlEncoded.split("&")) {
            String[] pair = entry.split("=", 2);
            values.put(URLDecoder.decode(pair[0], StandardCharsets.UTF_8), URLDecoder.decode(pair[1], StandardCharsets.UTF_8));
        }
        return values;
    }

    private static byte[] digest(String value) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
    }

    private record Flow(String registration, String binding, String state, String nonce, String challenge) {}

    private record TokenReply(int status, String token) {}

    private record TokenRequest(String method, String path, String authorization, Map<String, String> form, int calls) {}
}
