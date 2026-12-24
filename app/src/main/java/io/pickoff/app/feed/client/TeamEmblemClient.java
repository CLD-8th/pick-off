package io.pickoff.app.feed.client;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class TeamEmblemClient {
    private static final int MAX_BYTES = 512 * 1024;
    private static final int MAX_DIMENSION = 1024;
    private static final Duration TIMEOUT = Duration.ofSeconds(8);
    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10};
    private static final Pattern PROVIDER_KEY = Pattern.compile("(^|&)access_key(=|&|$)", Pattern.CASE_INSENSITIVE);
    private final RestClient statPal;
    private final RestClient media;

    public TeamEmblemClient(@Qualifier("statPalHttp") RestClient statPal,
                            @Qualifier("teamEmblemImageHttp") RestClient media) {
        this.statPal = statPal;
        this.media = media;
    }

    public Download fetchSoccer(String sourceId) {
        if (!sourceId.matches("[0-9]{1,48}")) return new Unavailable(Reason.MISSING);
        return withinDeadline(() -> downloadSoccer(sourceId));
    }

    public boolean hasLeagueLogo(String league, String sourceId) {
        return LeagueTeamLogos.imageUri(league, sourceId) != null;
    }

    public Download fetchLeagueLogo(String league, String sourceId) {
        var uri = LeagueTeamLogos.imageUri(league, sourceId);
        return uri == null ? new Unavailable(Reason.MISSING) : withinDeadline(() -> downloadImage(uri));
    }

    private Download withinDeadline(Supplier<Download> download) {
        var call = new FutureTask<>(download::get);
        Thread.startVirtualThread(call);
        try {
            return call.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException | TimeoutException failed) {
            call.cancel(true);
            // 서명 URL과 인증 쿼리를 포함할 수 있는 전송 예외는 상위에 전달하지 않는다.
            return new Unavailable(Reason.RETRY);
        } catch (InterruptedException interrupted) {
            call.cancel(true);
            Thread.currentThread().interrupt();
            return new Unavailable(Reason.RETRY);
        }
    }

    private Download downloadSoccer(String sourceId) {
        // 실제 공급자는 슬래시 없는 주소를 인증 쿼리와 함께 정규 경로로 301 응답한다.
        Reply first = statPal.get().uri("/api/v2/soccer/images/?type=team&id={id}", sourceId)
                .accept(MediaType.IMAGE_PNG)
                .exchange((request, response) -> {
                    int status = response.getStatusCode().value();
                    if (status == 302 || status == 303 || status == 307 || status == 308) {
                        URI location = response.getHeaders().getLocation();
                        if (allowedMedia(location)) return new Redirect(location);
                        return new Unavailable(Reason.RETRY);
                    }
                    return readImage(response);
                });
        return switch (first) {
            case Redirect redirect -> downloadImage(redirect.uri());
            case Download outcome -> outcome;
        };
    }

    private Download downloadImage(URI uri) {
        return media.get().uri(uri).accept(MediaType.IMAGE_PNG)
                .exchange((request, response) -> readImage(response));
    }

    private static boolean allowedMedia(@Nullable URI location) {
        return location != null && "https".equalsIgnoreCase(location.getScheme())
                && "media.statpal.io".equalsIgnoreCase(location.getHost())
                && (location.getPort() == -1 || location.getPort() == 443)
                && location.getRawUserInfo() == null && location.getFragment() == null
                && (location.getQuery() == null || !PROVIDER_KEY.matcher(location.getQuery()).find());
    }

    private static Download readImage(ClientHttpResponse response) throws IOException {
        int status = response.getStatusCode().value();
        if (status == 404 || status == 401) return new Unavailable(Reason.MISSING);
        if (status == 429) return new Throttled(response.getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
        if (status != 200 || !MediaType.IMAGE_PNG.isCompatibleWith(response.getHeaders().getContentType())
                || response.getHeaders().getContentLength() > MAX_BYTES) {
            return new Unavailable(Reason.RETRY);
        }
        byte[] bytes = response.getBody().readNBytes(MAX_BYTES + 1);
        return bytes.length <= MAX_BYTES && validPng(bytes)
                ? new Image(bytes) : new Unavailable(Reason.RETRY);
    }

    private static boolean validPng(byte[] bytes) {
        if (bytes.length <= PNG_SIGNATURE.length
                || !Arrays.equals(bytes, 0, PNG_SIGNATURE.length, PNG_SIGNATURE, 0, PNG_SIGNATURE.length)) return false;
        var reader = ImageIO.getImageReadersByFormatName("png").next();
        try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(input, true, true);
            int width = reader.getWidth(0);
            int height = reader.getHeight(0);
            if (width < 1 || height < 1 || width > MAX_DIMENSION || height > MAX_DIMENSION) return false;
            return reader.read(0) != null;
        } catch (IOException | RuntimeException malformed) {
            return false;
        } finally {
            reader.dispose();
        }
    }

    private sealed interface Reply permits Download, Redirect {}
    public sealed interface Download extends Reply permits Image, Unavailable, Throttled {}
    public record Image(byte[] png) implements Download {}
    public record Unavailable(Reason reason) implements Download {}
    public record Throttled(@Nullable String retryAfter) implements Download {}
    private record Redirect(URI uri) implements Reply {}
    public enum Reason { MISSING, RETRY }
}
