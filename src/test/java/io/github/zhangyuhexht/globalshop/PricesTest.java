package io.github.zhangyuhexht.globalshop;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PricesTest {
    private final Prices.Rules rules = new Prices.Rules(100, 1000, 2.5, 9999, 2);

    @Test
    void rejectsNonpositiveNonfiniteAndOutOfRangePrices() {
        for (String invalid : new String[]{"0", "-1", "NaN", "Infinity", "1e400", "1e-400", "101", "0.001"}) {
            assertThrows(MarketData.Rejected.class, () -> Prices.parse(invalid, rules), invalid);
        }
        assertThrows(MarketData.Rejected.class, () -> Prices.quote(100, 11, rules));
        assertThrows(MarketData.Rejected.class, () -> Prices.quote(100, 0, rules));
    }

    @Test
    void calculatesCentsForOverstackWithoutBinaryMultiplicationDrift() {
        Prices.Quote quote = Prices.quote(Prices.parse("0.10", rules), 99, rules);
        assertEquals(9.90, quote.total());
        assertEquals(0.24, quote.fee());
        assertEquals(9.66, quote.proceeds());
    }
}
