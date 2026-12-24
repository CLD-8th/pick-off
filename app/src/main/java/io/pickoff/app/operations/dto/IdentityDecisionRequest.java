package io.pickoff.app.operations.dto;

import io.pickoff.app.common.web.RequestJson;
import io.pickoff.app.match.ReviewCommand.IdentityAction;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.Set;
import org.hibernate.validator.constraints.CodePointLength;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

@JsonDeserialize(using = IdentityDecisionRequest.Reader.class)
@Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public record IdentityDecisionRequest(@NotNull IdentityAction action, @NotNull @Min(1) @Max(4_294_967_295L) Long expectedVersion,
                                      @NotBlank @CodePointLength(max = 500) @Schema(minLength = 1, maxLength = 500) String reason) {
    public IdentityDecisionRequest {
        if (reason != null) reason = reason.strip();
    }

    public static final class Reader extends ValueDeserializer<IdentityDecisionRequest> {
        private static final Set<String> FIELDS = Set.of("action", "expectedVersion", "reason");

        @Override
        public IdentityDecisionRequest deserialize(JsonParser parser, DeserializationContext context) {
            var fields = RequestJson.read(parser, FIELDS);
            return new IdentityDecisionRequest(action(fields.text("action")), fields.integer("expectedVersion"), fields.text("reason"));
        }

        private static @Nullable IdentityAction action(@Nullable String input) {
            if (input == null) return null;
            try {
                return IdentityAction.valueOf(input);
            } catch (IllegalArgumentException unsupported) {
                return null;
            }
        }
    }
}
