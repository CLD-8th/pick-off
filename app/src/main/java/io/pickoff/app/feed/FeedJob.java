package io.pickoff.app.feed;

import io.pickoff.app.match.CollectionTargets.Target;
import java.time.Instant;
import java.util.List;

/** scope와 UTC 슬롯당 GET 하나를 여러 경기·회차에 적용한다. 일정은 새 경기를 발견할 수 있다. */
public record FeedJob(FeedScope scope, Instant slotUtc, List<Target> targets) {
    public Instant slotEnd() {
        return slotUtc.plusSeconds(scope.slotSeconds());
    }
}
