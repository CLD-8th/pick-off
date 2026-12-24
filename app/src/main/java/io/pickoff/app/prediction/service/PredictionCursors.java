package io.pickoff.app.prediction.service;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.id.PredictionId;
import io.pickoff.app.match.RoundKey;
import io.pickoff.app.prediction.dto.PredictionReceipt;
import io.pickoff.app.prediction.repository.PredictionRepository.MemberPosition;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Base64;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

final class PredictionCursors {
    private static final Pattern ID = Pattern.compile("[1-9][0-9]{0,19}");
    private static final Pattern ROUND_NUMBER = Pattern.compile("[1-9][0-9]{0,9}");
    private static final Instant EARLIEST = Instant.parse("1000-01-01T00:00:00Z");
    private static final Instant LATEST = Instant.parse("9999-12-31T23:59:59.999999Z");
    private static final String PUBLIC = "public-v1";
    private static final String MEMBER = "member-v1";

    private PredictionCursors() {}

    static PublicPosition readPublic(String cursor) {
        try {
            var parts = decode(cursor, PUBLIC);
            if (!ROUND_NUMBER.matcher(parts[2]).matches()) throw invalidCursor();
            long round = Long.parseLong(parts[2]);
            if (round > 4_294_967_295L) throw invalidCursor();
            return new PublicPosition(new RoundKey(new FixtureId(id(parts[1])), round), new PredictionId(id(parts[3])));
        } catch (IllegalArgumentException invalid) {
            throw invalidCursor();
        }
    }

    static MemberPosition readMember(String cursor, MemberId owner) {
        try {
            var parts = decode(cursor, MEMBER);
            if (!owner.value().equals(id(parts[1]))) throw invalidCursor();
            var placedAt = Instant.parse(parts[2]);
            if (placedAt.isBefore(EARLIEST) || placedAt.isAfter(LATEST) || placedAt.getNano() % 1000 != 0) {
                throw invalidCursor();
            }
            return new MemberPosition(placedAt, new PredictionId(id(parts[3])));
        } catch (IllegalArgumentException | DateTimeException invalid) {
            throw invalidCursor();
        }
    }

    static String afterPublic(RoundKey round, PredictionId id) {
        return encode(PUBLIC, round.fixtureId().value().toString(), Long.toString(round.roundNo()), id.value().toString());
    }

    static String afterMember(MemberId owner, PredictionReceipt last) {
        return encode(MEMBER, owner.value().toString(), last.placedAt().toString(), last.predictionId());
    }

    static ResponseStatusException invalidCursor() {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST");
    }

    private static BigInteger id(String value) {
        if (!ID.matcher(value).matches()) throw invalidCursor();
        var id = new BigInteger(value);
        if (id.bitLength() > 64) throw invalidCursor();
        return id;
    }

    private static String[] decode(String cursor, String type) {
        if (cursor.length() > 128) throw invalidCursor();
        String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.US_ASCII);
        var parts = raw.split("\\|", -1);
        if (parts.length != 4 || !type.equals(parts[0])) throw invalidCursor();
        return parts;
    }

    private static String encode(String type, String scope, String position, String id) {
        String raw = String.join("|", type, scope, position, id);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.US_ASCII));
    }

    record PublicPosition(RoundKey round, PredictionId after) {}
}
