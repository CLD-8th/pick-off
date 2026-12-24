package io.pickoff.app.query.service;

import static io.pickoff.app.common.db.DatabaseRole.Kind.PUBLIC;

import io.pickoff.app.common.db.DatabaseRole;
import io.pickoff.app.query.dto.LeaderboardView;
import io.pickoff.app.query.repository.LeaderboardCacheRepository;
import io.pickoff.app.query.repository.LeaderboardRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.stereotype.Service;

@DatabaseRole(PUBLIC)
@Service
public class LeaderboardService {
    private final LeaderboardRepository leaderboard;
    private final LeaderboardCacheRepository cache;
    private final Counter cacheHits;
    private final Counter writerFallbacks;
    private final AtomicReference<CompletableFuture<LeaderboardView>> inFlight = new AtomicReference<>();

    public LeaderboardService(LeaderboardRepository leaderboard, LeaderboardCacheRepository cache, MeterRegistry meters) {
        this.leaderboard = leaderboard;
        this.cache = cache;
        this.cacheHits = meters.counter("pickoff.leaderboard.cache.hits");
        this.writerFallbacks = meters.counter("pickoff.leaderboard.db.fallbacks");
    }

    public LeaderboardView top100() {
        var result = new CompletableFuture<LeaderboardView>();
        var active = inFlight.compareAndExchange(null, result);
        if (active != null) return await(active);

        try {
            // Resolve on the request thread so the writer inherits its PUBLIC database role.
            var view = resolve();
            result.complete(view);
            return view;
        } catch (RuntimeException | Error failure) {
            result.completeExceptionally(failure);
            throw failure;
        } finally {
            inFlight.set(null);
        }
    }

    private LeaderboardView resolve() {
        var cached = cache.findTop100();
        if (cached.isPresent()) {
            cacheHits.increment();
            return cached.get();
        }

        writerFallbacks.increment();
        var snapshot = leaderboard.findTop100();
        var items = new ArrayList<LeaderboardView.Entry>(snapshot.rows().size());
        for (var row : snapshot.rows()) {
            String nickname = row.nickname() == null ? "팬-" + row.memberId().value() : row.nickname();
            items.add(new LeaderboardView.Entry(items.size() + 1, nickname, row.score().toString()));
        }
        var view = new LeaderboardView(snapshot.asOf(), List.copyOf(items));
        cache.store(view);
        return view;
    }

    private static LeaderboardView await(CompletableFuture<LeaderboardView> active) {
        try {
            return active.join();
        } catch (CompletionException failure) {
            if (failure.getCause() instanceof RuntimeException cause) throw cause;
            if (failure.getCause() instanceof Error cause) throw cause;
            throw failure;
        }
    }
}
