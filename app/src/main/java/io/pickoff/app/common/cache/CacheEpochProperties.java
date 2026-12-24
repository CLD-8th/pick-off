package io.pickoff.app.common.cache;

import jakarta.validation.constraints.NotBlank;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("pickoff.cache")
public record CacheEpochProperties(@NotBlank String publicEpoch, @NotBlank String authEpoch) {}
