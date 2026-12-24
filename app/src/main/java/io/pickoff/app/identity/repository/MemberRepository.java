package io.pickoff.app.identity.repository;

import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.identity.VerifiedSubject;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class MemberRepository {
    private final JdbcClient jdbc;

    public MemberRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<MemberId> findBySubject(VerifiedSubject subject) {
        byte[] subjectBytes = utf8(subject.subject());
        JdbcClient.StatementSpec lookup = switch (subject.provider()) {
            case GOOGLE -> jdbc.sql("SELECT member_id FROM members WHERE google_subject = :subject");
            case KAKAO -> jdbc.sql("SELECT member_id FROM members WHERE oidc_issuer = :issuer AND oidc_subject = :subject")
                    .param("issuer", utf8(subject.issuer()));
        };
        return lookup.param("subject", subjectBytes)
                .query((row, index) -> new MemberId(row.getBigDecimal("member_id").toBigIntegerExact()))
                .optional();
    }

    public MemberId insert(VerifiedSubject subject) {
        var keys = new GeneratedKeyHolder();
        try {
            jdbc.sql("""
                    INSERT INTO members (oidc_issuer, oidc_subject, nickname, created_at_utc)
                    VALUES (:issuer, :subject, NULL, UTC_TIMESTAMP(6))
                    """).param("issuer", utf8(subject.issuer())).param("subject", utf8(subject.subject()))
                    .update(keys, "member_id");
        } catch (DuplicateKeyException duplicate) {
            if (isIdentityConflict(duplicate)) {
                throw new DuplicateIdentityException(duplicate);
            }
            throw duplicate;
        }
        Number key = keys.getKey();
        if (key == null) {
            throw new IllegalStateException("가입 회원 ID가 생성되지 않았습니다");
        }
        return new MemberId(new BigInteger(key.toString()));
    }

    private static boolean isIdentityConflict(DuplicateKeyException duplicate) {
        if (!(duplicate.getMostSpecificCause() instanceof SQLException sql) || sql.getErrorCode() != 1062) {
            return false;
        }
        String message = sql.getMessage();
        return message != null && (isKey(message, "uq_member_identity") || isKey(message, "uq_member_google_subject"));
    }

    private static boolean isKey(String message, String key) {
        return message.endsWith(" for key 'members." + key + "'") || message.endsWith(" for key '" + key + "'");
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    public Optional<MemberRow> findProfile(MemberId memberId) {
        return jdbc.sql("SELECT member_id, nickname, is_operator FROM members WHERE member_id = :memberId")
                .param("memberId", memberId.value())
                .query((row, index) -> new MemberRow(new MemberId(row.getBigDecimal("member_id").toBigIntegerExact()),
                        row.getString("nickname"), row.getBoolean("is_operator"))).optional();
    }

    public void updateNickname(MemberId memberId, @Nullable String nickname) {
        int changed = jdbc.sql("UPDATE members SET nickname = :nickname WHERE member_id = :memberId")
                .param("nickname", nickname, Types.VARCHAR).param("memberId", memberId.value()).update();
        if (changed == 0 && findProfile(memberId).isEmpty()) {
            throw new IllegalStateException("세션 회원의 프로필이 없습니다");
        }
    }

    public record MemberRow(MemberId memberId, @Nullable String nickname, boolean isOperator) {}

    public static final class DuplicateIdentityException extends RuntimeException {
        private DuplicateIdentityException(DuplicateKeyException duplicate) {
            super("이미 가입한 OIDC 주체입니다", duplicate);
        }
    }
}
