package io.pickoff.app.identity.client;

import com.nimbusds.jose.RemoteKeySourceException;
import io.pickoff.app.identity.LoginState;
import io.pickoff.app.identity.OidcProvider;
import io.pickoff.app.identity.VerifiedSubject;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.Timeout;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.http.converter.FormHttpMessageConverter;
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest;
import org.springframework.security.oauth2.client.endpoint.RestClientAuthorizationCodeTokenResponseClient;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationExchange;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationResponse;
import org.springframework.security.oauth2.core.endpoint.PkceParameterNames;
import org.springframework.security.oauth2.core.http.converter.OAuth2AccessTokenResponseHttpMessageConverter;
import org.springframework.security.oauth2.core.oidc.endpoint.OidcParameterNames;
import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.MappedJwtClaimSetConverter;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.server.ResponseStatusException;

@Component
public class OidcClient {
    private final ClientRegistrationRepository registrations;
    private final CloseableHttpClient transport;
    private final HttpComponentsClientHttpRequestFactory requests;
    private final RestClientAuthorizationCodeTokenResponseClient tokenExchange = new RestClientAuthorizationCodeTokenResponseClient();
    private final ConcurrentMap<OidcProvider, NimbusJwtDecoder> decoders = new ConcurrentHashMap<>();

    public OidcClient(ClientRegistrationRepository registrations) {
        this.registrations = registrations;
        var timeout = Timeout.ofSeconds(3);
        var connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(timeout).build())
                .setDefaultTlsConfig(TlsConfig.custom().setHandshakeTimeout(timeout).build())
                .build();
        transport = HttpClients.custom().setConnectionManager(connections)
                .setDefaultRequestConfig(RequestConfig.custom().setAuthenticationEnabled(false)
                        .setConnectionRequestTimeout(timeout).setResponseTimeout(timeout).build())
                .disableAutomaticRetries().disableRedirectHandling().disableCookieManagement()
                .build();
        requests = new HttpComponentsClientHttpRequestFactory(transport);
        tokenExchange.setRestClient(RestClient.builder().requestFactory(requests)
                .configureMessageConverters(converters -> {
                    converters.addCustomConverter(new FormHttpMessageConverter());
                    converters.addCustomConverter(new OAuth2AccessTokenResponseHttpMessageConverter());
                })
                .defaultStatusHandler(status -> !status.is2xxSuccessful(), (request, response) -> {
                    throw providerUnavailable();
                })
                .build());
    }

    public Registration registration(OidcProvider provider) {
        var client = client(provider);
        return new Registration(client.getProviderDetails().getIssuerUri(), URI.create(client.getRedirectUri()));
    }

    public URI authorizationUri(OidcProvider provider, String state, String nonce, String codeChallenge) {
        var request = authorizationRequest(client(provider)).state(state)
                .additionalParameters(Map.of(OidcParameterNames.NONCE, nonce,
                        PkceParameterNames.CODE_CHALLENGE, codeChallenge,
                        PkceParameterNames.CODE_CHALLENGE_METHOD, "S256"))
                .build();
        return URI.create(request.getAuthorizationRequestUri());
    }

    public VerifiedSubject exchangeAndVerify(String code, LoginState flow) {
        var client = client(flow.provider());
        if (!client.getRedirectUri().equals(flow.callbackUri().toString())
                || !client.getProviderDetails().getIssuerUri().equals(flow.issuer())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "OAUTH_STATE_INVALID");
        }
        var request = authorizationRequest(client)
                .attributes(attributes -> attributes.put(PkceParameterNames.CODE_VERIFIER, flow.pkceVerifier()))
                .build();
        var response = OAuth2AuthorizationResponse.success(code).redirectUri(client.getRedirectUri()).build();
        var grant = new OAuth2AuthorizationCodeGrantRequest(client, new OAuth2AuthorizationExchange(request, response));
        Object idToken;
        try {
            idToken = tokenExchange.getTokenResponse(grant).getAdditionalParameters().get(OidcParameterNames.ID_TOKEN);
        } catch (OAuth2AuthorizationException unavailable) {
            throw providerUnavailable();
        }
        if (!(idToken instanceof String token) || token.isBlank()) {
            throw invalidToken();
        }
        Jwt jwt;
        try {
            jwt = decoders.computeIfAbsent(flow.provider(), provider -> decoder(client)).decode(token);
        } catch (JwtException invalid) {
            if (invalid.getCause() instanceof RemoteKeySourceException) {
                throw providerUnavailable();
            }
            throw invalidToken();
        }
        return verifyClaims(jwt, flow, client.getClientId());
    }

    private ClientRegistration client(OidcProvider provider) {
        var client = registrations.findByRegistrationId(provider.registrationId());
        if (client == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "PROVIDER_DISABLED");
        }
        return client;
    }

    private static OAuth2AuthorizationRequest.Builder authorizationRequest(ClientRegistration client) {
        return OAuth2AuthorizationRequest.authorizationCode().authorizationUri(client.getProviderDetails().getAuthorizationUri())
                .clientId(client.getClientId()).redirectUri(client.getRedirectUri()).scope("openid");
    }

    private NimbusJwtDecoder decoder(ClientRegistration client) {
        var decoder = NimbusJwtDecoder.withJwkSetUri(client.getProviderDetails().getJwkSetUri())
                .jwsAlgorithm(SignatureAlgorithm.RS256)
                .restOperations(new RestTemplate(requests))
                .build();
        var converter = MappedJwtClaimSetConverter.withDefaults(Map.of(JwtClaimNames.ISS, issuer -> issuer));
        decoder.setClaimSetConverter(claims -> {
            // Spring의 기본 변환기는 iat가 빠지면 exp를 기준으로 값을 채운다.
            if (claims.get(JwtClaimNames.IAT) == null) {
                throw new BadJwtException("Missing iat");
            }
            return converter.convert(claims);
        });
        return decoder;
    }

    private static VerifiedSubject verifyClaims(Jwt jwt, LoginState flow, String clientId) {
        var claims = jwt.getClaims();
        List<String> audience = jwt.getAudience();
        Object azp = claims.get("azp");
        Instant now = Instant.now();
        Instant expires = jwt.getExpiresAt();
        Instant issued = jwt.getIssuedAt();
        if (!(claims.get(JwtClaimNames.ISS) instanceof String issuer)
                || !(flow.issuer().equals(issuer) || flow.provider() == OidcProvider.GOOGLE && "accounts.google.com".equals(issuer))
                || !List.of(clientId).equals(audience) || (azp != null && !clientId.equals(azp))
                || expires == null || issued == null || !expires.isAfter(now) || issued.isAfter(now)
                || !flow.nonce().equals(claims.get(OidcParameterNames.NONCE))
                || !(claims.get(JwtClaimNames.SUB) instanceof String subject) || subject.isBlank()
                || subject.length() > 255 || !StandardCharsets.US_ASCII.newEncoder().canEncode(subject)) {
            throw invalidToken();
        }
        return new VerifiedSubject(flow.provider(), issuer, subject);
    }

    private static ResponseStatusException providerUnavailable() {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "AUTH_PROVIDER_UNAVAILABLE");
    }

    private static ResponseStatusException invalidToken() {
        return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "OIDC_TOKEN_INVALID");
    }

    @PreDestroy
    public void close() throws IOException {
        transport.close();
    }

    public record Registration(String issuer, URI callbackUri) {}
}
