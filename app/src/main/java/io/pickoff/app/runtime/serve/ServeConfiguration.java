package io.pickoff.app.runtime.serve;

import com.zaxxer.hikari.HikariDataSource;
import io.pickoff.app.common.cache.CacheEpochProperties;
import io.pickoff.app.feed.FeedProperties;
import io.pickoff.app.runtime.database.DatabaseRoleAdvisor;
import io.pickoff.app.runtime.database.RoleLimitedDataSource;
import io.pickoff.app.runtime.database.WriterLockRetryAdvisor;
import java.time.Clock;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.PropertySource;
import org.springframework.context.annotation.Role;
import org.springframework.security.config.oauth2.client.CommonOAuth2Provider;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;

@Configuration(proxyBeanMethods = false)
@PropertySource("classpath:serve-runtime.properties")
@EnableConfigurationProperties({ServeProperties.class, OidcProperties.class, FeedProperties.class, CacheEpochProperties.class})
public class ServeConfiguration {
    private static final int WRITE_PROBE_CONNECTIONS = 1;

    @Bean
    Clock workerClock() {
        return Clock.systemUTC();
    }

    @Bean
    @ConfigurationProperties("spring.datasource.hikari")
    HikariDataSource dataSource(DataSourceProperties properties, ServeProperties limits) {
        return new RoleLimitedDataSource(properties, limits);
    }

    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static DatabaseRoleAdvisor databaseRoleAdvisor() {
        return new DatabaseRoleAdvisor();
    }

    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static WriterLockRetryAdvisor writerLockRetryAdvisor() {
        return new WriterLockRetryAdvisor();
    }

    @Bean
    InitializingBean validateDatabasePoolBudget(ServeProperties settings, HikariDataSource dataSource) {
        return () -> {
            long requiredConnections = (long) settings.httpDbConcurrency() + settings.publicDbConcurrency()
                    + settings.workerDbConcurrency() + WRITE_PROBE_CONNECTIONS;
            int poolSize = dataSource.getMaximumPoolSize();
            if (requiredConnections > poolSize) {
                throw new IllegalStateException("쓰기 점검을 포함한 DB 연결 예산(%d)이 Hikari 풀 상한(%d)을 초과합니다."
                        .formatted(requiredConnections, poolSize));
            }
        };
    }

    @Bean
    ClientRegistrationRepository clientRegistrationRepository(OidcProperties settings) {
        var kakao = ClientRegistration.withRegistrationId("kakao")
                .clientId(settings.kakaoClientId()).clientSecret(settings.kakaoClientSecret())
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_POST)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).scope("openid")
                .issuerUri("https://kauth.kakao.com").authorizationUri("https://kauth.kakao.com/oauth/authorize")
                .tokenUri("https://kauth.kakao.com/oauth/token").jwkSetUri("https://kauth.kakao.com/.well-known/jwks.json")
                .userNameAttributeName("sub").clientName("Kakao")
                .redirectUri(settings.publicOrigin().resolve("/api/v1/auth/kakao/callback").toString()).build();
        if (!settings.googleEnabled()) {
            return new InMemoryClientRegistrationRepository(kakao);
        }
        var google = CommonOAuth2Provider.GOOGLE.getBuilder("google")
                .clientId(settings.googleClientId()).clientSecret(settings.googleClientSecret())
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC).scope("openid")
                .tokenUri("https://oauth2.googleapis.com/token")
                .redirectUri(settings.publicOrigin().resolve("/api/v1/auth/google/callback").toString()).build();
        return new InMemoryClientRegistrationRepository(google, kakao);
    }
}
