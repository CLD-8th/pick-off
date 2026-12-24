package io.pickoff.app.identity.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

/** 원본 필드의 명시적인 null은 기본 닉네임 복원으로 처리한다. */
@JsonDeserialize(using = NicknamePatchRequest.Reader.class)
@Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public record NicknamePatchRequest(
        @Schema(implementation = String.class, types = {"string", "null"}, requiredMode = Schema.RequiredMode.REQUIRED,
                description = "문자열은 닉네임 설정, null은 기본 닉네임 복원") JsonNode nickname
) {
    public static final class Reader extends ValueDeserializer<NicknamePatchRequest> {
        @Override
        public NicknamePatchRequest deserialize(JsonParser parser, DeserializationContext context) {
            if (parser.currentToken() != JsonToken.START_OBJECT || parser.nextToken() != JsonToken.PROPERTY_NAME
                    || !"nickname".equals(parser.currentName())) {
                return context.reportInputMismatch(NicknamePatchRequest.class, "nickname 필드가 필요합니다");
            }
            JsonToken value = parser.nextToken();
            if (value != JsonToken.VALUE_STRING && value != JsonToken.VALUE_NULL) {
                return context.reportInputMismatch(NicknamePatchRequest.class, "nickname은 문자열 또는 null이어야 합니다");
            }
            JsonNode nickname = context.readTree(parser);
            if (parser.nextToken() != JsonToken.END_OBJECT
                    || (parser.streamReadContext().inRoot() && parser.nextToken() != null)) {
                return context.reportInputMismatch(NicknamePatchRequest.class, "nickname 필드 하나를 받습니다");
            }
            return new NicknamePatchRequest(nickname);
        }
    }
}
