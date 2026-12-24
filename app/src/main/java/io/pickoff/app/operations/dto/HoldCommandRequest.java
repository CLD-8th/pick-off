package io.pickoff.app.operations.dto;

import io.pickoff.app.common.web.RequestJson;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.Set;
import org.hibernate.validator.constraints.CodePointLength;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;

@JsonDeserialize(using = HoldCommandRequest.Reader.class)
@Schema(additionalProperties = Schema.AdditionalPropertiesValue.FALSE)
public record HoldCommandRequest(@NotNull @Min(1) @Max(4_294_967_295L) Long expectedVersion,
                                 @NotBlank @CodePointLength(max = 500) @Schema(minLength = 1, maxLength = 500) String reason) {
    public HoldCommandRequest {
        if (reason != null) reason = reason.strip();
    }

    public static final class Reader extends ValueDeserializer<HoldCommandRequest> {
        private static final Set<String> FIELDS = Set.of("expectedVersion", "reason");

        @Override
        public HoldCommandRequest deserialize(JsonParser parser, DeserializationContext context) {
            var fields = RequestJson.read(parser, FIELDS);
            return new HoldCommandRequest(fields.integer("expectedVersion"), fields.text("reason"));
        }
    }
}
