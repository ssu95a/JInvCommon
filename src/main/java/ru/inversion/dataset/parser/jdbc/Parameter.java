package ru.inversion.dataset.parser.jdbc;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * Источник значения для одного JDBC-плейсхолдера в подготовленном SQL.
 * Позиция плейсхолдера определяется местом в списке параметров.
 */
public final class Parameter {

    /** Параметр без локального SQL-фрагмента. */
    public static final int GLOBAL_SOURCE = -1;

    public enum Kind {
        /** Исходный анонимный параметр {@code ?}. */
        POSITIONAL,

        /** Именованный параметр {@code :name}. */
        NAMED,

        /** Нумерованный параметр {@code $n}. */
        NUMBERED,

        /** Литерал, заменённый параметром при автопараметризации. */
        LITERAL
    }

    private final Kind kind;
    private final String name;
    private final int number;
    private final Object value;
    private final int sourceId;

    private Parameter(Kind kind, String name, int number, Object value, int sourceId) {
        if (sourceId < GLOBAL_SOURCE)
            throw new IllegalArgumentException("Invalid parameter sourceId: " + sourceId);

        this.kind = kind;
        this.name = name;
        this.number = number;
        this.value = value;
        this.sourceId = sourceId;
    }

    /**
     * Исходный {@code ?}. Индекс источника здесь не хранится:
     * потребитель нумерует только POSITIONAL с нуля в порядке итогового списка.
     */
    public static Parameter positional() {
        return positional(GLOBAL_SOURCE);
    }

    /**
     * @deprecated source ownership is ignored by the current execution model.
     */
    @Deprecated
    public static Parameter positional(int sourceId) {
        return new Parameter(Kind.POSITIONAL, null, 0, null, sourceId);
    }

    /** Имя без префикса {@code :}; сохраняется без нормализации. */
    public static Parameter named(String name) {
        return named(name, GLOBAL_SOURCE);
    }

    /** Именованный параметр с индексом исходного SQL-фрагмента. */
    public static Parameter named(String name, int sourceId) {
        Objects.requireNonNull(name, "name");
        if (name.isEmpty() || name.charAt(0) == ':') {
            throw new IllegalArgumentException(
                    "Parameter name must be non-empty and without ':' prefix");
        }
        return new Parameter(Kind.NAMED, name, 0, null, sourceId);
    }

    /** Исходный номер {@code n} из {@code $n}, начиная с единицы. */
    public static Parameter numbered(int number) {
        return numbered(number, GLOBAL_SOURCE);
    }

    /** Нумерованный параметр из распознанного SQL-токена {@code $n}. */
    public static Parameter numbered(String text) {
        return numbered(numberedIndex(text) + 1);
    }

    /** Индекс с нуля из распознанного SQL-токена {@code $n}. */
    public static int numberedIndex(String text) {
        try {
            return Integer.parseInt(text.substring(1)) - 1;
        }
        catch (NumberFormatException ex) {
            throw new IllegalArgumentException(
                    "Invalid numbered parameter: " + text, ex);
        }
    }

    /**
     * @deprecated source ownership is ignored by the current execution model.
     */
    @Deprecated
    public static Parameter numbered(int number, int sourceId) {
        if (number < 1) {
            throw new IllegalArgumentException("Parameter number must be positive");
        }
        return new Parameter(Kind.NUMBERED, null, number, null, sourceId);
    }

    /**
     * Уже разобранное значение литерала: String, Integer, Long или BigDecimal.
     * Принимаются только сами эти классы. Значение не преобразуется.
     * Значение null не допускается.
     */
    public static Parameter literal(Object value) {
        return literal(value, GLOBAL_SOURCE);
    }

    /**
     * @deprecated source ownership is ignored by the current execution model.
     */
    @Deprecated
    public static Parameter literal(Object value, int sourceId) {
        Objects.requireNonNull(value, "value");
        Class<?> type = value.getClass();
        if (type != String.class && type != Integer.class && type != Long.class && type != BigDecimal.class) {
            throw new IllegalArgumentException("Unsupported literal type: " + type.getName());
        }
        return new Parameter(Kind.LITERAL, null, 0, value, sourceId);
    }

    public Kind getKind() {
        return kind;
    }

    /** Имя без {@code :}. Доступно только для NAMED. */
    public String getName() {
        requireKind(Kind.NAMED);
        return name;
    }

    /** Номер из {@code $n}, начиная с единицы. Доступен только для NUMBERED. */
    public int getNumber() {
        requireKind(Kind.NUMBERED);
        return number;
    }

    /** Индекс с нуля для чтения значения из набора параметров. */
    public int getNumberedIndex() {
        return getNumber() - 1;
    }

    /** Разобранная константа. Доступна только для LITERAL. */
    public Object getValue() {
        requireKind(Kind.LITERAL);
        return value;
    }

    /** Индекс исходного SQL-фрагмента или {@link #GLOBAL_SOURCE}. */
    public int getSourceId() {
        return sourceId;
    }

    private void requireKind(Kind expected) {
        if (kind != expected) {
            throw new IllegalStateException("Expected " + expected + ", actual " + kind);
        }
    }
}
