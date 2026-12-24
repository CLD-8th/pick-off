package io.pickoff.app.runtime.serve;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("pickoff.serve")
public record ServeProperties(
        @NotBlank @Pattern(regexp = "onprem|eks") String site,
        @NotBlank String internalProbeToken,
        @Positive int httpDbConcurrency,
        @Positive int publicDbConcurrency,
        @Positive int workerDbConcurrency) {
    @Override
    public String toString() {
        return "ServeProperties[site=" + site + "]";
    }
}
