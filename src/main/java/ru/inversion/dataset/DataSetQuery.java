package ru.inversion.dataset;

import ru.inversion.utils.Tags;

import java.util.Collections;
import java.util.List;
import java.util.function.Supplier;

/**
 * Подготовленный SQL-запрос DataSet. Рабочий поток вызывает только {@link #read()}.
 * Владелец DataSet применяет или отклоняет операцию после завершения чтения.
 */
public final class DataSetQuery<P> {

    private enum State { READY, READING, READ, FAILED, RESOLVED }

    private Supplier<ISQLDataReader<P>> createReader;
    private List<Object> jdbcValues;
    private final int count;
    private final long limit;
    private final boolean singleRow;
    final Integer previousExecuteCount;

    private State state = State.READY;
    private ISQLDataReader<P> reader;
    private List<P> rows;

    DataSetQuery(Supplier<ISQLDataReader<P>> createReader, List<Object> jdbcValues,
                 int count, long limit, boolean singleRow, Integer previousExecuteCount) {
        this.createReader = createReader;
        this.jdbcValues = jdbcValues;
        this.count = count;
        this.limit = limit;
        this.singleRow = singleRow;
        this.previousExecuteCount = previousExecuteCount;
    }

    /** Синхронно исполняет запрос и читает первую страницу. Вызывается один раз. */
    public void read() throws DataSetException {
        Supplier<ISQLDataReader<P>> factory;
        List<Object> values;
        synchronized (this) {
            if (state != State.READY)
                throw new IllegalStateException("Чтение запроса уже начато или операция завершена");
            state = State.READING;
            factory = createReader;
            values = jdbcValues;
            createReader = null;
            jdbcValues = null;
        }

        ISQLDataReader<P> source = null;
        List<P> result = null;
        try {
            source = factory.get();
            source.executeQuery(values);
            List<P> data = DataSetPage.readRows(source, count);
            if (data != null) {
                SQLDataSet.checkFetchLimit(data.size(), limit);
                if (singleRow) {
                    ISQLDataReader<P> singleRowReader = source;
                    source = null;
                    singleRowReader.close();
                }
            }
            result = data == null ? Collections.emptyList() : data;
        }
        catch (DataSetException | RuntimeException | Error failure) {
            SQLDataSet.closeReaderAfterFailure(source, failure);
            if (failure instanceof Error)
                throw (Error) failure;
            throw new DataSetException(Tags.PRODUCT_LABEL + "Error reading prepared DataSet query", failure);
        }
        finally {
            synchronized (this) {
                reader = result == null ? null : source;
                rows = result;
                state = result == null ? State.FAILED : State.READ;
            }
        }
    }

    synchronized List<P> completedRows() {
        if (state != State.READ)
            throw new IllegalStateException("Запрос должен быть успешно прочитан перед применением");
        return rows;
    }

    synchronized ISQLDataReader<P> resolve() {
        if (state == State.READING || state == State.RESOLVED)
            throw new IllegalStateException("Нельзя завершить запрос во время чтения или после завершения");
        ISQLDataReader<P> result = reader;
        state = State.RESOLVED;
        reader = null;
        rows = null;
        createReader = null;
        jdbcValues = null;
        return result;
    }
}
