package ru.inversion.dataset;

import java.util.List;
import java.util.Objects;

/**
 * Одна операция чтения из уже открытого reader. Вызывающая сторона передаёт
 * её worker и возвращает владельцу DataSet для применения или отказа.
 * Рабочий поток вызывает только {@link #read()}.
 */
public final class DataSetPage<P> {

    private enum State { READY, READING, READ, FAILED, RESOLVED }

    private IDataReader<P> reader;
    private final int count;
    final long maxFetchSize;
    final boolean singleRow;

    private State state = State.READY;
    private List<P> rows;

    DataSetPage(IDataReader<P> reader, int count, long maxFetchSize, boolean singleRow) {
        this.reader = reader;
        this.count = count;
        this.maxFetchSize = maxFetchSize;
        this.singleRow = singleRow;
    }

    /** Синхронно читает страницу. Вызывается один раз. После ошибки страницу нужно отклонить. */
    public void read() throws DataSetException {
        IDataReader<P> source;
        synchronized (this) {
            if (state != State.READY)
                throw new IllegalStateException("Чтение страницы уже начато или операция завершена");
            state = State.READING;
            source = reader;
        }

        List<P> result = null;
        boolean success = false;
        try {
            result = readRows(source, count);
            success = true;
        }
        catch (RuntimeException failure) {
            throw new DataSetException("Ошибка чтения страницы DataSet", failure);
        }
        finally {
            synchronized (this) {
                rows = result;
                state = success ? State.READ : State.FAILED;
            }
        }
    }

    /** null означает EOF на входе. Прочитанная пустая страница остаётся пустым списком. */
    static <P> List<P> readRows(IDataReader<P> reader, int count) {
        if (reader == null || reader.isEOF())
            return null;
        return Objects.requireNonNull(reader.getNextPage(count), "Страница IDataReader");
    }

    synchronized List<P> takeRows() {
        if (state != State.READ)
            throw new IllegalStateException("Страница должна быть успешно прочитана перед применением");
        List<P> result = rows;
        resolve();
        return result;
    }

    /** Возвращает true, если reader нужно закрыть из-за возможного продвижения курсора. */
    synchronized boolean discard() {
        if (state == State.READING || state == State.RESOLVED)
            throw new IllegalStateException("Нельзя отклонить страницу во время чтения или после завершения");
        boolean started = state != State.READY;
        resolve();
        return started;
    }

    private void resolve() {
        state = State.RESOLVED;
        reader = null;
        rows = null;
    }
}
