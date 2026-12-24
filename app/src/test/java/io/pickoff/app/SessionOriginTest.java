package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.identity.repository.SessionRepository;
import jakarta.servlet.http.Cookie;
import java.math.BigInteger;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(classes = PickoffApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "pickoff.oidc.public-origin=https://pickoff.test:443/")
@ActiveProfiles("contract")
class SessionOriginTest {
    private static final SessionPrincipal MEMBER = new SessionPrincipal(new MemberId(BigInteger.ONE), "token");
    @Autowired FilterChainProxy security;
    @Autowired org.springframework.web.context.WebApplicationContext context;
    @MockitoBean SessionRepository sessions;

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"null", "https://other.test", "https://pickoff.test:444", "http://pickoff.test",
            "https://pickoff.test/path", "https://pickoff.test?query", "https://user@pickoff.test"})
    void invalidOriginEndsTheAuthenticatedWriteBeforeMvc(String origin) throws Exception {
        var response = send("PUT", "/api/v1/fixtures/1/prediction", origin, "token");
        assertEquals(403, response.getStatus());
        assertTrue(response.getContentAsString().contains("CSRF_INVALID"));
        assertEquals("no-store", response.getHeader("Cache-Control"));
    }

    @Test
    void originAndSessionTokenMustBothMatchOnMemberAndOperatorWrites() throws Exception {
        for (String path : new String[]{"/api/v1/fixtures/1/prediction", "/api/v1/ops/fixtures/1/big-match"}) {
            assertEquals(403, send("PUT", path, "https://pickoff.test", "other").getStatus());
            assertEquals(403, send("PUT", path, "https://pickoff.test", null).getStatus());
            assertEquals(204, send("PUT", path, "https://pickoff.test", "token").getStatus());
        }
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void sessionReadFailureEndsTheRequestAndSafeReadsDoNotNeedCsrf() throws Exception {
        assertEquals(204, send("GET", "/api/v1/me", null, null).getStatus());
        when(sessions.readSession("sid")).thenThrow(new DataAccessResourceFailureException("unavailable"));
        var result = perform("GET", "/api/v1/me", null, null);
        assertEquals(503, result.getStatus());
        assertEquals("1", result.getHeader("Retry-After"));
        assertTrue(result.getContentAsString().contains("AUTH_STORE_UNAVAILABLE"));
    }

    private MockHttpServletResponse send(String method, String path, String origin, String token) throws Exception {
        when(sessions.readSession("sid")).thenReturn(Optional.of(MEMBER));
        return perform(method, path, origin, token);
    }

    private MockHttpServletResponse perform(String method, String path, String origin, String token) throws Exception {
        var request = new MockHttpServletRequest(context.getServletContext(), method, path);
        request.setServletPath(path);
        request.setCookies(new Cookie("__Host-session", "sid"));
        if (origin != null) request.addHeader("Origin", origin);
        if (token != null) request.addHeader("X-CSRF-Token", token);
        var response = new MockHttpServletResponse();
        security.doFilter(request, response, (req, res) -> {
            assertEquals(MEMBER, SecurityContextHolder.getContext().getAuthentication().getPrincipal());
            response.setStatus(204);
        });
        return response;
    }
}
