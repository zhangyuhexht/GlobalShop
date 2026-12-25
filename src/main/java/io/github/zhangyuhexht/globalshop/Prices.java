package io.github.zhangyuhexht.globalshop;

import java.math.BigDecimal;
import java.math.RoundingMode;

import static io.github.zhangyuhexht.globalshop.MarketData.Rejected;

final class Prices {
    private Prices() {}

    record Rules(double maxUnit, double maxTotal, double feePercent, int maxQuantity, int digits) {}
    record Quote(double total, double fee, double proceeds) {}

    static double parse(String input, Rules rules) {
        try {
            double price = new BigDecimal(input.strip()).doubleValue();
            checkUnit(price, rules);
            return price;
        } catch (NumberFormatException exception) {
            throw new Rejected("invalid-price");
        }
    }

    static Quote quote(double unit, int quantity, Rules rules) {
        checkUnit(unit, rules);
        if (quantity < 1) {
            throw new Rejected("invalid-quantity");
        }
        BigDecimal total = amount(unit, quantity);
        double gross = total.doubleValue();
        if (!Double.isFinite(gross) || gross <= 0 || total.compareTo(BigDecimal.valueOf(rules.maxTotal())) > 0) {
            throw new Rejected("total-limit");
        }
        BigDecimal fee = total.multiply(BigDecimal.valueOf(rules.feePercent())).movePointLeft(2);
        if (rules.digits() >= 0) {
            fee = fee.setScale(rules.digits(), RoundingMode.DOWN);
        }
        double chargedFee = fee.doubleValue();
        double proceeds = total.subtract(BigDecimal.valueOf(chargedFee)).max(BigDecimal.ZERO).doubleValue();
        return new Quote(gross, chargedFee, proceeds);
    }

    static BigDecimal amount(double unit, int quantity) {
        return BigDecimal.valueOf(unit).multiply(BigDecimal.valueOf(quantity));
    }

    private static void checkUnit(double price, Rules rules) {
        if (!Double.isFinite(price) || price <= 0 || price > rules.maxUnit()) {
            throw new Rejected("invalid-price");
        }
        if (rules.digits() >= 0 && BigDecimal.valueOf(price).stripTrailingZeros().scale() > rules.digits()) {
            throw new Rejected("price-precision");
        }
    }
}
