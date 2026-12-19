package ru.inversion.dataset;

import ru.inversion.utils.S;
import ru.inversion.utils.U;
import ru.inversion.utils.lstn.IListenerManEvent;
import ru.inversion.utils.lstn.ListenerManFactory;

import java.util.*;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static ru.inversion.dataset.DataSetChange.Kind.*;

/**
 * Базовый класс с общей, для многих видов DataSet, функциональностью.
 * <p>
 * @author sulimoff
 */
public abstract class AbstractDataSetBase<P> extends AbstractDSBase<P> implements IDataSet<P> {

	/**
     * Фабрика для создания коллекций хранения записей внутри DataSet.
     * <P>
     * Необходима если будет потребность сменить тип коллекции для хранения записей.
     * (пока такой потребности нет)
     */
	static private IDataSetListFactory g_listFactory = new IDataSetListFactory() {

		@Override
		public <T> List<T> createDataSetList() {
			//return new LinkedList<>(); //ArrayList<T>();
			//return new PageList<>(50); //ArrayList<T>();
			return new ArrayList<>( );
			//return Collections.synchronizedList( new ArrayList<>( ) );
		}
		@Override
		public <T> List<T> createDataSetList(List<T> copyFrom) {
			return new ArrayList<>( copyFrom );
		}

        @Override
        public <T> List<T> createDataSetList(int size) {
			return new ArrayList<>(size);
        }
	};

	public static void setDataSetListFactory( IDataSetListFactory listFactory ) {
		g_listFactory = listFactory;
	}

	public static IDataSetListFactory getDataSetListFactory( ) {
		return g_listFactory;
	}

    /**
     * Тип записи содержащихся в DataSet.
     * <p>
     * @see #setRowClass
     * @see #getRowClass
     */
	//private	Class<? super T> rowClass;

    /**
     * Коллекция записей содержащихся в DataSet.
     */
	final private List<P> rows;
    private Consumer<DataSetChange<P>> changeListener;
    private ChangeBatch changeBatch;
    private Object pendingRead;
    private int readerUseDepth;


    /**
     * Текущий номер записи в DataSet.
     */
	private int currentRowNum = -1;

    /**
     * Коллекция слушателей событий самого DataSet.
     * <p>
     * @see IDataSetListener
     * @see DataSetEvent
     */
    final private IListenerManEvent<IDataSetListener,   DataSetEvent> dataSetListeners =
            ListenerManFactory.createListenerManEvent( IDataSetListener::dataSetChanged );

    /**
     * Коллекция слушателей событий связанных с записями DataSet
     * <p>
     * @see IDataSetRowListener
     * @see DataSetRowEvent
     */
    final private IListenerManEvent<IDataSetRowListener< P >,DataSetRowEvent< P >> dataSetRowListeners =
            ListenerManFactory.<IDataSetRowListener< P >,DataSetRowEvent< P >>createListenerManEvent( IDataSetRowListener< P >::rowOperation );

    /**
     * Коллекция слушателей событий связанных с событиями навигации DataSet
     * @see IDataSetNavigationListener
     * @see DataSetNavigationEvent
     */
    final private IListenerManEvent<IDataSetNavigationListener< P >,DataSetNavigationEvent< P >> navigationListeners =
            ListenerManFactory.createListenerManEvent( IDataSetNavigationListener< P >::navigated );

    /**
     * Создает DataSet с типом строки и начальной коллекцией записей.
     *
     * @param rowClass
     *        тип записи DataSet
     *
     * @param rows
     *        Первоначальная коллекция с записями
     *
     * @param doCopy
     *        Признак копировать данные из переданной коллекции или использовать переданную коллекцию в качестве внутренней.
     *        {@code true } - копировать
     *        {@code false} - использовать
     */
    @SuppressWarnings("unchecked")
	public AbstractDataSetBase( Class<? extends P > rowClass, List<P> rows, boolean doCopy )
	{
        super( rowClass );

        if( doCopy )
            this.rows = rows == null ? getDataSetListFactory().createDataSetList()
                    : getDataSetListFactory().createDataSetList(rows);
        else
            this.rows = rows != null ? rows : getDataSetListFactory().createDataSetList();

        if( this.rowClass == null && !this.rows.isEmpty() )
            this.rowClass = U.<P,Class>callIfNotNull(U.firstNotNull(this.rows), P::getClass);
	}

    /** */
	public AbstractDataSetBase( List<P> rows, boolean doCopy ) {
        this( null, rows, doCopy );
	}

    /** */
	public AbstractDataSetBase( Class<? extends P >  rowClass ) {
        super(rowClass);
		this.rows = getDataSetListFactory().createDataSetList();
	}

    /** */
	public AbstractDataSetBase( ) {
        this(null);
	}

    /**
     * Устанавливает синхронного слушателя завершённых изменений строк и курсора.
     * Передача null снимает подписку. Слушатель вызывается в потоке операции.
     * Во время уведомления допустимо читать DataSet. Изменения напрямую через
     * getRows() или переданную извне коллекцию не формируют события.
     */
    public final void setChangeListener(Consumer<DataSetChange<P>> listener) {
        if (changeBatch != null)
            throw new IllegalStateException("DataSet выполняет операцию");
        changeListener = listener;
    }

    final boolean hasChangeListener() {
        return changeListener != null;
    }

    final void checkRowMutation() {
        if (changeBatch != null && changeBatch.inCallback)
            throw new IllegalStateException("Нельзя менять строки DataSet из его обратного вызова");
    }

    final ChangeBatch beginChanges() {
        checkRowMutation();
        if (changeListener == null || changeBatch != null)
            return null;
        return changeBatch = new ChangeBatch();
    }

    /**
     * Готовит чтение следующей страницы из уже исполненного запроса. Возвращает
     * null при отсутствии reader. Вызывается владельцем DataSet между операциями.
     * Страницу нужно применить или отклонить, прежде чем снова использовать reader.
     */
    public final DataSetPage<P> preparePage() {
        checkReadPreparation();
        DataSetPage<P> page = createPageRead();
        setPendingRead(page);
        return page;
    }

    /**
     * Применяет страницу синхронно. Перед вызовом владелец проверяет актуальность
     * запроса. Возвращает false при EOF до начала чтения, как swappingData().
     */
    public final boolean applyPage(DataSetPage<P> page) throws DataSetException {
        requirePendingRead(page);
        try (ChangeBatch ignored = beginChanges()) {
            List<P> data = page.takeRows();
            setPendingRead(null);
            if (data == null)
                return false;

            beginReaderUse();
            try {
                appendPreparedPage(page, data);
                return true;
            }
            catch (DataSetException | RuntimeException | Error failure) {
                try {
                    closePageReader();
                }
                catch (DataSetException | RuntimeException | Error closeFailure) {
                    if (failure != closeFailure)
                        failure.addSuppressed(closeFailure);
                }
                throw failure;
            }
            finally {
                endReaderUse();
            }
        }
    }

    /**
     * Освобождает подготовленную страницу. После попытки чтения закрывает reader:
     * курсор мог продвинуться. Во время чтения вызов отклоняется без ожидания.
     */
    public final void discardPage(DataSetPage<P> page) throws DataSetException {
        checkRowMutation();
        requirePendingRead(page);
        boolean closeReader = page.discard();
        try {
            if (closeReader)
                closePageReader();
        }
        finally {
            setPendingRead(null);
        }
    }

    final void checkReadPreparation() {
        checkRowMutation();
        if (readerUseDepth != 0 || pendingRead != null)
            throw new IllegalStateException("Reader DataSet уже используется");
    }

    final void requirePendingRead(Object operation) {
        if (operation == null || operation != pendingRead)
            throw new IllegalStateException("Операция чтения не ожидает применения в этом DataSet");
    }

    final void setPendingRead(Object operation) {
        pendingRead = operation;
    }

    final void beginReaderUse() {
        if (pendingRead != null)
            throw new IllegalStateException("Сначала примените или отклоните подготовленную операцию чтения DataSet");
        readerUseDepth++;
    }

    final void endReaderUse() {
        readerUseDepth--;
    }

    DataSetPage<P> createPageRead() { return null; }

    void appendPreparedPage(DataSetPage<P> page, List<P> data) throws DataSetException {
        throw new UnsupportedOperationException("Применение страницы для этого DataSet");
    }

    void closePageReader() throws DataSetException {
        throw new UnsupportedOperationException("Закрытие reader для этого DataSet");
    }

    final void appendPageRows(List<P> data, int legacyEventIndex) {
        int count = data.size();
        if (count == 0)
            return;
        if (hasChangeListener())
            insertRows(data, InsertRowModeEnum.LAST, false);
        else {
            rows().addAll(data);
            fireRowEvent(DataSetRowEvent.RowOperationEnum.INSERT, null,
                    rows().get(legacyEventIndex), legacyEventIndex, count);
        }
    }

    private List<P> removedRows(int from, int to) {
        if (changeBatch == null)
            return null;
        if (to == from + 1)
            return Collections.singletonList(rows.get(from));
        List<P> removed = new ArrayList<>(to - from);
        for (int i = from; i < to; i++)
            removed.add(rows.get(i));
        return removed;
    }

    final class ChangeBatch implements AutoCloseable {
        private List<DataSetChange.Range<P>> ranges;
        private Throwable notificationFailure;
        private boolean cursorChanged;
        private boolean inCallback;

        void range(DataSetChange.Kind kind, int from, int to, List<P> removed, int[] permutation) {
            if (ranges == null)
                ranges = new ArrayList<>();
            ranges.add(new DataSetChange.Range<>(kind, from, to, removed, permutation));
        }

        @Override
        public void close() {
            try {
                if (ranges != null || cursorChanged) {
                    DataSetChange<P> event = new DataSetChange<>(ranges, getCurrentRowNum(), getCurrentRow());
                    notifyListeners(() -> changeListener.accept(event), false);
                }
            }
            finally {
                changeBatch = null;
            }
            if (notificationFailure != null)
                throw new DataSetChange.NotificationException(notificationFailure);
        }

        /** BEFORE может остановить операцию. Ошибки остальных уведомлений передаём после точного события. */
        private void notifyListeners(Runnable notification, boolean before) {
            boolean previous = inCallback;
            inCallback = true;
            try {
                notification.run();
            }
            catch (RuntimeException | Error failure) {
                if (before)
                    throw failure;
                if (notificationFailure == null)
                    notificationFailure = failure;
                else if (notificationFailure != failure)
                    notificationFailure.addSuppressed(failure);
            }
            finally {
                inCallback = previous;
            }
        }
    }

    /** */
	protected List<P> rows( ) {
		return rows;
	}

    /** {@inheritDoc} */
	@Override
	public List<P> getRows( ) {
		return rows();
	}

    /**
     * Возвращает имя DataSet.
     * <p>
     * Если имя явно не задано методом {@code setName} возвращает имя класса записи на которой построен DataSet, если он задан.
     *
     * @see IDataSet#setName
     * @see #setName
     */
	@Override
	public String getName( ) {
		return U.nvl( name, U.<Class,String>callIfNotNull( getRowClass(), Class::getName ) );
	}

    /**
     * Удаление текущей записи из DataSet.
     * <p>
     * При успешном удалении генерит событие {@code DataSetRowEvent.DELETE}
     * Метод перемещает позицию с удаляемой записи внутри DataSet на следующую.
     *
     * @return удаленную запись, если удаление не произошло то {@code null}
     */
    @Override
	public P removeCurrentRow( ) {
        try (ChangeBatch ignored = beginChanges()) {
            final int oldIndex = currentRowNum;
            if( oldIndex < 0 || oldIndex >= rows.size() )
                return null;

            final P oldRow = rows.remove(oldIndex);
            currentRowNum = rows.isEmpty() ? -1 : Math.min(oldIndex, rows.size() - 1);
            final P newRow = currentRowNum < 0 ? null : rows.get(currentRowNum);

            if (changeBatch != null)
                changeBatch.range(REMOVE, oldIndex, oldIndex + 1, Collections.singletonList(oldRow), null);
            fireRowEvent(DataSetRowEvent.RowOperationEnum.DELETE, oldRow, null, oldIndex, 1);
            fireNavigationEvent(oldRow, newRow, oldIndex, currentRowNum);
            return oldRow;
        }
    }

	/**
     * Обновление текущей записи в DataSet.
     * <p>
     * После обновления генерит событие {@code DataSetRowEvent.UPDATE}
     *
     * @param newRow
     *        новая запись
     *
     * @return старую запись, которая была до обновления, если обновление не произошло то {@code null}
     */
    @Override
	public P updateCurrentRow( P newRow ) {
        try (ChangeBatch ignored = beginChanges()) {
            final int index = currentRowNum;
            if( index < 0 || index >= rows.size() )
                return null;

            final P oldRow = rows.set(index, newRow);
            if (changeBatch != null)
                changeBatch.range(UPDATE, index, index + 1, Collections.singletonList(oldRow), null);
            fireRowEvent(DataSetRowEvent.RowOperationEnum.UPDATE, oldRow, newRow, index, 1);
            return oldRow;
        }
    }

	/** {@inheritDoc}  */
	@Override
	public void insertRow( P row, InsertRowModeEnum insertMode, boolean doSetToCurrent ) {
		insertRows( Arrays.asList(row), insertMode, doSetToCurrent );
	}

	/**
     * Групповая вставка новых записи в DataSet.
     * <p>
     * После добавления записей генериться событие {@code DataSetRowEvent.INSERT}
	 *
     * @param newRows
     *        список записей на вставку, если передан {@code null} или пустая коллекция, то ничего не происходит
     *
     * @param insertMode
     *        режим вставки см. {@link InsertRowModeEnum}
     *
     * @param doSetToCurrent
     *        признак - установить одну из вставленных (как правило первую) строк как текущую
     */
    @Override
	public void insertRows( List< P > newRows, InsertRowModeEnum insertMode, boolean doSetToCurrent ) {
        try (ChangeBatch ignored = beginChanges()) {
            if( newRows == null || newRows.isEmpty() )
                return;

            final int oldIndex = currentRowNum;
            final P oldRow = oldIndex >= 0 && oldIndex < rows.size() ? rows.get(oldIndex) : null;
            final int position;

            if( rows.isEmpty() ) {
                position = 0;
            }
            else {
                switch( insertMode ) {
                    case FIRST:
                        position = 0;
                        break;
                    case LAST:
                        position = rows.size();
                        break;
                    case BEFORE_CURRENT:
                        position = oldIndex >= 0 ? oldIndex : 0;
                        break;
                    case AFTER_CURRENT:
                        position = oldIndex >= 0 ? oldIndex + 1 : 0;
                        break;
                    default:
                        throw new IllegalArgumentException("Unknown insert mode: " + insertMode);
                }
            }

            int insertedCount = newRows.size();
            rows.addAll(position, newRows);
            if (changeBatch != null)
                changeBatch.range(INSERT, position, position + insertedCount, null, null);
            else
                insertedCount = newRows.size();

            if( doSetToCurrent )
                currentRowNum = position;
            else if( oldIndex >= 0 && position <= oldIndex )
                currentRowNum = oldIndex + insertedCount;

            fireRowEvent(DataSetRowEvent.RowOperationEnum.INSERT, null, changeBatch == null ? newRows.get(0) : rows.get(position), position, insertedCount);

            if( doSetToCurrent && (oldIndex != position || oldRow != rows.get(position)) )
                fireNavigationEvent(oldRow, rows.get(position), oldIndex, position);
        }
    }

    /** {@inheritDoc} */
    @Override
    public <A> int removeRows( BiPredicate<P, A> predicat, A arg2 ) {
        try (ChangeBatch ignored = beginChanges()) {
            if( predicat == null || rows.isEmpty() )
                return 0;

            // Вычисляем набор удаляемых позиций до первого изменения коллекции.
            final int size = rows.size();
            final boolean[] remove = new boolean[size];
            int removeCount = 0;
            if (changeBatch != null)
                changeBatch.inCallback = true;
            try {
                for (int i = 0; i < size; i++) {
                    if (predicat.test(rows.get(i), arg2)) {
                        remove[i] = true;
                        removeCount++;
                    }
                }
            }
            finally {
                if (changeBatch != null)
                    changeBatch.inCallback = false;
            }

            if( removeCount == 0 )
                return 0;
            if( removeCount == size ) {
                clear();
                return removeCount;
            }

            final int oldIndex = currentRowNum;
            final P oldRow = oldIndex >= 0 && oldIndex < size ? rows.get(oldIndex) : null;
            int selectedIndex = -1;
            if( oldIndex >= 0 && oldIndex < size ) {
                if( !remove[oldIndex] ) {
                    selectedIndex = oldIndex;
                }
                else {
                    // Если текущая строка удалена, выбираем следующую, иначе предыдущую.
                    for( int i = oldIndex + 1; i < size && selectedIndex < 0; i++ )
                        if( !remove[i] ) selectedIndex = i;
                    for( int i = oldIndex - 1; i >= 0 && selectedIndex < 0; i-- )
                        if( !remove[i] ) selectedIndex = i;
                }
            }

            // Удаляем непрерывными диапазонами с конца, не используя equals().
            // События DELETE содержат действительные индексы и размеры диапазонов.
            currentRowNum = selectedIndex;
            for( int end = size - 1; end >= 0; ) {
                if( !remove[end] ) {
                    end--;
                    continue;
                }
                int start = end;
                while( start > 0 && remove[start - 1] )
                    start--;

                final int count = end - start + 1;
                final P removedRow = count == 1 ? rows.get(start) : null;
                List<P> removed = removedRows(start, end + 1);
                rows.subList(start, end + 1).clear();
                if (changeBatch != null)
                    changeBatch.range(REMOVE, start, end + 1, removed, null);
                if( currentRowNum > end )
                    currentRowNum -= count;
                fireRowEvent(DataSetRowEvent.RowOperationEnum.DELETE, removedRow, null, start, count);
                end = start - 1;
            }

            final P newRow = currentRowNum < 0 ? null : rows.get(currentRowNum);
            if( oldIndex >= 0 && (oldIndex != currentRowNum || oldRow != newRow) )
                fireNavigationEvent(oldRow, newRow, oldIndex, currentRowNum);
            return removeCount;
        }
    }

    /*
    +------------------------------+
    | РАБОТА С ПАРАМЕТРАМИ DATASET |
    +------------------------------+
    */

	/** {@inheritDoc} */
	@Override
	public void setCallbackParameters( IParameters parameters ) {
		this.callbackParameters = parameters;
	}

	/** {@inheritDoc}  */
	@Override
	public IParameters getCallbackParameters( ) {
		return  callbackParameters;
	}

	/**
     * Версия метода setCallbackParameters в стиле "Fluent interface".
     * <p>
     * @param parameters
     *          внешний набор параметров для DataSet, {@code null} для очистки внешнего набора внутри DataSet
     *
     * @return this
     * @see #setCallbackParameters
     */
    public AbstractDataSetBase callbackParameters( IParameters parameters ) {
        setCallbackParameters(parameters);
        return this;
    }

	/** {@inheritDoc}
    @Override
	public Object getParameter( int parameterIndex ) {
		return parameterIndexMap == null ? null : parameterIndexMap.get(parameterIndex);
	}
	*/

	/** {@inheritDoc}
    @Override
	public void setParameter  ( int parameterIndex, Object value ) {
		if( parameterIndexMap == null )
			parameterIndexMap = new TreeMap<>();
		parameterIndexMap.put( parameterIndex, value );
	}
	*/

	/** {@inheritDoc}
	@Override
	public Object getParameter( String parameterName ) {
		return U.containsNull( parameterName, parameterNamedMap ) ? null : parameterNamedMap.get(parameterName.toUpperCase());
	}
	*/

	/** {@inheritDoc}
	@Override
	public void setParameter( String parameterName, Object value ) {

        Objects.requireNonNull( parameterName, Tags.PRODUCT_LABEL + "parameterName is null");

        if( parameterNamedMap == null ) {
			parameterNamedMap = new HashMap<>();
		}
		parameterNamedMap.put( parameterName.toUpperCase(), value );
	}
	*/

    /**
     * Проверка наличия именованного параметра во внутренней коллекции DataSet.
     * <p>
     * По умолчанию DataSet разделяет ситуацию, когда параметр отсутствует и когда его значение равно {@code null}.
     * Поэтому перед тем как получить значение какого-либо параметра необходимо проверить его наличие данным методом.
     *
     * @param parameterName
     *          наименование параметра  который проверяется
     *
     * @return {@code true} если параметр присутствует, {@code false} если нет.
     *
     * @see IParameters#hasParameter(java.lang.String)
    @Override
    public boolean hasParameter( String parameterName ) {
        return parameterNamedMap != null && parameterNamedMap.containsKey(parameterName.toUpperCase());
    }
	 */

    /**
     * Проверка наличия индексированного параметра во внутренней коллекции DataSet.
     * <p>
     * По умолчанию DataSet разделяет ситуацию, когда параметр отсутствует и когда его значение равно {@code null}.
     * Поэтому перед тем как получить значение какого-либо параметра необходимо проверить его наличие данным методом.
     *
     * @param parameterIndex
     *          индекс параметра который проверяется
     *
     * @return {@code true} если параметр присутствует, {@code false} если нет.
     *
     * @see IParameters#hasParameter(int)
    @Override
    public boolean hasParameter( int parameterIndex ) {
        return parameterIndexMap != null && parameterIndexMap.containsKey(parameterIndex);
    }
	 */


	/** {@inheritDoc} */
	@Override
	public int getTotalRowCount( ) {
		return getLoadedRowCount( );
	}

	/** {@inheritDoc} */
	@Override
	public int getLoadedRowCount( ) {
		return rows( ).size( );
	}

	/** {@inheritDoc} */
	@Override
	public void executeQuery( ) throws DataSetException {
		executeQuery( true );
	}

	/**
     * Очищает все записи внутри DataSet.
     * <p>
     * Удаляются все записи из dataSet.
     * Номер текущей записи становиться -1
     * При запросе текущей записи возвращается {@code null}
     *
     * В процессе очищения записей формируется событие {@code DataSetRowEvent} с eventType - DELETE.
     *
     * @see DataSetRowEvent
     */
	@Override
	public void clear( ) {
        try (ChangeBatch ignored = beginChanges()) {

            int rowCount = this.rows( ).size( );

            if( rowCount > 0 ) {

                int oldRowNum = getCurrentRowNum( );
                P oldRow      = getCurrentRow( );

                List<P> removed = removedRows(0, rowCount);
                rows.clear();
                if (changeBatch != null)
                    changeBatch.range(REMOVE, 0, rowCount, removed, null);

                currentRowNum = -1;

                if( oldRow != null || changeBatch != null && oldRowNum >= 0 )
                    fireNavigationEvent( oldRow, null, oldRowNum, -1 );

                fireRowEvent( DataSetRowEvent.RowOperationEnum.DELETE, null, null, -1, rowCount );
            }
        }
    }

	/** {@inheritDoc}  */
	@Override
	public P getRow( int rowNum ) {
		return rows().get(rowNum);
	}

    /**
     * Возвращает первую запись в DataSet.
     * <p>
     * @return первую запись
     */
    public P getFirstRow() {
		return isEmpty() ? null : rows().get(0);
    }

    /**
     * Возвращает последнюю запись в DataSet.
     * <p>
     * если DataSet пустой, то возвращает {@code null}
     *
     * @return последнюю запись
     */
    public P getLastRow() {
		return isEmpty() ? null : rows().get( rows().size() - 1 );
    }

	/** {@inheritDoc}  */
	@Override
	public P getCurrentRow( ) {
		//return currentRow;
        return ( isEmpty() || currentRowNum == - 1 ) ? null : getRow(currentRowNum);
	}

	/** {@inheritDoc}  */
	@Override
	public int getCurrentRowNum( ) {
		return currentRowNum;
	}

	/** {@inheritDoc}  */
    @Override
	public < A > boolean findRow ( BiPredicate< P, A > predicat, A arg2 ) {

		if( predicat != null && !isEmpty() )
		{
			int index = 0;
			for( P row : rows() ) {
				if( predicat.test( row, arg2 ) ) {
					return setCurrentRowNum(index);
				}
				index++;
			}
		}
		return false;
	}

	@Override
	public boolean findRow( final int startIndex, final Predicate< P > predicate ) {

		if( predicate != null && startIndex < rows().size() )
		{
			int index = Math.max( 0, startIndex );

			for( int i = index; i < rows.size(); i++ )
			{
				if( predicate.test( rows.get( i ) ) )
					return setCurrentRowNum( index );

				index++;
			}
		}
		return false;
	}

	/** {@inheritDoc}  */
	@Override
	public boolean setCurrentRow( P row ) {
        if (hasChangeListener() && row != null && row != getCurrentRow()) {
            for (int i = 0; i < rows.size(); i++)
                if (rows.get(i) == row)
                    return setCurrentRowNum(i);
        }

		if( row != null ) {

			if( row != getCurrentRow( ) ) {
				int rowNum = rows().indexOf(row);
				if( rowNum != -1 )
					return setCurrentRowNum( rowNum );
				return false;
			}
			return true;
		}
		return false;
	}

	/**
     * {@inheritDoc}
     * <p>
     * В случае успеха формируется событие навигации.
     */
	@Override
    public boolean setCurrentRowNum( int rowNum ) {
        if (rowNum < 0 || rowNum >= rows().size())
            return false;
        if (currentRowNum == rowNum)
            return true;

        try (ChangeBatch ignored = beginChanges()) {
            int oldRowNum = currentRowNum;
            P oldRow = getCurrentRow();
            P row = rows().get(rowNum);
            currentRowNum = rowNum;
            fireNavigationEvent(oldRow, row, oldRowNum, rowNum);
        }
        return true;
    }

    /*

    +------------------------------+
    | СЛУШАТЕЛИ И СОБЫТИЯ DATASET  |
    +------------------------------+

    */

	/** {@inheritDoc} */
	@Override
	public void addNavigationListener( IDataSetNavigationListener< P > navigationListener ) {
		navigationListeners.addListener(navigationListener);
	}

	/** {@inheritDoc} */
	@Override
	public void removeNavigationListener( IDataSetNavigationListener< P > navigationListener ) {
        navigationListeners.removeListener( navigationListener );
	}

	/** {@inheritDoc} */
	@Override
	public void addDataSetListener( IDataSetListener dataSetListener ) {
		dataSetListeners.addListener(dataSetListener);
	}

	/** {@inheritDoc} */
	@Override
	public void removeDataSetListener( IDataSetListener dataSetListener ) {
		dataSetListeners.removeListener(dataSetListener);
	}

	/** {@inheritDoc} */
	@Override
	public void addRowListener( IDataSetRowListener< P > rowListener ) {
		dataSetRowListeners.addListener(rowListener);
	}

	/**
	 * Формирование события связанного с поведением DataSet.
	 * <p>
	 * @param eventType
	 *          тип событие DataSet см. {@link DataSetEvent.DataSetEventType}
	 * @param before
	 *          признак запуска
	 *          {@code true } - перед событием
	 *          {@code false} - после
	 *
	 * @see DataSetEvent
	 * @see IDataSetListener
	 */
	protected void fireDataSetEvent( DataSetEvent.DataSetEventType eventType, boolean before ) {
        if (changeBatch == null)
            dataSetListeners.fire(new DataSetEvent(this, eventType, before));
        else if (!dataSetListeners.isEmpty())
            changeBatch.notifyListeners(() -> dataSetListeners.fire(new DataSetEvent(this, eventType, before)), before);
	}

	/** {@inheritDoc} */
	@Override
	public void removeRowListener( IDataSetRowListener< P > rowListener ) {
        dataSetRowListeners.removeListener(rowListener);
	}

	/**
     * Формирование события связанного с навигацией по записям внутри DataSet.
     * <p>
     * Формируется когда происходит смена текущей записи и уведомляются слушатели.
     *
     * @param oldRow
     *          запись которая была текущей до события
     * @param newRow
     *          запись которая стала текущей
     * @param oldRowIndex
     *          номер записи, индекс, который была текущим до события, с 0
     * @param newRowIndex
     *          номер записи, индекс, который стала текущей, с 0
     *
     * @see DataSetNavigationEvent
     * @see IDataSetNavigationListener
     */
	protected void fireNavigationEvent( P oldRow, P newRow, int oldRowIndex, int newRowIndex ) {
        if (changeBatch == null)
            navigationListeners.fire(new DataSetNavigationEvent<>(this, oldRow, newRow, oldRowIndex, newRowIndex));
        else {
            changeBatch.cursorChanged = true;
            if (!navigationListeners.isEmpty())
                changeBatch.notifyListeners(() -> navigationListeners.fire(
                        new DataSetNavigationEvent<>(this, oldRow, newRow, oldRowIndex, newRowIndex)), false);
        }
	}

	/**
     * Формирование события связанного с операциями над записями внутри DataSet.
     * <p>
     * Формируется, когда происходит операция вставки, обновления, удаления и т.д. записей
     *
     * @param rowOperation
     *          тип операции см. {@link DataSetRowEvent}
     * @param oldRow
     *          запись до операции
     * @param newRow
     *          запись после операции
     * @param rowIndex
     *          индекс записи над которой произошла операция, с 0
     * @param rowCount
     *          кол-во записей над которыми произошла операция
     *
     * @see DataSetRowEvent
     * @see IDataSetRowListener
     */
	protected void fireRowEvent( DataSetRowEvent.RowOperationEnum rowOperation, P oldRow, P newRow, int rowIndex, int rowCount ) {
        if (changeBatch == null)
            dataSetRowListeners.fire(new DataSetRowEvent<>(this, rowOperation, oldRow, newRow, rowIndex, rowCount));
        else if (!dataSetRowListeners.isEmpty())
            changeBatch.notifyListeners(() -> dataSetRowListeners.fire(
                    new DataSetRowEvent<>(this, rowOperation, oldRow, newRow, rowIndex, rowCount)), false);
	}


    /*
        +----------------------------------+
        | РАБОТА С ЗАПИСЯМИ ВНУТРИ DATASET |
        +----------------------------------+
    */

	/** {@inheritDoc} */
	@Override
	public Iterator< P > getRowIterator( Predicate< P > predicate ) {
		return predicate == null ? rows().iterator() : rows().stream().filter(predicate).iterator();
	}

	/** {@inheritDoc} */
	@Override
	public boolean isEmpty() {
		return rows().isEmpty();
	}

    /**
     * Сортирует строки внутри DataSet, сохраняя текущую запись.
     * <p>
     * Если текущая запись сместилась, формируется событие навигации с прежним
     * и новым индексами. Сама запись при этом не меняется.
     *
     * @param comparator
     *        объект сравнения; {@code null} означает отсутствие сортировки
     */
    public void sort( Comparator< P > comparator ) {
        if( comparator == null )
            return;

        if (hasChangeListener()) {
            try (ChangeBatch ignored = beginChanges()) {
                sortWithPermutation(comparator);
            }
            return;
        }

        final List<P> items = rows();
        final int oldIndex = currentRowNum;

        if( oldIndex < 0 || oldIndex >= items.size() ) {
            items.sort(comparator);
            return;
        }

        final P currentRow = items.get(oldIndex);

        // Одна и та же ссылка может присутствовать в списке несколько раз.
        // List.sort() стабилен: сохраняем номер вхождения этой ссылки.
        int occurrence = 0;
        for( int i = 0; i <= oldIndex; i++ ) {
            if( items.get(i) == currentRow )
                occurrence++;
        }

        int newIndex = -1;

        try {

            items.sort(comparator);
        }
        finally {
            // Даже если comparator бросил исключение, курсор должен указывать
            // на выбранный экземпляр (List.sort может частично переставить строки).
            int found = 0;

            for( int i = 0; i < items.size(); i++ ) {
                if( items.get(i) == currentRow && ++found == occurrence ) {
                    newIndex = i;
                    break;
                }
            }
            currentRowNum = newIndex;
        }

        if( newIndex != oldIndex )
            fireNavigationEvent(currentRow, newIndex < 0 ? null : currentRow, oldIndex, newIndex);
    }

    private void sortWithPermutation(Comparator<P> comparator) {
        final int size = rows.size();
        if (size < 2)
            return;

        int[] order = new int[size];
        int[] positions = new int[size];
        for (int i = 0; i < size; i++)
            order[i] = i;

        changeBatch.inCallback = true;
        try {
            sortIndices(order, positions, 0, size, comparator);
        }
        finally {
            changeBatch.inCallback = false;
        }
        boolean reordered = false;
        for (int i = 0; i < size; i++) {
            positions[order[i]] = i;
            reordered |= order[i] != i;
        }
        if (!reordered)
            return;

        // Применяем циклы перестановки на месте. order служит также меткой посещения.
        for (int i = 0; i < size; i++) {
            if (order[i] == i)
                continue;
            P saved = rows.get(i);
            int index = i;
            while (order[index] != i) {
                int next = order[index];
                rows.set(index, rows.get(next));
                order[index] = index;
                index = next;
            }
            rows.set(index, saved);
            order[index] = index;
        }

        int oldIndex = currentRowNum;
        if (oldIndex >= 0)
            currentRowNum = positions[oldIndex];
        changeBatch.range(PERMUTE, 0, size, null, positions);
        if (currentRowNum != oldIndex) {
            P row = rows.get(currentRowNum);
            fireNavigationEvent(row, row, oldIndex, currentRowNum);
        }
    }

    /** Стабильная сортировка индексов. Компаратор выполняется до изменения списка. */
    private void sortIndices(int[] order, int[] buffer, int from, int to, Comparator<P> comparator) {
        if (to - from < 2)
            return;
        int middle = from + (to - from) / 2;
        sortIndices(order, buffer, from, middle, comparator);
        sortIndices(order, buffer, middle, to, comparator);
        if (comparator.compare(rows.get(order[middle - 1]), rows.get(order[middle])) <= 0)
            return;

        System.arraycopy(order, from, buffer, from, to - from);
        int left = from;
        int right = middle;
        for (int i = from; i < to; i++) {
            if (right == to || left < middle && comparator.compare(rows.get(buffer[left]), rows.get(buffer[right])) <= 0)
                order[i] = buffer[left++];
            else
                order[i] = buffer[right++];
        }
    }


	/** {@inheritDoc} */
    @Override
    public void forEach( Consumer< P > consumer, Predicate<P> predicate) {

        if( predicate == null )
            rows().forEach(consumer);
        else
            rows().stream().filter(predicate).forEach(consumer);
    }

    /** */
    public void dump( Map<String,Object> d ) {

        if( d == null )
            return;

        d.put("ds.rowClass", 	   getRowClass() != null ? getRowClass().getName() : "<null>"  );
        d.put("ds.name",     	   S.nvl ( getName() ) );
		d.put("ds.loadedRowCount", getLoadedRowCount() );

        if( properties != null ) {
            final StringBuilder sb = new StringBuilder();
            properties.forEach( (Object t, Object u) -> {
                sb.append(t).append(" = ").append( S.nvl(u) ).append('\n');
            });

            d.put("ds.properties", sb.toString() );
        }

		if( dataSetParameters != null )
			dataSetParameters.dump( d );


		/*
        if( parameterIndexMap != null ) {
            final StringBuilder sb = new StringBuilder();
            parameterIndexMap.forEach((Integer t, Object u) -> {
                sb.append(t).append(" = ")
                            .append( S.nvl(u) )
                            .append( u != null ? " (" + u.getClass().getSimpleName() + ")" : ""  )
                            .append('\n');
            });
            d.put("ds.parameterIndexMap", sb.toString() );
        }

        if( parameterNamedMap != null ) {
            final StringBuilder sb = new StringBuilder();
            parameterNamedMap.forEach((String t, Object u) -> {
                sb.append(t).append(" = ")
                            .append( S.nvl(u) )
                            .append( u != null ? " (" + u.getClass().getSimpleName() + ")" : ""  )
                            .append('\n');
            });
            d.put("ds.parameterNamedMap", sb.toString() );
        }
		*/
    }
}
