package io.pickoff.app.runtime.serve;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.core.converter.ModelConverter;
import io.swagger.v3.core.converter.ModelConverterContext;
import io.swagger.v3.core.util.Json;
import io.swagger.v3.oas.models.media.ComposedSchema;
import io.swagger.v3.oas.models.media.Schema;
import java.util.Iterator;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.annotation.JsonDeserialize;

/** 앱의 출력 record가 직렬화하는 필드와 JSpecify null 계약을 OpenAPI 3.1에도 반영한다. */
final class ResponseRecordSchemaConverter implements ModelConverter {
    private static final String COMPONENT_PREFIX = "#/components/schemas/";

    @Override
    public Schema<?> resolve(AnnotatedType type, ModelConverterContext context, Iterator<ModelConverter> chain) {
        Schema<?> resolved = chain.hasNext() ? chain.next().resolve(type, context, chain) : null;
        if (resolved == null || type.getType() == null) return resolved;

        Class<?> record = Json.mapper().constructType(type.getType()).getRawClass();
        if (!record.isRecord() || !record.getPackageName().startsWith("io.pickoff.app.")
                || record.isAnnotationPresent(JsonDeserialize.class)) return resolved;

        String ref = resolved.get$ref();
        Schema<?> model = ref != null && ref.startsWith(COMPONENT_PREFIX)
                ? context.getDefinedModels().get(ref.substring(COMPONENT_PREFIX.length())) : resolved;
        if (model == null || model.getProperties() == null) return resolved;

        var inclusion = record.getAnnotation(JsonInclude.class);
        boolean omitNull = inclusion != null && inclusion.value() == JsonInclude.Include.NON_NULL;
        for (var component : record.getRecordComponents()) {
            String name = component.getName();
            Schema<?> field = model.getProperties().get(name);
            if (field == null) continue;
            boolean nullable = component.getAnnotatedType().isAnnotationPresent(Nullable.class);
            if (!nullable || !omitNull) model.addRequiredItem(name);
            if (nullable && !omitNull && !hasNullAlternative(field)) {
                // $ref·enum·format은 값이 있을 때만 적용된다. 공유 스키마 자체를 바꾸지 않는다.
                var nullValue = new Schema<>().types(Set.of("null"));
                model.addProperty(name, new ComposedSchema().addAnyOfItem(field).addAnyOfItem(nullValue));
            }
        }
        return resolved;
    }

    private static boolean hasNullAlternative(Schema<?> field) {
        return field.getAnyOf() != null && field.getAnyOf().stream()
                .anyMatch(option -> option.getTypes() != null && option.getTypes().contains("null"));
    }
}
