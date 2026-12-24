package io.pickoff.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.pickoff.app.common.id.FixtureId;
import io.pickoff.app.common.id.MemberId;
import io.pickoff.app.common.id.PredictionId;
import io.pickoff.app.match.RoundKey;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class CommonTypesTest {
    private static final FixtureId FIXTURE = new FixtureId(BigInteger.valueOf(301));
    private static final ValidatorFactory FACTORY = Validation.buildDefaultValidatorFactory();
    private static final Validator VALIDATOR = FACTORY.getValidator();

    @AfterAll
    static void closeValidatorFactory() {
        FACTORY.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "9223372036854775808", "18446744073709551615"})
    void idsPreserveTheDatabaseValue(BigInteger value) {
        var member = new MemberId(value);
        var fixture = new FixtureId(value);
        var prediction = new PredictionId(value);

        assertEquals(value, member.value());
        assertEquals(value, fixture.value());
        assertEquals(value, prediction.value());
        for (var id : List.of(member, fixture, prediction)) {
            assertTrue(VALIDATOR.validate(id).isEmpty());
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"-1", "0", "18446744073709551616"})
    void idConstraintsRejectUnassignedAndOutOfRangeValues(BigInteger value) {
        for (var id : List.of(new MemberId(value), new FixtureId(value), new PredictionId(value))) {
            assertFalse(VALIDATOR.validate(id).isEmpty());
        }
    }

    @Test
    void roundIdentityIncludesBothFixtureAndRoundNumber() {
        var first = new RoundKey(FIXTURE, 1);
        var same = new RoundKey(new FixtureId(BigInteger.valueOf(301)), 1);

        assertEquals(first, same);
        assertEquals(first.hashCode(), same.hashCode());
        assertNotEquals(first, new RoundKey(FIXTURE, 2));
        assertNotEquals(first, new RoundKey(new FixtureId(BigInteger.valueOf(302)), 1));
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 2_147_483_648L, 4_294_967_295L})
    void roundNumbersPreserveTheDatabaseValue(long roundNo) {
        var key = new RoundKey(FIXTURE, roundNo);
        assertEquals(roundNo, key.roundNo());
        assertTrue(VALIDATOR.validate(key).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 4_294_967_296L})
    void roundConstraintsRejectOutOfRangeNumbers(long roundNo) {
        assertFalse(VALIDATOR.validate(new RoundKey(FIXTURE, roundNo)).isEmpty());
    }

    @Test
    void roundConstraintsRequireAValidFixtureId() {
        assertFalse(VALIDATOR.validate(new RoundKey(null, 1)).isEmpty());
        assertFalse(VALIDATOR.validate(new RoundKey(new FixtureId(BigInteger.ZERO), 1)).isEmpty());
    }
}
