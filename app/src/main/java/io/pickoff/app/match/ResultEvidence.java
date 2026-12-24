package io.pickoff.app.match;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** 종료 점수, 불완전한 관측, 응답에서의 경기 누락을 각각 보존한다. */
public sealed interface ResultEvidence {
    /** 90분과 전·후반 추가시간의 ft 두 값. 0–0도 유효하다. */
    record Score(@Min(0) @Max(65535) int home, @Min(0) @Max(65535) int away) {}

    record Finished(@NotNull @Valid ObservedFixture fixture, @NotNull @Valid Score score) implements ResultEvidence {}

    /** 진행·중단·취소 등 상태 관측 및 한쪽 ft만 있는 종료 응답에도 사용한다. */
    record Status(@NotNull @Valid ObservedFixture fixture, @Nullable @Min(0) @Max(65535) Integer ftHome,
                  @Nullable @Min(0) @Max(65535) Integer ftAway) implements ResultEvidence {}

    /** 정각 일정·라이브·상세에 대상 경기가 없거나 상세가 404인 경우의 원 GET. */
    record Missing(@NotNull @Valid ObservedFixture.Request request, @NotNull Absence reason) implements ResultEvidence {}

    enum Absence { NOT_LISTED, NOT_FOUND }

    /** storedAt은 공유 원본을 검증한 시각과 별개인, 해당 회차에 후보를 기록한 writer 시각이다. */
    record Candidate(@NotNull @Valid RoundKey round, @NotNull @Valid Finished observation, @NotNull Instant storedAt) {}
}
