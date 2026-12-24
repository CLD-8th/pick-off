package io.pickoff.app.identity.service;

import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.identity.LoginState;
import io.pickoff.app.identity.OidcProvider;
import io.pickoff.app.identity.VerifiedSubject;
import io.pickoff.app.identity.client.OidcClient;
import io.pickoff.app.identity.repository.MemberRepository.DuplicateIdentityException;
import io.pickoff.app.identity.repository.SessionRepository;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
public class AuthService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder BASE64_URL = Base64.getUrlEncoder().withoutPadding();
    private static final Pattern RANDOM_TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");

    private final MemberService members;
    private final OidcClient oidc;
    private final SessionRepository sessions;

    public AuthService(MemberService members, OidcClient oidc, SessionRepository sessions) {
        this.members = members;
        this.oidc = oidc;
        this.sessions = sessions;
    }

    public LoginStart authorize(OidcProvider provider, @Nullable String currentBinding) {
        var registration = oidc.registration(provider);
        String binding = isRandomToken(currentBinding) ? currentBinding : randomToken();
        var flow = new LoginState(provider, registration.issuer(), registration.callbackUri(), randomToken(), randomToken());
        String challenge = pkceChallenge(flow.pkceVerifier());
        try {
            String state;
            do {
                state = randomToken();
            } while (!sessions.saveStateIfAbsent(state, binding, flow));
            return new LoginStart(oidc.authorizationUri(provider, state, flow.nonce(), challenge), binding);
        } catch (DataAccessException unavailable) {
            throw authStoreUnavailable();
        }
    }

    public String callback(OidcProvider provider, @Nullable String state, @Nullable String code, @Nullable String error,
                           @Nullable String browserBinding, @Nullable String previousSid) {
        var registration = oidc.registration(provider);
        if (state == null || (code == null) == (error == null)
                || (code != null && code.isBlank()) || (error != null && error.isBlank())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
        }
        if (!isRandomToken(state) || !isRandomToken(browserBinding)) {
            throw invalidState();
        }

        LoginState flow;
        try {
            flow = sessions.consumeState(state, browserBinding, provider, registration.callbackUri())
                    .orElseThrow(AuthService::invalidState);
        } catch (DataAccessException unavailable) {
            throw authStoreUnavailable();
        }
        if (!registration.issuer().equals(flow.issuer()) || !isRandomToken(flow.nonce())
                || !isRandomToken(flow.pkceVerifier())) {
            throw invalidState();
        }
        if (error != null) {
            throw switch (error) {
                case "access_denied" -> new ResponseStatusException(HttpStatus.FORBIDDEN, "LOGIN_DENIED");
                case "server_error", "temporarily_unavailable" ->
                        new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_PROVIDER_UNAVAILABLE");
                default -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
            };
        }

        VerifiedSubject subject = oidc.exchangeAndVerify(code, flow);
        MemberId member = members.findBySubject(subject).orElseGet(() -> registerOrFindConcurrentMember(subject));
        return issueSession(member, previousSid);
    }

    public void logout(@Nullable String sid) {
        if (sid != null && !sid.isEmpty()) {
            try {
                sessions.deleteSession(sid);
            } catch (DataAccessException unavailable) {
                throw authStoreUnavailable();
            }
        }
    }

    private MemberId registerOrFindConcurrentMember(VerifiedSubject subject) {
        try {
            return members.register(subject);
        } catch (DuplicateIdentityException alreadyRegistered) {
            return members.findBySubject(subject).orElseThrow(() -> alreadyRegistered);
        }
    }

    private String issueSession(MemberId member, @Nullable String previousSid) {
        var principal = new SessionPrincipal(member, randomToken());
        try {
            String sid;
            do {
                sid = randomToken();
            } while (sid.equals(previousSid) || !sessions.createSessionIfAbsent(sid, principal));
            if (previousSid != null && !previousSid.isEmpty()) {
                sessions.deleteSession(previousSid);
            }
            return sid;
        } catch (DataAccessException unavailable) {
            throw authStoreUnavailable();
        }
    }

    private static boolean isRandomToken(@Nullable String value) {
        return value != null && RANDOM_TOKEN.matcher(value).matches();
    }

    private static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return BASE64_URL.encodeToString(bytes);
    }

    private static String pkceChallenge(String verifier) {
        try {
            return BASE64_URL.encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(verifier.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private static ResponseStatusException invalidState() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "OAUTH_STATE_INVALID");
    }

    private static ResponseStatusException authStoreUnavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_STORE_UNAVAILABLE");
    }

    public record LoginStart(URI location, String browserBinding) {
        @Override
        public String toString() {
            return "LoginStart[redacted]";
        }
    }
}
