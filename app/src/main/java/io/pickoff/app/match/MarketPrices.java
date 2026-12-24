package io.pickoff.app.match;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** 한 회차의 게시 가격. 제공 중단 상태에서도 마지막 유효 세트의 출처·시각·값을 보존한다. */
public record MarketPrices(SelectionRule rule, Basis basis, Availability availability,
                           @Nullable @Valid Quote lastQuote, @Nullable Instant lastRequestAt) {
    public enum SelectionRule { THREE_WAY, TWO_WAY }

    public enum Side { HOME, DRAW, AWAY }

    public enum Basis { REGULATION, INCLUDING_OVERTIME }

    public enum Availability { WAITING, OPEN, SUSPENDED }

    public sealed interface QuoteSource {
        record StatPal(String bookmakerId, String bookmakerName, @Nullable Instant quotedAt) implements QuoteSource {}

        record Manual(ManualFixtureCommand command) implements QuoteSource {}
    }

    /** 같은 공급자 응답 또는 운영 명령의 DECIMAL(16,6) 세트다. TWO_WAY의 무승부 값은 null이다. */
    public record Quote(
            @NotNull @DecimalMin("1") @Digits(integer = 10, fraction = 6) BigDecimal home,
            @Nullable @DecimalMin("1") @Digits(integer = 10, fraction = 6) BigDecimal draw,
            @NotNull @DecimalMin("1") @Digits(integer = 10, fraction = 6) BigDecimal away,
            @NotNull QuoteSource source,
            Instant checkedAt, Instant publishedAt
    ) {}
}
