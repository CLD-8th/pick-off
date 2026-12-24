package io.pickoff.app.match.repository;

import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.match.ManualFixtureCommand;
import io.pickoff.app.match.MarketPrices;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.match.RoundSnapshot;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class RoundSnapshotReader {
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private RoundSnapshotReader() {}

    static RoundSnapshot read(RoundKey key, String json, MarketPrices.SelectionRule fixtureRule, Instant closedAt) {
        var snapshot = JSON.readTree(json);
        var rule = text(snapshot, "selectionRule");
        var prices = new MarketPrices(rule == null ? fixtureRule : MarketPrices.SelectionRule.valueOf(rule),
                MarketPrices.Basis.valueOf(snapshot.path("basis").asString()),
                MarketPrices.Availability.valueOf(snapshot.path("availability").asString()),
                quote(snapshot), time(snapshot, "oddsRequestedAt"));
        var sections = snapshot.path("sections");
        return new RoundSnapshot(key, time(snapshot, "closesAt"), closedAt, prices,
                preview(sections.path("STANDINGS")), preview(sections.path("H2H")), preview(sections.path("LINEUPS")));
    }

    private static MarketPrices.@Nullable Quote quote(JsonNode snapshot) {
        var publishedAt = time(snapshot, "publishedAt");
        if (publishedAt == null) return null;
        MarketPrices.QuoteSource source = "MANUAL".equals(text(snapshot, "oddsSource"))
                ? new MarketPrices.QuoteSource.Manual(new ManualFixtureCommand(
                        new MemberId(new BigInteger(snapshot.path("manualOddsOperatorMemberId").asString())),
                        UUID.fromString(snapshot.path("manualOddsCommandId").asString())))
                : new MarketPrices.QuoteSource.StatPal(snapshot.path("bookmakerId").asString(),
                        snapshot.path("bookmaker").asString(), time(snapshot, "quotedAt"));
        var odds = snapshot.path("odds");
        var draw = text(odds, "DRAW");
        return new MarketPrices.Quote(new BigDecimal(odds.path("HOME").asString()),
                draw == null ? null : new BigDecimal(draw), new BigDecimal(odds.path("AWAY").asString()),
                source, time(snapshot, "quoteCheckedAt"), publishedAt);
    }

    static RoundSnapshot.@Nullable Preview preview(JsonNode section) {
        if (!section.isObject()) return null;
        var data = section.get("data");
        return new RoundSnapshot.Preview(RoundSnapshot.Display.valueOf(section.path("state").asString()),
                data == null || data.isNull() ? null : data.toString(),
                time(section, "requestedAt"), time(section, "checkedAt"), time(section, "sourceAt"));
    }

    private static @Nullable Instant time(JsonNode object, String key) {
        var value = text(object, key);
        if (value == null) return null;
        return value.endsWith("Z") ? Instant.parse(value)
                : LocalDateTime.parse(value.replace(' ', 'T')).toInstant(ZoneOffset.UTC);
    }

    private static @Nullable String text(JsonNode object, String key) {
        var value = object.get(key);
        return value == null || value.isNull() ? null : value.asString();
    }
}
