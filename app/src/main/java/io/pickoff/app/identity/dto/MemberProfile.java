package io.pickoff.app.identity.dto;

/** 닉네임 변경 응답과 현재 회원 조회가 공유하는 표시값. */
public record MemberProfile(String memberId, String nickname) {}
