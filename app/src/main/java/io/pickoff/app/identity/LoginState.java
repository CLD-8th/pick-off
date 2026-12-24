package io.pickoff.app.identity;

import java.net.URI;

/** 로그인 시작 시 서버에 보관했다가 브라우저 바인딩을 확인한 콜백에서 한 번 소비한다. */
public record LoginState(OidcProvider provider, String issuer, URI callbackUri, String nonce, String pkceVerifier) {
    @Override
    public String toString() {
        return "LoginState[provider=" + provider + "]";
    }
}
