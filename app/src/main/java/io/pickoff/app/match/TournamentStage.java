package io.pickoff.app.match;

import org.jspecify.annotations.Nullable;

/** 일정에서 경기를 감싸는 대회 단계. 단계 ID와 이름은 각각 생략될 수 있다. */
public record TournamentStage(@Nullable String id, @Nullable String name) {}
