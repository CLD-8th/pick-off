package io.pickoff.app.identity;

/** 등록된 공급자의 ID 토큰 검증을 마친 원본 iss·sub. */
public record VerifiedSubject(OidcProvider provider, String issuer, String subject) {
    @Override
    public String toString() {
        return "VerifiedSubject[provider=" + provider + "]";
    }
}
