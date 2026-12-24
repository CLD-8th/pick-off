package io.pickoff.app.runtime;

import org.jspecify.annotations.Nullable;
import org.springframework.boot.ApplicationArguments;

/** Spring 빈이나 외부 클라이언트를 만들기 전에 실행 모드를 검증한다. */
public enum LaunchMode {
    SERVE, MIGRATE;

    public static LaunchMode from(@Nullable String configured, ApplicationArguments args) {
        var positional = args.getNonOptionArgs();
        if (positional.size() > 1) {
            throw new IllegalArgumentException("실행 모드는 하나만 지정합니다.");
        }
        if (args.containsOption("restore") || args.containsOption("expect-revision")) {
            throw new IllegalArgumentException("지원하지 않는 복원 옵션입니다.");
        }
        String name = positional.isEmpty() ? configured : positional.getFirst();
        if (configured != null && !configured.equals(name)) {
            throw new IllegalArgumentException("APP_MODE와 명령의 실행 모드가 다릅니다.");
        }
        return switch (name == null ? "serve" : name) {
            case "serve" -> SERVE;
            case "migrate" -> MIGRATE;
            default -> throw new IllegalArgumentException("실행 모드는 serve 또는 migrate입니다.");
        };
    }
}
