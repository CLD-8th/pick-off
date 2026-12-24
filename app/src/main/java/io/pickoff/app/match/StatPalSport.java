package io.pickoff.app.match;

import org.jspecify.annotations.Nullable;

/** Soccer uses numeric tournament IDs. The v1 league feeds have separate routes and ID namespaces. */
public enum StatPalSport {
    SOCCER("soccer"), NBA("basketball"), NFL("american_football"), NHL("hockey");

    private final String code;

    StatPalSport(String code) { this.code = code; }
    public String code() { return code; }

    public static StatPalSport forTournament(@Nullable String tournament) {
        return switch (tournament) {
            case "nba" -> NBA;
            case "nfl" -> NFL;
            case "nhl" -> NHL;
            case null, default -> SOCCER;
        };
    }

    public MarketPrices.Basis basis() {
        return this == SOCCER ? MarketPrices.Basis.REGULATION : MarketPrices.Basis.INCLUDING_OVERTIME;
    }

    public MarketPrices.SelectionRule selectionRule() {
        return this == SOCCER ? MarketPrices.SelectionRule.THREE_WAY : MarketPrices.SelectionRule.TWO_WAY;
    }

    public java.util.List<String> bookmakers() {
        return switch (this) {
            case SOCCER -> java.util.List.of("1849", "1848");
            case NBA, NFL -> java.util.List.of("1515", "1514", "2138");
            case NHL -> java.util.List.of("1515", "1514");
        };
    }

    public boolean allowsTie(TournamentStage stage) {
        if (this == NBA || this == NHL) return false;
        if (this != NFL) return true;
        String name = stage.name() == null ? "" : stage.name().toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z]", "");
        return !"1502".equals(stage.id()) && !name.contains("postseason") && !name.contains("playoff");
    }

    public String marketKey() { return this == SOCCER ? "1834" : "1501"; }
}
