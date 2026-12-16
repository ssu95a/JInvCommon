package ru.inversion.datacall;

import org.postgresql.util.PGobject;
import ru.inversion.meta.EntityMetadataFactory;
import ru.inversion.meta.IEntityMetaData;
import ru.inversion.meta.IEntityProperty;
import ru.inversion.meta.impl.ArrayMetaData;
import ru.inversion.meta.impl.StructMetaData;
import ru.inversion.tc.TaskContext;
import ru.inversion.utils.IJsonable;
import ru.inversion.utils.Tags;
import ru.inversion.utils.converter.TypeConverter;

import javax.json.JsonArray;
import javax.json.JsonArrayBuilder;
import javax.json.JsonNumber;
import javax.json.JsonObject;
import javax.json.JsonObjectBuilder;
import javax.json.JsonReader;
import javax.json.JsonString;
import javax.json.JsonValue;
import javax.json.spi.JsonProvider;
import javax.persistence.Entity;
import java.io.StringReader;
import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Struct;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.ZoneId;
import java.time.temporal.TemporalAccessor;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static java.time.format.DateTimeFormatter.ISO_DATE_TIME;
import static java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME;
import static java.time.format.DateTimeFormatter.ISO_LOCAL_TIME;
import static java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME;
import static java.time.format.DateTimeFormatter.ISO_OFFSET_TIME;

/** Преобразования значений на границе JSON и анонимного блока PostgreSQL. */
final class PGAnonymousSqlValues {

    static final JsonProvider JSON = JsonProvider.provider();

    private static final int JSON_STRUCT = -1024;
    private static final int JSON_ARRAY = -1025;
    private static final String IDENTIFIER = "[\\p{L}_][\\p{L}\\p{N}_]*";
    private static final String TYPE_PART = "(?:" + IDENTIFIER + "|\"" + IDENTIFIER + "\")";
    private static final Pattern TYPE_NAME = Pattern.compile(TYPE_PART + "(?:\\." + TYPE_PART + ")?");

    private PGAnonymousSqlValues() {}

    /** */
    static boolean isNativeStructured( Integer type )
    {
        return type != null && (type == Types.STRUCT || type == Types.ARRAY);
    }

    /** */
    static boolean isJsonDocument(Integer type) {
        return type != null && (type == JSON_STRUCT || type == JSON_ARRAY);
    }

    /** */
    static String nativeType(TaskContext tc, ParameterMetadata<?> parameter)
    {
        String type = parameter.getElementType();

        if( type != null)
        {
            boolean arraySuffix = parameter.getSQLType() == Types.ARRAY && type.endsWith("[]");

            String name = arraySuffix ? type.substring(0, type.length() - 2) : type;

            if( TYPE_NAME.matcher(name).matches() )
                return parameter.getSQLType() == Types.ARRAY ? arrayType(tc, type) : type;
        }
        throw new CallException(Tags.PRODUCT_LABEL + "Invalid PostgreSQL type name for parameter " + parameter.getIdentifier() + ": " + type);
    }

    /** */
    private static String arrayType(TaskContext tc, String type)
    {
        if( type.endsWith("[]") )
            return type;

        // Старые имена коллекций уже обозначают массивы.
        String mapped = tc.dialect().elementType(type);
        if( !type.equalsIgnoreCase(mapped) )
            return mapped;

        String name = type.substring(type.lastIndexOf('.') + 1);
        return name.startsWith("_") || name.startsWith("\"_") ? type : type + "[]";
    }

    // Метаданные STRUCT ожидают фактические имена схемы и типа из каталога.
    private static String metadataType(String type)
    {
        String[] parts = type.split("\\.");
        for (int i = 0; i < parts.length; i++)
        {
            String part = parts[i];
            parts[i] = part.startsWith("\"") ? part.substring(1, part.length() - 1) : part.toLowerCase(Locale.ROOT);
        }
        return String.join( ".", parts);
    }

    /** */
    static String documentInput(TaskContext tc, ParameterMetadata<?> parameter, Object value) throws SQLException {
        if( value instanceof CharSequence || value instanceof IJsonable )
        {
            String text = value instanceof IJsonable ? ((IJsonable)value).toJson() : value.toString();
            document(parse(text), parameter.getSQLType() == JSON_ARRAY);
            return text;
        }
        return input(tc, parameter, value).toString();
    }

    /** */
    static JsonValue input(TaskContext tc, ParameterMetadata<?> parameter, Object value) throws SQLException
    {
        int type = parameter.getSQLType();

        boolean array = type == Types.ARRAY || type == JSON_ARRAY;

        String elementType = parameter.getElementType();

        if( value instanceof CharSequence || value instanceof IJsonable )
        {
            String json = value instanceof IJsonable ? ((IJsonable)value).toJson() : value.toString();
            return document( parse(json), array );
        }

        if (value instanceof JsonValue)
            return document((JsonValue)value, array);

        if( value instanceof PGobject )
        {
            JsonValue json = jsonValue(tc, value);
            return isJsonDocument(type) ? document(json, array) : json;
        }

        if (!array)
            return objectValue(tc, elementType == null ? null : metadataType(elementType), value);

        String structType = elementType == null ? null : arrayStructType(tc, elementType);

        return arrayValue(tc, structType, value);
    }

    /** */
    static Object output(TaskContext tc, ParameterMetadata<?> parameter, JsonValue value) throws SQLException {
        if (value == JsonValue.NULL)
            return null;

        Class<?> javaType = parameter.getParameterType();
        Integer type = parameter.getSQLType();
        if (!isNativeStructured(type) && !isJsonDocument(type))
            return scalarValue(value, javaType);

        boolean array = type == Types.ARRAY || type == JSON_ARRAY;
        String elementType = parameter.getElementType();
        if (isJsonDocument(type)) {
            String json = ((JsonString)value).getString();
            value = document(parse(json), array);
            if (elementType == null && (javaType == null || javaType == String.class))
                return json;
            if (value == JsonValue.NULL)
                return null;
            if (javaType == JsonValue.class || javaType == (array ? JsonArray.class : JsonObject.class))
                return javaType.cast(value);
        }

        if (!array)
            return objectResult(tc, elementType == null ? null : metadataType(elementType), (JsonObject)value, javaType);

        String structType = elementType == null ? null : arrayStructType(tc, elementType);
        return arrayResult(tc, structType, (JsonArray)value, javaType);
    }

    private static String arrayStructType(TaskContext tc, String elementType) {
        String type = arrayType(tc, elementType);
        ArrayMetaData metadata = ArrayMetaData.get(tc, type.endsWith("[]") ? type : metadataType(type));
        return metadata.getBaseType() == Types.STRUCT ? metadata.getBaseTypeName() : null;
    }

    private static JsonValue parse(String text) {
        try (JsonReader reader = JSON.createReader(new StringReader(text))) {
            return reader.readValue();
        }
    }

    private static JsonValue document(JsonValue value, boolean array) {
        if (value == JsonValue.NULL || (array ? value instanceof JsonArray : value instanceof JsonObject))
            return value;
        throw new CallException(Tags.PRODUCT_LABEL + "Expected a JSON " + (array ? "array" : "object") + ", got " + value.getValueType());
    }

    private static <T> JsonObject objectValue(TaskContext tc, String type, T value) throws SQLException {
        JsonObjectBuilder json = JSON.createObjectBuilder();
        if (value instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>)value).entrySet())
                json.add((String)entry.getKey(), jsonValue(tc, entry.getValue()));
        } else if (type != null || value instanceof Struct) {
            if (type == null)
                type = metadataType(((Struct)value).getSQLTypeName());
            StructMetaData metadata = StructMetaData.get(tc, type);
            Struct struct = value instanceof Struct ? (Struct)value : metadata.map(tc, value);
            ResultSetMetaData columns = metadata.asResultSetMetaData();
            Object[] attributes = struct.getAttributes();
            for (int i = 0; i < columns.getColumnCount(); i++) {
                Object attribute = i < attributes.length ? attributes[i] : null;
                JsonValue field = attribute instanceof Date && "timestamptz".equals(columns.getColumnTypeName(i + 1))
                        ? JSON.createValue(scalarText(attribute, Types.TIMESTAMP_WITH_TIMEZONE))
                        : jsonValue(tc, attribute);
                json.add(columns.getColumnName(i + 1), field);
            }
        } else {
            @SuppressWarnings("unchecked")
            IEntityMetaData<T> metadata = EntityMetadataFactory.getEntityMetaData((Class<T>)value.getClass());
            for (IEntityProperty<T, ?> property : metadata.getPropertiesMap().values())
                json.add(property.getPropertyName(), jsonValue(tc, property.invokeGetter(value)));
        }
        return json.build();
    }

    private static boolean isArray(Object value) {
        return value instanceof Iterable || value instanceof java.sql.Array || value.getClass().isArray();
    }

    private static JsonArray arrayValue(TaskContext tc, String structType, Object value) throws SQLException {
        // Массив, переданный вызывающим кодом, остаётся в его владении.
        if (value instanceof java.sql.Array)
            value = ((java.sql.Array)value).getArray();

        JsonArrayBuilder json = JSON.createArrayBuilder();
        if (value instanceof Iterable) {
            for (Object item : (Iterable<?>)value)
                json.add(arrayItem(tc, structType, item));
        } else if (value.getClass().isArray()) {
            for (int i = 0; i < Array.getLength(value); i++)
                json.add(arrayItem(tc, structType, Array.get(value, i)));
        } else {
            throw new CallException(Tags.PRODUCT_LABEL + "Expected an array or Iterable, got " + value.getClass().getName());
        }
        return json.build();
    }

    private static JsonValue arrayItem(TaskContext tc, String structType, Object value) throws SQLException {
        if (structType == null || value == null || value instanceof JsonValue || value instanceof PGobject)
            return jsonValue(tc, value);
        if (isArray(value))
            return arrayValue(tc, structType, value);
        return objectValue(tc, structType, value);
    }

    /** */
    private static JsonValue jsonValue(TaskContext tc, Object value) throws SQLException {

        if( value == null )
            return JsonValue.NULL;

        if( value instanceof JsonValue )
            return (JsonValue)value;

        if( value instanceof IJsonable )
            return parse(((IJsonable)value).toJson());

        if( value instanceof PGobject )
        {
            PGobject pg = (PGobject)value;
            if( pg.getValue() == null )
                return JsonValue.NULL;
            return "json".equals(pg.getType()) || "jsonb".equals(pg.getType()) ? parse(pg.getValue()) : JSON.createValue(pg.getValue());
        }

        if( value instanceof Boolean)
            return (Boolean)value ? JsonValue.TRUE : JsonValue.FALSE;

        if( value instanceof BigDecimal )
            return JSON.createValue((BigDecimal)value);

        if( value instanceof BigInteger )
            return JSON.createValue((BigInteger)value);

        if( value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long )
            return JSON.createValue(((Number)value).longValue());

        if( value instanceof Float || value instanceof Double )
        {
            double number = ((Number)value).doubleValue();
            return Double.isFinite(number) ? JSON.createValue(new BigDecimal(value.toString())) : JSON.createValue(value.toString());
        }

        if( isArray(value))
            return arrayValue(tc, null, value);

        if( value instanceof Map || value instanceof Struct || value.getClass().isAnnotationPresent(Entity.class) )
            return objectValue(tc, null, value);

        return JSON.createValue(scalarText(value, null));
    }

    private static Object objectResult(TaskContext tc, String structType, JsonObject json, Class<?> javaType) throws SQLException {
        if (structType == null) {
            IEntityMetaData<?> metadata = EntityMetadataFactory.getEntityMetaData(javaType);
            return populateEntity(metadata, json);
        }

        StructMetaData metadata = StructMetaData.get(tc, structType);
        ResultSetMetaData columns = metadata.asResultSetMetaData();
        Object[] attributes = new Object[columns.getColumnCount()];
        for (int i = 0; i < attributes.length; i++) {
            JsonValue value = json.get(columns.getColumnName(i + 1));
            attributes[i] = value == null ? null : attributeValue(value, columns.getColumnTypeName(i + 1));
        }
        Struct struct = tc.dialect().createStruct(tc, structType, attributes);
        return javaType == null ? struct : metadata.map(struct, javaType);
    }

    private static <T> T populateEntity(IEntityMetaData<T> metadata, JsonObject json) {
        T value = metadata.newInstance();
        for (IEntityProperty<T, ?> property : metadata.getPropertiesMap().values()) {
            if (!property.isReadOnly()) {
                JsonValue field = json.getOrDefault(property.getPropertyName(), JsonValue.NULL);
                property.invokeSetter(value, scalarOrDocument(field, property.getType()));
            }
        }
        return value;
    }

    private static List<Object> arrayResult(TaskContext tc, String structType, JsonArray json, Class<?> javaType) throws SQLException {
        List<Object> result = new ArrayList<>(json.size());
        for (JsonValue value : json) {
            if (value == JsonValue.NULL)
                result.add(null);
            else if (value instanceof JsonArray)
                result.add(arrayResult(tc, structType, (JsonArray)value, javaType));
            else if (value instanceof JsonObject && (structType != null || javaType != null && javaType != JsonObject.class))
                result.add(objectResult(tc, structType, (JsonObject)value, javaType));
            else
                result.add(scalarOrDocument(value, javaType));
        }
        return result;
    }

    private static Object attributeValue(JsonValue value, String sqlType) {
        if (value instanceof JsonString) {
            switch (sqlType) {
                case "date": return scalarValue(value, java.sql.Date.class);
                case "timestamp": return scalarValue(value, Timestamp.class);
                case "time": return scalarValue(value, LocalTime.class);
                case "timestamptz": return scalarValue(value, OffsetDateTime.class);
                case "timetz": return scalarValue(value, OffsetTime.class);
                default: break;
            }
        }
        return scalarOrDocument(value, null);
    }

    private static Object scalarOrDocument(JsonValue value, Class<?> javaType) {
        return value instanceof JsonObject || value instanceof JsonArray ? value : scalarValue(value, javaType);
    }

    /** */
    static String scalarText(Object value, Integer sqlType)
    {
        if( value instanceof Date
            && !(value instanceof java.sql.Date || value instanceof java.sql.Time)
            && Integer.valueOf(Types.TIMESTAMP_WITH_TIMEZONE).equals(sqlType)
        )
            return ((Date)value).toInstant().toString();

        if( value instanceof Timestamp )
            return ISO_LOCAL_DATE_TIME.format(((Timestamp)value).toLocalDateTime());

        if( value instanceof java.sql.Time)
            return ISO_LOCAL_TIME.format(((java.sql.Time)value).toLocalTime());

        if( value instanceof java.sql.Date )
            return ((java.sql.Date)value).toLocalDate().toString();

        if (value instanceof Date)
            return ISO_LOCAL_DATE_TIME.format(((Date)value).toInstant().atZone(ZoneId.systemDefault()));
        if (value instanceof LocalDateTime)
            return ISO_LOCAL_DATE_TIME.format((LocalDateTime)value);
        if (value instanceof LocalTime)
            return ISO_LOCAL_TIME.format((LocalTime)value);
        if (value instanceof OffsetDateTime)
            return ISO_OFFSET_DATE_TIME.format((OffsetDateTime)value);
        if (value instanceof OffsetTime)
            return ISO_OFFSET_TIME.format((OffsetTime)value);
        return value.toString();
    }

    /** Преобразует ISO-строки PostgreSQL без потери дробной части времени. */
    private static Object scalarValue( JsonValue value, Class<?> javaType )
    {
        switch (value.getValueType()) {
            case NULL:
                return null;
            case STRING:
                String text = ((JsonString)value).getString();
                if (javaType == null || javaType == String.class)
                    return text;
                if (javaType == Timestamp.class || javaType == Date.class)
                {
                    if (text.indexOf('T') >= 0) {
                        TemporalAccessor parsed = ISO_DATE_TIME.parseBest(text, OffsetDateTime::from, LocalDateTime::from);
                        Timestamp timestamp = parsed instanceof OffsetDateTime
                                ? Timestamp.from(((OffsetDateTime)parsed).toInstant()) : Timestamp.valueOf((LocalDateTime)parsed);
                        return javaType == Date.class ? new Date(timestamp.getTime()) : timestamp;
                    }
                    if (javaType == Date.class && text.length() == 10)
                        return Date.from(LocalDate.parse(text).atStartOfDay(ZoneId.systemDefault()).toInstant());
                }
                if (javaType == java.sql.Time.class && !text.isEmpty())
                    return java.sql.Time.valueOf(LocalTime.parse(text));
                if (javaType == OffsetTime.class && !text.isEmpty())
                    return OffsetTime.parse(text);
                return TypeConverter.convert(text, javaType);
            case NUMBER:
                JsonNumber number = (JsonNumber)value;
                if (javaType != null)
                    return TypeConverter.convert(number.bigDecimalValue(), javaType);
                if (number.isIntegral() && number.bigIntegerValue().bitLength() <= 63)
                    return number.longValueExact();
                return number.bigDecimalValue();
            case TRUE:
            case FALSE:
                boolean flag = value == JsonValue.TRUE;
                return javaType == null ? flag : TypeConverter.convert(flag, javaType);
            default:
                throw new CallException(Tags.PRODUCT_LABEL + "Expected a scalar PostgreSQL result: " + value.getValueType());
        }
    }
}
