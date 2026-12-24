package io.pickoff.app.match;

import io.pickoff.app.common.id.MemberId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.math.BigInteger;
import org.hibernate.validator.constraints.CodePointLength;

/** 운영 서비스가 현재 권한을 확인한 거래에서 전달한다. operator는 인증된 세션에서 얻는다. */
public record ReviewCommand(@NotNull @Positive @DecimalMax("18446744073709551615") BigInteger reviewId,
                            @NotNull @Valid MemberId operator, @Min(1) @Max(4_294_967_295L) long expectedVersion,
                            @NotBlank @CodePointLength(max = 500) String reason) {
    public enum IdentityAction { KEEP_ORIGINAL, SPLIT, REPLACED }
}
