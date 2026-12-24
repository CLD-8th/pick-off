package io.pickoff.app.feed.client;

import io.micrometer.core.instrument.MeterRegistry;
import io.pickoff.app.feed.FeedProperties;
import io.pickoff.app.runtime.serve.ServeProperties;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClientBuilder;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.HttpConnection;
import org.apache.hc.core5.http.HttpRequest;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.impl.Http1StreamListener;
import org.apache.hc.core5.http.impl.io.HttpRequestExecutor;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriUtils;

@Configuration(proxyBeanMethods = false)
class StatPalHttpConfiguration {
    @Bean
    CloseableHttpClient statPalTransport(FeedProperties feed, ServeProperties serve, MeterRegistry meters) {
        meters.counter("pickoff.statpal.requests", "site", serve.site(), "endpoint", "schedule");
        String encodedKey = UriUtils.encode(feed.accessKey(), StandardCharsets.UTF_8);
        return transport()
                .setRequestExecutor(HttpRequestExecutor.builder()
                        .withHttp1StreamListener(new SentRequests(meters, serve.site())).build())
                .addRequestInterceptorLast((request, entity, context) -> {
                    if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
                    // Spring의 관측에는 공개 경로만 전달하고, 연결 후 실제 송신본에만 인증을 붙인다.
                    request.setPath(request.getPath() + (request.getPath().contains("?") ? "&" : "?") + "access_key=" + encodedKey);
                })
                .build();
    }

    @Bean
    RestClient statPalHttp(RestClient.Builder builder, @Qualifier("statPalTransport") CloseableHttpClient transport) {
        return builder.baseUrl("https://statpal.io")
                .requestFactory(new HttpComponentsClientHttpRequestFactory(transport))
                .build();
    }

    @Bean
    CloseableHttpClient teamEmblemImageTransport() {
        return transport()
                .setDefaultRequestConfig(RequestConfig.custom().setAuthenticationEnabled(false)
                        .setResponseTimeout(Timeout.ofSeconds(3)).build())
                .build();
    }

    @Bean
    RestClient teamEmblemImageHttp(@Qualifier("teamEmblemImageTransport") CloseableHttpClient transport) {
        return RestClient.builder().requestFactory(new HttpComponentsClientHttpRequestFactory(transport)).build();
    }

    private static HttpClientBuilder transport() {
        var connectTimeout = Timeout.ofSeconds(1);
        var connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(connectTimeout).build())
                .setDefaultTlsConfig(TlsConfig.custom().setHandshakeTimeout(connectTimeout).build())
                .build();
        return HttpClients.custom()
                .setConnectionManager(connections)
                .setDefaultRequestConfig(RequestConfig.custom().setAuthenticationEnabled(false).build())
                .disableAutomaticRetries().disableRedirectHandling().disableCookieManagement().disableContentCompression();
    }

    private record SentRequests(MeterRegistry meters, String site) implements Http1StreamListener {
        @Override public void onRequestHead(HttpConnection connection, HttpRequest request) {
            meters.counter("pickoff.statpal.requests", "site", site, "endpoint", StatPalClient.metricEndpoint(request.getPath())).increment();
        }
        @Override public void onResponseHead(HttpConnection connection, HttpResponse response) {}
        @Override public void onExchangeComplete(HttpConnection connection, boolean keepAlive) {}
    }
}
