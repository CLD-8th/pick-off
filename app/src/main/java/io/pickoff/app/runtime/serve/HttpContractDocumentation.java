package io.pickoff.app.runtime.serve;

import io.pickoff.app.identity.controller.AuthController;
import io.pickoff.app.match.MarketState;
import io.pickoff.app.prediction.dto.PredictionReceiptDetail.SealedRound;
import io.swagger.v3.core.converter.ModelConverter;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.media.ComposedSchema;
import io.swagger.v3.oas.models.media.DateTimeSchema;
import io.swagger.v3.oas.models.media.IntegerSchema;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import java.math.BigDecimal;
import java.util.StringJoiner;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springdoc.core.customizers.OperationCustomizer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "springdoc.api-docs.enabled", havingValue = "true")
class HttpContractDocumentation {
    @Bean
    ModelConverter responseRecordSchemas() {
        return new ResponseRecordSchemaConverter();
    }

    @Bean
    OpenApiCustomizer manualFixtureInputs() {
        return document -> {
            var schemas = document.getComponents().getSchemas();
            Schema<?> ref = schemas.get("ManualFixtureEntityRef");
            if (ref != null) {
                ref.addOneOfItem(new ObjectSchema().addRequiredItem("existingId"));
                ref.addOneOfItem(new ObjectSchema().addRequiredItem("newName"));
                Schema<?> id = ref.getProperties().get("existingId");
                id.setPattern(unsignedIdPattern());
            }
            fieldsForAction(schemas.get("ManualFixtureSchedule"), "RESCHEDULE", "startsAt");
            fieldsForAction(schemas.get("ManualFixtureResult"), "CONFIRM", "homeGoals", "awayGoals");
        };
    }

    // ID는 십진 문자열이어서 JSON Schema의 maximum을 적용할 수 없다.
    private static String unsignedIdPattern() {
        String max = Long.toUnsignedString(-1L);
        var choices = new StringJoiner("|", "^(?:", ")(?![\\s\\S])");
        choices.add("[1-9][0-9]{0,18}");
        for (int i = 0; i < max.length(); i++) {
            int low = i == 0 ? 1 : 0;
            int high = Character.digit(max.charAt(i), 10) - 1;
            if (low <= high) {
                choices.add(max.substring(0, i) + "[" + low + "-" + high + "][0-9]{" + (max.length() - i - 1) + "}");
            }
        }
        return choices.add(max).toString();
    }

    private static void fieldsForAction(Schema<?> input, String action, String... fields) {
        if (input == null) return;
        var required = new ObjectSchema();
        var prohibited = new ComposedSchema();
        for (String field : fields) {
            required.addRequiredItem(field);
            prohibited.addAnyOfItem(new ObjectSchema().addRequiredItem(field));
        }
        input.setIf(new ObjectSchema().addProperty("action", new StringSchema().addEnumItem(action)));
        input.setThen(required);
        input.setElse(new Schema<>().not(prohibited));
    }

    @Bean
    OpenApiCustomizer sealedRoundMarket() {
        return document -> {
            Schema<?> snapshot = document.getComponents().getSchemas().get(SealedRound.class.getSimpleName());
            if (snapshot == null) return;
            var sealed = new ObjectSchema()
                    .addProperty("state", new StringSchema().addEnumItem(MarketState.CLOSED.name()))
                    .addProperty("closedAt", new DateTimeSchema());
            // 경기 상세도 참조하는 Market은 그대로 두고, 봉인본에서만 상태·마감 시각을 제한한다.
            snapshot.addProperty("market", new ComposedSchema()
                    .addAllOfItem(snapshot.getProperties().get("market")).addAllOfItem(sealed));
        };
    }

    @Bean
    OperationCustomizer commonErrorHeaders() {
        return (operation, handler) -> {
            boolean sessionRequired = operation.getSecurity() != null && operation.getSecurity().stream()
                    .anyMatch(requirement -> requirement.containsKey("memberSession"));
            boolean noStore = sessionRequired || AuthController.class.isAssignableFrom(handler.getBeanType());
            operation.getResponses().forEach((code, response) -> {
                if ("503".equals(code)) {
                    response.addHeaderObject(HttpHeaders.RETRY_AFTER, new Header().required(true)
                            .description("재시도까지 기다릴 초").schema(new IntegerSchema()._default(1).minimum(BigDecimal.ZERO)));
                }
                if (noStore && (code.startsWith("4") || code.startsWith("5"))) {
                    response.addHeaderObject(HttpHeaders.CACHE_CONTROL, new Header().required(true)
                            .schema(new StringSchema().addEnumItem("no-store")));
                }
            });
            return operation;
        };
    }
}
