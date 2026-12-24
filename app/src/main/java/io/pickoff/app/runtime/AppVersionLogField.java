package io.pickoff.app.runtime;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.json.JsonWriter;
import org.springframework.boot.logging.structured.StructuredLoggingJsonMembersCustomizer;
import org.springframework.core.env.Environment;
import org.springframework.util.StringUtils;

/** 로깅은 Spring 빈을 만들기 전에 시작하므로 부트의 JSON 사용자 정의 지점에서 버전을 읽는다. */
public final class AppVersionLogField implements StructuredLoggingJsonMembersCustomizer<Object> {
    private final @Nullable String version;

    public AppVersionLogField(Environment environment) {
        version = environment.getProperty("APP_VERSION");
    }

    @Override
    public void customize(JsonWriter.Members<Object> members) {
        if (StringUtils.hasText(version)) members.add("appVersion", version);
    }
}
