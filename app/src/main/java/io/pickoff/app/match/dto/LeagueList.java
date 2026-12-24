package io.pickoff.app.match.dto;

import java.util.List;

public record LeagueList(List<League> items) {
    public record League(String leagueId, String name, String sportCode) {}
}
