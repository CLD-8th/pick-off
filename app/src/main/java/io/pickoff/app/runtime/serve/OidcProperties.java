package io.pickoff.app.runtime.serve;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.StringUtils;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("pickoff.oidc")
public record OidcProperties(@NotNull URI publicOrigin, boolean googleEnabled, String googleClientId, String googleClientSecret,
                             @NotBlank String kakaoClientId, @NotBlank String kakaoClientSecret) {
    @AssertTrue(message = "PUBLIC_ORIGIN에는 경로 없는 HTTPS 출처를 지정합니다.")
    public boolean isHttpsOrigin() {
        return publicOrigin != null && "https".equals(publicOrigin.getScheme()) && publicOrigin.getHost() != null
                && publicOrigin.getUserInfo() == null && publicOrigin.getQuery() == null && publicOrigin.getFragment() == null
                && (publicOrigin.getPath().isEmpty() || publicOrigin.getPath().equals("/"));
    }

    @AssertTrue(message = "Google 로그인을 활성화하려면 GOOGLE_CLIENT_ID와 GOOGLE_CLIENT_SECRET이 필요합니다.")
    public boolean isGoogleRegistrationConfigured() {
        return !googleEnabled || (StringUtils.hasText(googleClientId) && StringUtils.hasText(googleClientSecret));
    }

    @Override
    public String toString() {
        return "OidcProperties[redacted]";
    }
}
