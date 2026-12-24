package io.pickoff.app.feed;

import io.pickoff.app.match.FeedObservation.SourceIds;
import io.pickoff.app.match.ObservedFixture.Endpoint;
import java.util.LinkedHashSet;
import java.util.List;

/** 같은 원 응답에서 대회와 홈·원정이 맞는 수집 대상의 번호만 writer로 보낸다. */
public final class FeedSourceIds {
    private FeedSourceIds() {}

    public static List<SourceIds> read(FeedJob job, SharedFeed raw) {
        boolean live = job.scope() instanceof FeedScope.Live;
        if (!live && !(job.scope() instanceof FeedScope.PrematchOdds)) return List.of();
        if (!job.scope().equals(raw.scope()) || raw.sourceStatus() != 200 || raw.data() == null
                || live && !job.slotUtc().equals(raw.slotUtc())
                || job.scope() instanceof FeedScope.PrematchOdds odds && !odds.tournamentId().equals(raw.request().tournamentId())
                || raw.request().endpoint() != (live ? Endpoint.LIVE : Endpoint.PREMATCH_ODDS)) {
            throw new IllegalArgumentException("배당·라이브 원 응답의 종류나 슬롯이 잘못됐습니다");
        }
        var found = new LinkedHashSet<SourceIds>();
        var groups = raw.data().path(live ? "live_matches" : "prematch_odds");
        if (!groups.isObject()) throw new IllegalArgumentException("배당·라이브 응답에 대회 목록이 없습니다");
        for (var group : SeasonSchedule.objects(groups, "league")) {
            String league = SeasonSchedule.text(group, "id");
            if (league == null || (!live && !league.equals(((FeedScope.PrematchOdds) job.scope()).tournamentId()))) continue;
            for (var row : SeasonSchedule.objects(group, "match")) {
                var home = SeasonSchedule.text(row.path("home"), "id");
                var away = SeasonSchedule.text(row.path("away"), "id");
                if (home == null || away == null) continue;
                var pairs = job.targets().stream().filter(target -> {
                    var identity = target.identity();
                    return league.equals(identity.tournamentId()) && home.equals(identity.homeTeamId())
                            && away.equals(identity.awayTeamId()) && identity.season() != null;
                }).toList();
                if (pairs.isEmpty()) continue;
                var ids = SeasonSchedule.aliases(row, true);
                var day = SeasonSchedule.sourceDate(row);
                for (var target : pairs) {
                    var identity = target.identity();
                    if (day == null || target.sourceDate() == null || day.equals(target.sourceDate())) {
                        found.add(new SourceIds(raw.request(), identity, day, ids));
                    }
                }
            }
        }
        return List.copyOf(found);
    }
}
