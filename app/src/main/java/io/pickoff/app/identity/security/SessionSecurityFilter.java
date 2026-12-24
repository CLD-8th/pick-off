package io.pickoff.app.identity.security;

import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.identity.repository.SessionRepository;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.web.util.WebUtils;
import org.springframework.web.filter.OncePerRequestFilter;

/** 실행 구성에서 STATELESS 보안 체인 안에 한 번 등록한다. */
public class SessionSecurityFilter extends OncePerRequestFilter {
    private final SessionRepository sessions;
    private final SessionSecurityErrors errors;
    private final URI publicOrigin;

    public SessionSecurityFilter(SessionRepository sessions, SessionSecurityErrors errors, URI publicOrigin) {
        this.sessions = sessions;
        this.errors = errors;
        this.publicOrigin = publicOrigin;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        var cookie = WebUtils.getCookie(request, "__Host-session");
        Optional<SessionPrincipal> session;
        try {
            session = cookie == null ? Optional.empty() : sessions.readSession(cookie.getValue());
        } catch (DataAccessException unavailable) {
            errors.sessionUnavailable(request, response);
            return;
        }
        if (session.isEmpty()) {
            // The chain permits an already logged-out POST and requires authentication for private routes.
            chain.doFilter(request, response);
            return;
        }
        var principal = session.get();
        if (CsrfFilter.DEFAULT_CSRF_MATCHER.matches(request)) {
            var token = singleHeader(request, "X-CSRF-Token");
            if (!sameOrigin(singleHeader(request, HttpHeaders.ORIGIN)) || token == null ||
                    !MessageDigest.isEqual(principal.csrfToken().getBytes(StandardCharsets.UTF_8),
                            token.getBytes(StandardCharsets.UTF_8))) {
                errors.invalidCsrf(request, response);
                return;
            }
        }
        var previous = SecurityContextHolder.getContext();
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
        SecurityContextHolder.setContext(context);
        try {
            chain.doFilter(request, response);
        } finally {
            SecurityContextHolder.setContext(previous);
        }
    }

    private static String singleHeader(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        if (!values.hasMoreElements()) return null;
        var value = values.nextElement();
        return values.hasMoreElements() ? null : value;
    }

    private boolean sameOrigin(String value) {
        if (value == null) return false;
        try {
            var origin = URI.create(value);
            return "https".equalsIgnoreCase(origin.getScheme()) && publicOrigin.getHost().equalsIgnoreCase(origin.getHost())
                    && port(origin) == port(publicOrigin) && origin.getRawUserInfo() == null
                    && origin.getRawPath().isEmpty() && origin.getRawQuery() == null && origin.getRawFragment() == null;
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private static int port(URI origin) {
        return origin.getPort() == -1 ? 443 : origin.getPort();
    }
}
