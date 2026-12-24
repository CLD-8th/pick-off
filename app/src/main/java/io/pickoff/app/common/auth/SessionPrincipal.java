package io.pickoff.app.common.auth;

import io.pickoff.app.common.id.MemberId;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/** 세션 필터가 검증한 현재 회원. CSRF 토큰은 본인 프로필 응답에서 사용한다. */
public record SessionPrincipal(@NotNull @Valid MemberId memberId, @NotBlank String csrfToken) {
    @Override
    public String toString() {
        return "SessionPrincipal[memberId=" + memberId + "]";
    }
}
