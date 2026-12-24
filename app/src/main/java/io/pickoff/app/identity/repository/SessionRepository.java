package io.pickoff.app.identity.repository;

import io.pickoff.app.common.auth.SessionPrincipal;
import io.pickoff.app.common.cache.CacheEpochProperties;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.identity.LoginState;
import io.pickoff.app.identity.OidcProvider;
import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;

@Repository
public class SessionRepository {
    private static final DefaultRedisScript<List> READ_SESSION = new DefaultRedisScript<>("""
            local session = redis.call('HMGET', KEYS[1], 'member_id', 'csrf', 'absolute_exp')
            local expiry = tonumber(session[3] or '')
            if not expiry or expiry ~= math.floor(expiry) or not session[1] or not session[2] then return false end
            local remaining = expiry - tonumber(redis.call('TIME')[1])
            if remaining <= 0 then redis.call('DEL', KEYS[1]); return false end
            redis.call('EXPIRE', KEYS[1], math.min(1800, remaining))
            return {session[1], session[2]}
            """, List.class);
    private static final DefaultRedisScript<Boolean> CREATE_SESSION = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[1]) ~= 0 then return false end
            local expiry = tonumber(redis.call('TIME')[1]) + 43200
            redis.call('HSET', KEYS[1], 'member_id', ARGV[1], 'csrf', ARGV[2], 'absolute_exp', expiry)
            redis.call('EXPIRE', KEYS[1], 1800)
            return true
            """, Boolean.class);
    private static final DefaultRedisScript<Boolean> SAVE_STATE = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[1]) ~= 0 then return false end
            redis.call('HSET', KEYS[1], 'binding', ARGV[1], 'provider', ARGV[2], 'callback_uri', ARGV[3],
                       'issuer', ARGV[4], 'nonce', ARGV[5], 'verifier', ARGV[6])
            redis.call('EXPIRE', KEYS[1], 300)
            return true
            """, Boolean.class);
    private static final DefaultRedisScript<List> CONSUME_STATE = new DefaultRedisScript<>("""
            local binding = redis.call('HMGET', KEYS[1], 'binding', 'provider', 'callback_uri')
            if binding[1] ~= ARGV[1] or binding[2] ~= ARGV[2] or binding[3] ~= ARGV[3] then return false end
            local flow = redis.call('HMGET', KEYS[1], 'issuer', 'nonce', 'verifier')
            redis.call('DEL', KEYS[1])
            return flow
            """, List.class);
    private final StringRedisTemplate redis;
    private final CacheEpochProperties epochs;

    public SessionRepository(StringRedisTemplate redis, CacheEpochProperties epochs) {
        this.redis = redis;
        this.epochs = epochs;
    }

    public boolean saveStateIfAbsent(String state, String browserBinding, LoginState flow) {
        return Boolean.TRUE.equals(redis.execute(SAVE_STATE, List.of(stateKey(state)),
                hash(browserBinding), flow.provider().registrationId(), flow.callbackUri().toString(),
                flow.issuer(), flow.nonce(), flow.pkceVerifier()));
    }

    public Optional<LoginState> consumeState(String state, String browserBinding, OidcProvider provider, URI callbackUri) {
        List<?> fields = redis.execute(CONSUME_STATE, List.of(stateKey(state)),
                hash(browserBinding), provider.registrationId(), callbackUri.toString());
        if (fields == null || fields.size() != 3 || !(fields.get(0) instanceof String issuer) || issuer.isBlank()
                || !(fields.get(1) instanceof String nonce) || nonce.isBlank()
                || !(fields.get(2) instanceof String verifier) || verifier.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new LoginState(provider, issuer, callbackUri, nonce, verifier));
    }

    public boolean createSessionIfAbsent(String sid, SessionPrincipal principal) {
        return Boolean.TRUE.equals(redis.execute(CREATE_SESSION, List.of(sessionKey(sid)),
                principal.memberId().value().toString(), principal.csrfToken()));
    }

    public Optional<SessionPrincipal> readSession(String sid) {
        List<?> fields = redis.execute(READ_SESSION, List.of(sessionKey(sid)));
        if (fields == null || fields.size() != 2 || !(fields.get(0) instanceof String member)
                || !(fields.get(1) instanceof String csrf) || csrf.isBlank() || !member.matches("[1-9][0-9]{0,19}")) {
            return Optional.empty();
        }
        var id = new BigInteger(member);
        return id.bitLength() <= 64 ? Optional.of(new SessionPrincipal(new MemberId(id), csrf)) : Optional.empty();
    }

    private String stateKey(String state) {
        return "auth:" + epochs.authEpoch() + ":oidc:" + hash(state);
    }

    private String sessionKey(String sid) {
        return "auth:" + epochs.authEpoch() + ":session:" + hash(sid);
    }

    private static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    public void deleteSession(String sid) {
        if (redis.delete(sessionKey(sid)) == null) {
            throw new DataAccessResourceFailureException("회원 세션 삭제 결과를 확인할 수 없습니다");
        }
    }
}
