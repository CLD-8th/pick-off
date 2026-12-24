package io.pickoff.app.runtime.serve;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.function.Supplier;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;
import org.springframework.stereotype.Component;

@Component
public class InternalProbeAuthorization implements AuthorizationManager<RequestAuthorizationContext> {
    private static final String SCHEME = "Bearer ";
    private final byte[] expectedToken;

    public InternalProbeAuthorization(ServeProperties settings) {
        expectedToken = settings.internalProbeToken().getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public AuthorizationResult authorize(Supplier<? extends Authentication> authentication, RequestAuthorizationContext context) {
        var headers = context.getRequest().getHeaders(HttpHeaders.AUTHORIZATION);
        if (!headers.hasMoreElements()) return new AuthorizationDecision(false);
        String header = headers.nextElement();
        if (headers.hasMoreElements() || !header.regionMatches(true, 0, SCHEME, 0, SCHEME.length())) {
            return new AuthorizationDecision(false);
        }
        int start = SCHEME.length();
        while (start < header.length() && header.charAt(start) == ' ') start++;
        byte[] supplied = header.substring(start).getBytes(StandardCharsets.UTF_8);
        return new AuthorizationDecision(MessageDigest.isEqual(expectedToken, supplied));
    }
}
