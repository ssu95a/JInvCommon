package ru.inversion.db;

import ru.inversion.dataset.IRowMapper;
import ru.inversion.tc.TaskContext;
import ru.inversion.dataset.parser.jdbc.PreparedSql;
import ru.inversion.utils.AutoCloseableList;
import ru.inversion.utils.converter.TypeConverter;

import java.net.URL;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Optional;

/**
 * Возвращает первую строку SELECT либо одно значение OUT или INOUT.
 *
 * <pre>{@code
 * Optional<Long> count = DBSingleResult
 *         .query(tc, "SELECT COUNT(*) FROM PERSON WHERE STATUS=:status", Long.class)
 *         .set("status", 1)
 *         .execute();
 *
 * Optional<Person> person = new DBSingleResult<>(tc, Person.class)
 *         .table()
 *         .where("PERSON_ID=:id")
 *         .set("id", personId)
 *         .execute();
 * }</pre>
 */
public class DBSingleResult<R,V>
        extends AbstractDBResult<R,V,DBSingleResult<R,V>> {

    /** Создаёт запрос из готового SELECT с указанным типом результата. */
    public static <V> DBSingleResult<Object,V> query(
            TaskContext tc, String sql, Class<V> valueClass
    ) {
        return new DBSingleResult<Object,V>(tc, valueClass).sql(sql);
    }

    /** Создаёт вызов по имени @NamedStoredProcedureQuery. */
    public static <R,V> DBSingleResult<R,V> stored(
            TaskContext tc, Class<R> runClass, String name, Class<V> valueClass
    ) {
        return new DBSingleResult<>(tc, runClass, valueClass).stored(name);
    }

    /** Создаёт вызов именованного выражения из XML. */
    public static <V> DBSingleResult<Object,V> stored(
            TaskContext tc, URL url, String name, Class<V> valueClass
    ) {
        return new DBSingleResult<Object,V>(tc, valueClass).stored(url, name);
    }

    public DBSingleResult(TaskContext tc) {
        super(tc);
    }

    public DBSingleResult(TaskContext tc, Class<V> valueClass) {
        this(tc);
        valueClass(valueClass);
    }

    public DBSingleResult(
            TaskContext tc,
            Class<R> runClass,
            Class<V> valueClass
    ) {
        this(tc, valueClass);
        runClass(runClass);
    }

    /**
     * SQL NULL в первой колонке или OUT возвращается как {@link Optional#empty()}.
     * Флаг throwOnNoDataFound относится к SELECT без строк.
     */
    public Optional<V> execute() {
        if( mode == ModeEnum.STORED )
            return executeStoredValue();

        PreparedSql sql = preparedSql();
        List<Object> values = jdbcValues(sql);

        try( PreparedStatement statement =
                     taskContext.getConnection()
                             .prepareStatement(sql.getSql()) ) {
            bind(statement, values);
            statement.setMaxRows(1);

            try( ResultSet rs = statement.executeQuery() ) {
                if( !rs.next() ) {
                    if( throwOnNoDataFound )
                        JInvDbException.throwNoDataFound(
                                sql.getSql(), values);

                    return Optional.empty();
                }

                IRowMapper<V> rowMapper = createRowMapper(rs);
                return Optional.ofNullable(rowMapper.mapRow(rs, 0));
            }
        }
        catch( Throwable failure ) {
            throw executionFailure(failure, sql, values);
        }
    }

    @SuppressWarnings("unchecked")
    private Optional<V> executeStoredValue() {
        try( AutoCloseableList resources = new AutoCloseableList(false) ) {
            Object value = executeStored(resources, false);
            return Optional.ofNullable(valueClass == null || valueClass.isInstance(value)
                    ? (V)value : TypeConverter.convert(value, valueClass));
        }
    }
}
