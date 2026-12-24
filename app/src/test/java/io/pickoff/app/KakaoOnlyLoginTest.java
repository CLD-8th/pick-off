package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.pickoff.app.identity.repository.SessionRepository;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.json.JsonMapper;

@ActiveProfiles("contract")
@SpringBootTest(classes = PickoffApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"APP_VERSION=preview<2>&", "GOOGLE_LOGIN_ENABLED=false", "pickoff.oidc.google-client-id=", "pickoff.oidc.google-client-secret="})
class KakaoOnlyLoginTest {
    @LocalServerPort int port;
    @Autowired ClientRegistrationRepository registrations;
    @Autowired JsonMapper json;
    @MockitoBean SessionRepository sessions;

    @Test
    void bothHomeUrisOfferKakaoAndKakaoCanStartLogin() throws Exception {
        assertNull(registrations.findByRegistrationId("google"));
        when(sessions.saveStateIfAbsent(anyString(), anyString(), any())).thenReturn(true);
        try (var http = HttpClient.newHttpClient()) {
            for (String path : List.of("/", "/index.html")) {
                var home = get(http, path, "text/html");
                assertEquals(200, home.statusCode());
                assertEquals("text/html;charset=UTF-8", home.headers().firstValue("Content-Type").orElseThrow());
                assertEquals("no-store", home.headers().firstValue("Cache-Control").orElseThrow());
                assertTrue(home.body().contains("/api/v1/auth/kakao/authorize"));
                assertTrue(home.body().contains("카카오 로그인"));
                assertFalse(home.body().contains("/api/v1/auth/google/authorize"));
            }
            var authorize = get(http, "/api/v1/auth/kakao/authorize", "text/html");
            assertEquals(302, authorize.statusCode());
            URI location = URI.create(authorize.headers().firstValue("Location").orElseThrow());
            assertEquals("kauth.kakao.com", location.getHost());
            assertEquals("/oauth/authorize", location.getPath());
            assertTrue(URLDecoder.decode(location.getRawQuery(), StandardCharsets.UTF_8)
                    .contains("redirect_uri=https://app.example.test/api/v1/auth/kakao/callback"));
            assertTrue(authorize.headers().allValues("Set-Cookie").stream().anyMatch(cookie ->
                    cookie.startsWith("__Host-oauth=") && cookie.contains("; Secure") && cookie.contains("; HttpOnly")));
        }
    }

    @Test
    void bothPagesRenderEscapedRuntimeMetadataInTheFooter() throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            for (String path : List.of("/", "/ops")) {
                var response = get(http, path, "text/html");
                assertEquals(200, response.statusCode());
                assertTrue(response.body().contains("<dt>APP_SITE</dt><dd>onprem</dd>"));
                assertTrue(response.body().contains("<dt>APP_VERSION</dt><dd>preview&lt;2&gt;&amp;</dd>"));
            }
        }
    }

    @Test
    void disabledGoogleReturnsHtmlNoticeOrJson404BeforeCreatingOAuthState() throws Exception {
        try (var http = HttpClient.newHttpClient()) {
            for (String action : List.of("/authorize", "/callback", "/callback?state=ignored&code=ignored")) {
                String path = "/api/v1/auth/google" + action;
                var browser = get(http, path, "text/html");
                assertEquals(303, browser.statusCode());
                assertEquals("/?login=unavailable", browser.headers().firstValue("Location").orElseThrow());
                assertEquals("no-store", browser.headers().firstValue("Cache-Control").orElseThrow());
                assertTrue(browser.headers().allValues("Set-Cookie").isEmpty());

                var api = get(http, path, "application/json");
                assertEquals(404, api.statusCode());
                assertEquals("PROVIDER_DISABLED", json.readTree(api.body()).path("code").asString());
                assertTrue(api.headers().allValues("Set-Cookie").isEmpty());
            }
        }
        verifyNoInteractions(sessions);
    }

    private HttpResponse<String> get(HttpClient http, String path, String accept) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(6)).header("Accept", accept).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
