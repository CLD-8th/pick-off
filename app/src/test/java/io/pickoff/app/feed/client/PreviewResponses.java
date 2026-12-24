package io.pickoff.app.feed.client;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/** 로컬 공급자. 경기 n의 외부 홈·원정은 10n+1, 10n+2다. */
final class PreviewResponses {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    record Reply(int status, String body) {}

    static Reply forRequest(URI uri) {
        String endpoint = uri.getPath().substring(uri.getPath().lastIndexOf('/') + 1);
        var params = new java.util.HashMap<String, String>();
        for (String entry : uri.getQuery().split("&")) {
            String[] parts = entry.split("=", 2);
            params.put(parts[0], parts[1]);
        }
        Object body = switch (endpoint) {
            case "standings" -> {
                var teams = new ArrayList<>();
                for (int n = 1; n <= 4; n++) {
                    for (int side = 1; side <= 2; side++) teams.add(Map.of("id", n * 10 + side, "position", n * 2 + side,
                            "total", Map.of("points", n + side)));
                }
                yield Map.of("standings", Map.of("tournament", Map.of("id", "3037", "season", "2026",
                        "stage_id", "regular", "team", teams)));
            }
            case "head-to-head" -> Map.of("head-to-head", Map.of("team1_id", params.get("team1_id"),
                    "team2_id", params.get("team2_id"), "recent_meetings", Map.of("match", List.of())));
            case "team-lineups" -> {
                int id = Integer.parseInt(params.get("match_id"));
                yield Map.of("main_id", id, "status", "projected", "home", side(id * 10 + 1), "away", side(id * 10 + 2));
            }
            case "prematch" -> {
                var rows = new ArrayList<>();
                for (int id = 1; id <= 4; id++) {
                    var book = Map.of("id", "1849", "timestamp", 1700000000,
                            "odd", List.of(price("Home", "1.234567"), price("Draw", "3.40"), price("Away", "2.7")));
                    rows.add(Map.of("main_id", id, "home", Map.of("id", id * 10 + 1), "away", Map.of("id", id * 10 + 2),
                            "odds", Map.of("id", "1834", "stop", false, "bookmaker", book)));
                }
                yield Map.of("prematch_odds", Map.of("league", List.of(Map.of("id", "3037", "match", rows))));
            }
            default -> throw new AssertionError(endpoint);
        };
        return new Reply(200, JSON.writeValueAsString(body));
    }

    private static Map<String, Object> side(int team) {
        return Map.of("team_id", team, "team_formation", "4-4-2", "starting_xi", List.of(Map.of("name", "Player " + team)));
    }

    private static Map<String, String> price(String name, String value) {
        return Map.of("name", name, "value", value);
    }
}
