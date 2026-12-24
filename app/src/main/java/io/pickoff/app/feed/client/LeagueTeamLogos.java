package io.pickoff.app.feed.client;

import java.net.URI;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/** StatPal 시즌 일정의 팀 ID를 ESPN 팀 디렉터리의 이미지 코드에 연결한다. */
final class LeagueTeamLogos {
    private static final Map<String, String> NBA = Map.ofEntries(
            Map.entry("2681", "atl"), // Atlanta Hawks
            Map.entry("2566", "bos"), // Boston Celtics
            Map.entry("9554", "bkn"), // Brooklyn Nets
            Map.entry("2684", "cha"), // Charlotte Hornets
            Map.entry("2685", "chi"), // Chicago Bulls
            Map.entry("2682", "cle"), // Cleveland Cavaliers
            Map.entry("2688", "dal"), // Dallas Mavericks
            Map.entry("2727", "den"), // Denver Nuggets
            Map.entry("2702", "det"), // Detroit Pistons
            Map.entry("2676", "gs"), // Golden State Warriors
            Map.entry("2692", "hou"), // Houston Rockets
            Map.entry("2718", "ind"), // Indiana Pacers
            Map.entry("2670", "lac"), // LA Clippers
            Map.entry("2565", "lal"), // Los Angeles Lakers
            Map.entry("2705", "mem"), // Memphis Grizzlies
            Map.entry("2696", "mia"), // Miami Heat
            Map.entry("2683", "mil"), // Milwaukee Bucks
            Map.entry("2701", "min"), // Minnesota Timberwolves
            Map.entry("2693", "no"), // New Orleans Pelicans
            Map.entry("2712", "ny"), // New York Knicks
            Map.entry("2704", "okc"), // Oklahoma City Thunder
            Map.entry("2626", "orl"), // Orlando Magic
            Map.entry("2707", "phi"), // Philadelphia 76ers
            Map.entry("2620", "phx"), // Phoenix Suns
            Map.entry("3049", "por"), // Portland Trail Blazers
            Map.entry("2724", "sac"), // Sacramento Kings
            Map.entry("2689", "sa"), // San Antonio Spurs
            Map.entry("2711", "tor"), // Toronto Raptors
            Map.entry("2679", "utah"), // Utah Jazz
            Map.entry("2717", "wsh") // Washington Wizards
    );

    private static final Map<String, String> NFL = Map.ofEntries(
            Map.entry("3195", "ari"), // Arizona Cardinals
            Map.entry("3189", "atl"), // Atlanta Falcons
            Map.entry("3182", "bal"), // Baltimore Ravens
            Map.entry("3188", "buf"), // Buffalo Bills
            Map.entry("3183", "car"), // Carolina Panthers
            Map.entry("3202", "chi"), // Chicago Bears
            Map.entry("3178", "cin"), // Cincinnati Bengals
            Map.entry("3198", "cle"), // Cleveland Browns
            Map.entry("3179", "dal"), // Dallas Cowboys
            Map.entry("3207", "den"), // Denver Broncos
            Map.entry("3194", "det"), // Detroit Lions
            Map.entry("3197", "gb"), // Green Bay Packers
            Map.entry("3196", "hou"), // Houston Texans
            Map.entry("3205", "ind"), // Indianapolis Colts
            Map.entry("3186", "jax"), // Jacksonville Jaguars
            Map.entry("3190", "kc"), // Kansas City Chiefs
            Map.entry("7065", "lv"), // Las Vegas Raiders
            Map.entry("3201", "lac"), // Los Angeles Chargers
            Map.entry("6616", "lar"), // Los Angeles Rams
            Map.entry("3191", "mia"), // Miami Dolphins
            Map.entry("3200", "min"), // Minnesota Vikings
            Map.entry("3180", "ne"), // New England Patriots
            Map.entry("3181", "no"), // New Orleans Saints
            Map.entry("3209", "nyg"), // New York Giants
            Map.entry("3208", "nyj"), // New York Jets
            Map.entry("3185", "phi"), // Philadelphia Eagles
            Map.entry("3193", "pit"), // Pittsburgh Steelers
            Map.entry("3206", "sf"), // San Francisco 49ers
            Map.entry("3203", "sea"), // Seattle Seahawks
            Map.entry("3192", "tb"), // Tampa Bay Buccaneers
            Map.entry("3204", "ten"), // Tennessee Titans
            Map.entry("7252", "wsh") // Washington Commanders
    );

    private static final Map<String, String> NHL = Map.ofEntries(
            Map.entry("2643", "ana"), // Anaheim Ducks
            Map.entry("2659", "bos"), // Boston Bruins
            Map.entry("2661", "buf"), // Buffalo Sabres
            Map.entry("2639", "cgy"), // Calgary Flames
            Map.entry("2625", "car"), // Carolina Hurricanes
            Map.entry("2527", "chi"), // Chicago Blackhawks
            Map.entry("2636", "col"), // Colorado Avalanche
            Map.entry("2640", "cbj"), // Columbus Blue Jackets
            Map.entry("2645", "dal"), // Dallas Stars
            Map.entry("2642", "det"), // Detroit Red Wings
            Map.entry("2638", "edm"), // Edmonton Oilers
            Map.entry("2655", "fla"), // Florida Panthers
            Map.entry("2668", "la"), // Los Angeles Kings
            Map.entry("2624", "min"), // Minnesota Wild
            Map.entry("2614", "mtl"), // Montreal Canadiens
            Map.entry("2684", "nsh"), // Nashville Predators
            Map.entry("2644", "nj"), // New Jersey Devils
            Map.entry("2665", "nyi"), // New York Islanders
            Map.entry("2671", "nyr"), // New York Rangers
            Map.entry("2687", "ott"), // Ottawa Senators
            Map.entry("2526", "phi"), // Philadelphia Flyers
            Map.entry("2630", "pit"), // Pittsburgh Penguins
            Map.entry("2623", "sj"), // San Jose Sharks
            Map.entry("8913", "sea"), // Seattle Kraken
            Map.entry("2787", "stl"), // St. Louis Blues
            Map.entry("2656", "tb"), // Tampa Bay Lightning
            Map.entry("2635", "tor"), // Toronto Maple Leafs
            Map.entry("10903", "utah"), // Utah Mammoth
            Map.entry("2680", "van"), // Vancouver Canucks
            Map.entry("7763", "vgk"), // Vegas Golden Knights
            Map.entry("2649", "wsh"), // Washington Capitals
            Map.entry("4285", "wpg") // Winnipeg Jets
    );

    private LeagueTeamLogos() {}

    static @Nullable URI imageUri(String league, String sourceId) {
        String code = switch (league) {
            case "nba" -> NBA.get(sourceId);
            case "nfl" -> NFL.get(sourceId);
            case "nhl" -> NHL.get(sourceId);
            default -> null;
        };
        if (code == null) return null;
        String path = "/i/teamlogos/" + league + "/500/" + code + ".png";
        // NFL의 /500/ 원본에도 4096px 이미지가 있어 CDN에서 실제 표시 크기로 제한한다.
        return URI.create("https://a.espncdn.com" + ("nfl".equals(league) ? "/combiner/i?img=" + path + "&w=256&h=256" : path));
    }
}
