package ru.inversion.dataset;


import ru.inversion.utils.Tags;

import java.util.List;
import java.util.function.Function;

public class ReaderDataSet<T> extends AbstractDataSetBase<T> {

    private Function<IDataSet<T>,IDataReader<T>> readerSupplier;
    private IDataReader<T> dataReader;
    private boolean preparedPageForReader;

    private int pageSize = 50;

    public ReaderDataSet( ) {
    }

    public ReaderDataSet( Class< ? extends T > rowClass, Function< IDataSet< T >, IDataReader< T > > readerSupplier ) {
        super(rowClass);
        this.readerSupplier = readerSupplier;
    }

    public ReaderDataSet( Function< IDataSet< T >, IDataReader< T > > readerSupplier ) {
        this.readerSupplier = readerSupplier;
    }

    public void setDataReaderSupplier( Function<IDataSet<T>,IDataReader<T>> readerSupplier ) {
        this.readerSupplier = readerSupplier;
    }

    public Function<IDataSet<T>,IDataReader<T>> getDataReaderSupplier( ) {
        return this.readerSupplier;
    }

    /**
     * Устанавливает размер страницы данных при подкачке.
     * Сколько данных за один раз будет подкачено из источника данных.
     * <p>
     * @param pageSize
     *          размер страницы, должен быть > 0
     *
     * @throws IllegalArgumentException
     *          если значение меньше или равно 0
     */
    public void setPageSize( int pageSize ) {

//        if( pageSize <= 0 )
//            throw new IllegalArgumentException( Tags.PRODUCT_LABEL + "pageSize must be > 0" );

        this.pageSize = Math.max( pageSize, -1 );
    }

    /**
     * Возвращает размер страницы установленный методом {@link #setPageSize(int) }.
     * <p>
     * @return размер страницы.
     */
    public int getPageSize() {
        return pageSize;
    }

    /**
     * Версия метода setPageSize в стиле "Fluent interface".
     * <p>
     * @param pageSize
     *          размер страницы, должен быть > 0
     * @return
     *          this
     *
     * @see #setPageSize
     */
    public ReaderDataSet<T> pageSize( int pageSize ) {
        setPageSize(pageSize); return this;
    }

    /** {@inheritDoc} */
    @Override
    public void executeQuery( ) throws DataSetException {
        executeQuery( false );
    }

    @Override
    public void executeQuery( boolean readAllRecords ) throws DataSetException {
        beginReaderUse();
        try (ChangeBatch ignored = beginChanges()) {
            executeReaderQuery(readAllRecords);
        }
        finally {
            endReaderUse();
        }
    }

    private void executeReaderQuery(boolean readAllRecords) throws DataSetException {
        try {

            fireDataSetEvent( DataSetEvent.DataSetEventType.EXECUTE, true );

            if( dataReader != null ) {
                dataReader.close();
                dataReader = null;
            }
            preparedPageForReader = false;

            clear( );

            Function<IDataSet<T>,IDataReader<T>> rs = getDataReaderSupplier();

            if( rs != null ) {

                dataReader = rs.apply(this);

                swappingData( readAllRecords ? -1 : getPageSize() );

                if( getLoadedRowCount() > 0 )
                    setCurrentRowNum( 0 );

            }

            fireDataSetEvent( DataSetEvent.DataSetEventType.EXECUTE, false );

        }
        catch( Throwable th ) {
            throw new DataSetException( Tags.PRODUCT_LABEL + "Error in dataSet on executeQuery", th );
        }

    }

    @Override
    public boolean swappingData() throws DataSetException {
        return swappingData( getPageSize() );
    }

    protected boolean swappingData( int nRowCount ) throws DataSetException {
        beginReaderUse();
        try (ChangeBatch ignored = beginChanges()) {
            return readMoreRows(nRowCount);
        }
        finally {
            endReaderUse();
        }
    }

    private boolean readMoreRows(int nRowCount) throws DataSetException {
        try {
            int legacyRowIndex = Math.max(rows().size() - 1, 0);
            List<T> data = DataSetPage.readRows(dataReader, nRowCount);
            if (data == null)
                return false;
            appendPageRows(data, legacyRowIndex);
            return true;
        }
        catch (Throwable ex) {
            throw new DataSetException(Tags.PRODUCT_LABEL + "Error on swap data. dataSetName = " + getName(), ex);
        }
    }

    @Override
    DataSetPage<T> createPageRead() {
        if (dataReader == null)
            return null;
        preparedPageForReader = true;
        return new DataSetPage<>(dataReader, getPageSize(), -1, false);
    }

    @Override
    void appendPreparedPage(DataSetPage<T> page, List<T> data) {
        appendPageRows(data, Math.max(rows().size() - 1, 0));
    }

    @Override
    void closePageReader() throws DataSetException {
        IDataReader<T> reader = dataReader;
        dataReader = null;
        preparedPageForReader = false;
        if (reader != null)
            reader.close();
    }

    @Override
    public void close() throws Exception {
        checkRowMutation();
        beginReaderUse();
        try {
            if (preparedPageForReader)
                closePageReader();
        }
        finally {
            endReaderUse();
        }
    }
}
