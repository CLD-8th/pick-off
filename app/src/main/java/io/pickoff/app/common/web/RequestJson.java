package io.pickoff.app.common.web;

import java.util.Set;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DatabindException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

public final class RequestJson {
    private static final ObjectReader READER = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .build().reader();
    private final JsonParser parser;
    private final JsonNode fields;

    private RequestJson(JsonParser parser, JsonNode fields, Set<String> allowed) {
        if (!fields.isObject() || !allowed.containsAll(fields.propertyNames())) {
            throw DatabindException.from(parser, "허용한 필드만 담은 JSON 객체가 필요합니다.");
        }
        this.parser = parser;
        this.fields = fields;
    }

    public static RequestJson read(JsonParser parser, Set<String> allowed) {
        return new RequestJson(parser, READER.readTree(parser), allowed);
    }

    public @Nullable RequestJson object(String name, Set<String> allowed) {
        var value = fields.get(name);
        return value == null || value.isNull() ? null : new RequestJson(parser, value, allowed);
    }

    public boolean has(String name) {
        return fields.has(name);
    }

    public JsonNode value(String name) {
        return fields.path(name);
    }

    public @Nullable String text(String name) {
        var value = fields.get(name);
        if (value == null || value.isNull()) return null;
        if (!value.isString()) throw DatabindException.from(parser, "문자열 필드가 필요합니다: " + name);
        return value.stringValue();
    }

    public @Nullable Long integer(String name) {
        var value = fields.get(name);
        if (value == null || value.isNull()) return null;
        if (!value.isIntegralNumber()) throw DatabindException.from(parser, "정수 필드가 필요합니다: " + name);
        return value.canConvertToLong() ? value.longValue() : null;
    }
}
