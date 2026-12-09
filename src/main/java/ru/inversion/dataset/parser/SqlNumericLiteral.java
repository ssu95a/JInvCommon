package ru.inversion.dataset.parser;

import java.math.BigDecimal;

/** Java-тип уже распознанного числового литерала SQL. */
public final class SqlNumericLiteral {

    private SqlNumericLiteral() {
    }

    /** Целые вне диапазона long остаются в SQL, их тип определит СУБД. */
    public static Number parse(String text) {
        if (text.indexOf('.') >= 0 || text.indexOf('e') >= 0 || text.indexOf('E') >= 0)
            return new BigDecimal(text);

        final long value;
        try {
            value = Long.parseLong(text);
        }
        catch (NumberFormatException ex) {
            return null;
        }

        if (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE)
            return Integer.valueOf((int)value);

        return Long.valueOf(value);
    }
}
