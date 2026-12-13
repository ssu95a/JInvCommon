package ru.inversion.db;

import ru.inversion.dataset.IRowMapper;
import ru.inversion.tc.TaskContext;
import ru.inversion.dataset.parser.jdbc.PreparedSql;
import ru.inversion.utils.AutoCloseableList;

import java.net.URL;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Построчное чтение SELECT или OUT-курсора.
 *
 * <p>При исчерпании строк закрывает JDBC-ресурсы. Для досрочного выхода
 * используйте try-with-resources. OUT-курсор передаётся как {@link ResultSet},
 * а этот класс преобразует его строки в результат.</p>
 *
 * <pre>{@code
 * DBIterResult.query(tc, "SELECT ID FROM PERSON WHERE STATUS=:status", Long.class)
 *         .set("status", 1)
 *         .forEachRow(this::acceptId);
 *
 * try (DBIterResult<Object,Person> query =
 *              new DBIterResult<>(tc, Person.class)) {
 *     Iterator<Person> rows = query.table()
 *             .where("STATUS=:status")
 *             .set("status", 1)
 *             .execute();
 *     rows.forEachRemaining(this::accept);
 * }
 * }</pre>
 */
public class DBIterResult<R,V>
        extends AbstractDBResult<R,V,DBIterResult<R,V>> {

    private int fetchSize;
    private Cursor current;

    /** Создаёт запрос из готового SELECT с указанным типом строки. */
    public static <V> DBIterResult<Object,V> query(
            TaskContext tc, String sql, Class<V> valueClass
    ) {
        return new DBIterResult<Object,V>(tc, valueClass).sql(sql);
    }

    /** Создаёт вызов по имени @NamedStoredProcedureQuery с OUT-курсором. */
    public static <R,V> DBIterResult<R,V> stored(
            TaskContext tc, Class<R> runClass, String name, Class<V> valueClass
    ) {
        return new DBIterResult<>(tc, runClass, valueClass).stored(name);
    }

    /** Создаёт вызов выражения с OUT-курсором из XML. */
    public static <V> DBIterResult<Object,V> stored(
            TaskContext tc, URL url, String name, Class<V> valueClass
    ) {
        return new DBIterResult<Object,V>(tc, valueClass).stored(url, name);
    }

    public DBIterResult(TaskContext tc) {
        super(tc);
    }

    public DBIterResult(TaskContext tc, Class<V> valueClass) {
        this(tc);
        valueClass(valueClass);
    }

    public DBIterResult(
            TaskContext tc,
            Class<R> runClass,
            Class<V> valueClass
    ) {
        this(tc, valueClass);
        runClass(runClass);
    }

    /** Размер порции SELECT. Ноль оставляет настройку JDBC-драйвера. */
    public DBIterResult<R,V> fetchSize(int fetchSize) {
        if( fetchSize < 0 )
            throw new IllegalArgumentException(
                    "fetchSize must be >= 0");

        this.fetchSize = fetchSize;
        return this;
    }

    /** Выполняет запрос и закрывает курсор, в том числе при ошибке обработчика. */
    public void forEachRow(Consumer<? super V> action) {
        Objects.requireNonNull(action, "action");
        try( DBIterResult<R,V> query = this ) {
            query.execute().forEachRemaining(action);
        }
    }

    /** Открывает итератор для SELECT или OUT-курсора. */
    public Iterator<V> execute() {
        close();

        boolean stored = mode == ModeEnum.STORED;
        PreparedSql sql = stored ? null : preparedSql();
        List<Object> values = stored ? null : jdbcValues(sql);
        AutoCloseable owner = null;
        ResultSet rs = null;

        try {
            if( stored ) {
                AutoCloseableList resources = new AutoCloseableList(false);
                owner = resources;
                rs = (ResultSet)executeStored(resources, true);
            }
            else {
                PreparedStatement statement = taskContext.getConnection().prepareStatement(sql.getSql());
                owner = statement;
                bind(statement, values);
                if( fetchSize > 0 )
                    statement.setFetchSize(fetchSize);
                rs = statement.executeQuery();
            }

            IRowMapper<V> rowMapper = rs == null ? null : createRowMapper(rs);

            Cursor cursor = new Cursor(
                    owner, rs, rowMapper, sql, values);
            owner = null;
            rs = null;
            current = cursor;

            if( !cursor.advance() ) {
                cursor.close();
                if( throwOnNoDataFound )
                    JInvDbException.throwNoDataFound(stored ? null : sql.getSql(), values);

                return Collections.emptyIterator();
            }

            return cursor;
        }
        catch( Throwable failure ) {
            closeAfterFailure(stored ? null : rs, owner, failure);
            current = null;
            if( stored && failure instanceof RuntimeException )
                throw (RuntimeException)failure;
            throw executionFailure(failure, sql, values);
        }
    }

    @Override
    public void close() {
        Cursor cursor = current;
        current = null;

        if( cursor != null )
            cursor.close();
    }

    private void cursorClosed(Cursor cursor) {
        if( current == cursor )
            current = null;
    }

    private static void closeAfterFailure(
            ResultSet rs,
            AutoCloseable owner,
            Throwable failure
    ) {
        Throwable closeFailure = closeResources(rs, owner);
        if( closeFailure != null && closeFailure != failure )
            failure.addSuppressed(closeFailure);
    }

    private static Throwable closeResources(ResultSet rs, AutoCloseable owner) {
        try( AutoCloseable execution = owner; ResultSet rows = rs ) {
            return null;
        }
        catch( Throwable failure ) {
            return failure;
        }
    }

    private final class Cursor implements Iterator<V> {
        private AutoCloseable owner;
        private ResultSet rs;
        private final IRowMapper<V> rowMapper;
        private final PreparedSql sql;
        private final List<Object> values;

        private int rowNumber;
        private boolean ready;

        private Cursor(
                AutoCloseable owner,
                ResultSet rs,
                IRowMapper<V> rowMapper,
                PreparedSql sql,
                List<Object> values
        ) {
            this.owner = owner;
            this.rs = rs;
            this.rowMapper = rowMapper;
            this.sql = sql;
            this.values = values;
        }

        @Override
        public boolean hasNext() {
            return ready || advance();
        }

        @Override
        public V next() {
            if( !hasNext() )
                throw new NoSuchElementException();

            try {
                V value = rowMapper.mapRow(rs, rowNumber++);
                ready = false;
                return value;
            }
            catch( Throwable failure ) {
                closeAfterFailure(failure);
                throw executionFailure(failure, sql, values);
            }
        }

        private boolean advance() {
            if( ready )
                return true;
            if( rs == null )
                return false;

            try {
                ready = rs.next();
                if( !ready )
                    close();
                return ready;
            }
            catch( Throwable failure ) {
                closeAfterFailure(failure);
                throw executionFailure(failure, sql, values);
            }
        }

        private void closeAfterFailure(Throwable failure) {
            Throwable closeFailure = release();
            if( closeFailure != null && closeFailure != failure )
                failure.addSuppressed(closeFailure);
        }

        private void close() {
            Throwable failure = release();
            if( failure != null )
                throw executionFailure(failure, sql, values);
        }

        private Throwable release() {
            ResultSet currentResultSet = rs;
            AutoCloseable currentOwner = owner;
            rs = null;
            owner = null;
            ready = false;
            cursorClosed(this);
            // OUT-курсоры закрывает список ресурсов DataCall.
            return closeResources(sql == null ? null : currentResultSet, currentOwner);
        }
    }
}
