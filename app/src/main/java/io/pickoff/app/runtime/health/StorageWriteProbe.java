package io.pickoff.app.runtime.health;

import io.pickoff.app.runtime.serve.ServeProperties;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.types.Expiration;
import org.springframework.stereotype.Component;

@Component
class StorageWriteProbe {
    private final WriterProbeRepository writer;
    private final StringRedisTemplate redis;
    private final ServeProperties settings;

    StorageWriteProbe(WriterProbeRepository writer, StringRedisTemplate redis, ServeProperties settings) {
        this.writer = writer;
        this.redis = redis;
        this.settings = settings;
    }

    boolean verify(BooleanSupplier mayContinue) {
        if (!mayContinue.getAsBoolean()) return false;
        writer.commitSiteProbe(settings.site());

        // 저장소 빈의 독립 거래가 커밋된 뒤에만 primary에 접근한다.
        if (!mayContinue.getAsBoolean()) return false;
        String nonce = UUID.randomUUID().toString();
        String key = "probe:write:" + settings.site() + ":" + nonce;
        var values = redis.opsForValue();
        if (!Boolean.TRUE.equals(values.setIfAbsent(key, nonce, Expiration.seconds(5)))) return false;
        return mayContinue.getAsBoolean() && nonce.equals(values.get(key));
    }
}
