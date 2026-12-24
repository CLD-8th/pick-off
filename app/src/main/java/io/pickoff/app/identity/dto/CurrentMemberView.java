package io.pickoff.app.identity.dto;

public record CurrentMemberView(String memberId, String nickname, String csrfToken, boolean isOperator) {
    @Override
    public String toString() {
        return "CurrentMemberView[memberId=" + memberId + "]";
    }
}
