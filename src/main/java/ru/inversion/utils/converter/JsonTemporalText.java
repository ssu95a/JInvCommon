package ru.inversion.utils.converter;

import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneId;
import java.util.Date;

import static java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME;
import static java.time.format.DateTimeFormatter.ISO_LOCAL_TIME;
import static java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME;
import static java.time.format.DateTimeFormatter.ISO_OFFSET_TIME;

/** Формат дат и времени при передаче через JSON. */
public final class JsonTemporalText {

    private JsonTemporalText() { }

    /** Возвращает ISO-строку или null, если значение имеет другой тип. */
    public static String format(Object value, Integer sqlType) {
        if (value instanceof java.sql.Date)
            return ((java.sql.Date)value).toLocalDate().toString();
        if (value instanceof Time)
            return ISO_LOCAL_TIME.format(((Time)value).toLocalTime());

        if (value instanceof Date) {
            if (sqlType != null && sqlType == Types.TIMESTAMP_WITH_TIMEZONE)
                return ((Date)value).toInstant().toString();
            if (value instanceof Timestamp)
                return ISO_LOCAL_DATE_TIME.format(((Timestamp)value).toLocalDateTime());
            return ISO_LOCAL_DATE_TIME.format(((Date)value).toInstant().atZone(ZoneId.systemDefault()));
        }

        if (value instanceof LocalDate || value instanceof Instant)
            return value.toString();
        if (value instanceof LocalDateTime)
            return ISO_LOCAL_DATE_TIME.format((LocalDateTime)value);
        if (value instanceof LocalTime)
            return ISO_LOCAL_TIME.format((LocalTime)value);
        if (value instanceof OffsetDateTime)
            return ISO_OFFSET_DATE_TIME.format((OffsetDateTime)value);
        if (value instanceof OffsetTime)
            return ISO_OFFSET_TIME.format((OffsetTime)value);

        return null;
    }
}
