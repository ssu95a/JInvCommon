package ru.inversion.dataset;

import org.junit.jupiter.api.Test;
import ru.inversion.dataset.mark.IIDMarkable;
import ru.inversion.tc.TaskContext;

import javax.persistence.Column;
import javax.persistence.Id;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.*;

class DataSetQueryTest {

    @Test
    void workerUsesFrozenBindsAndOwnerPublishesTheSameEventsAsSynchronousQuery() throws Exception {
        Jdbc jdbc = new Jdbc(1L, 2L);
        TestDataSet ds = new TestDataSet(jdbc);
        ds.setPageSize(1);
        ds.setSQL("select id from records where id >= :minimum and code = :code");
        ds.setParameter("code", null);
        Thread owner = Thread.currentThread();
        AtomicInteger minimum = new AtomicInteger(1);
        ds.setCallbackParameters(ParametersByName.of(name -> {
            assertSame(owner, Thread.currentThread());
            return "minimum".equals(name) ? minimum.get() : "fallback";
        }));
        List<Row> storage = ds.getRows();
        Row old = ds.getCurrentRow();
        List<String> events = traceEvents(ds);

        DataSetQuery<Row> query = ds.prepareQuery();
        assertSame(owner, ds.firstInitializationThread);
        assertEquals(asList("EXECUTE BEFORE", "FIRST_TIME_EXECUTE BEFORE"), events);
        assertEquals(0, jdbc.executes);
        assertTrue(ds.predicates().get(1).isPre());
        ds.setChangeListener(change -> {
            assertSame(owner, Thread.currentThread());
            assertSame(old, change.getRanges().get(0).getRemoved().get(1));
            assertEquals(0, change.getCurrentIndex());
            assertSame(ds.getRow(0), change.getCurrentRow());
            events.add("CHANGE");
        });
        minimum.set(99);
        runOnWorker(query);

        assertNotSame(owner, jdbc.executeThread);
        assertEquals(asList(0, 1, null), jdbc.binds);
        assertEquals(asList("EXECUTE BEFORE", "FIRST_TIME_EXECUTE BEFORE"), events);
        assertSame(old, ds.getCurrentRow());
        assertEquals(1, ds.getCurrentRowNum());
        assertTrue(ds.predicates().get(1).isPre());

        ds.applyQuery(query);
        assertSame(storage, ds.getRows());
        assertEquals(Collections.singletonList(1L), ids(ds));
        assertEquals(0, ds.getCurrentRowNum());
        assertTrue(ds.predicates().get(1).isFinal());
        assertEquals(asList("EXECUTE BEFORE", "FIRST_TIME_EXECUTE BEFORE", "NAV", "DELETE", "INSERT",
                "NAV", "FIRST_TIME_EXECUTE AFTER", "EXECUTE AFTER", "CHANGE", "REFRESH"), events);
        assertThrows(IllegalStateException.class, () -> ds.applyQuery(query));

        TestDataSet sync = new TestDataSet(new Jdbc(1L, 2L));
        sync.setPageSize(1);
        List<String> syncEvents = traceEvents(sync);
        sync.executeQuery();
        assertEquals(syncEvents, events);

        DataSetPage<Row> page = ds.preparePage();
        page.read();
        ds.setChangeListener(null);
        assertTrue(ds.applyPage(page));
        assertEquals(asList(1L, 2L), ids(ds));
        assertEquals(0, ds.getCurrentRowNum());
        assertEquals(1, jdbc.statementCloses);
        ds.close();
    }

    @Test
    void aPageAndAQueryExcludeEachOtherAndReaderOperations() throws Exception {
        Jdbc jdbc = new Jdbc(1L, 2L);
        TestDataSet ds = new TestDataSet(jdbc);
        ds.setPageSize(1);
        ds.executeQuery();
        DataSetPage<Row> page = ds.preparePage();
        assertThrows(IllegalStateException.class, ds::prepareQuery);
        assertEquals(0, jdbc.statementCloses);
        ds.discardPage(page);

        ds.addDataSetListener(event -> {
            if (event.isBefore() && event.getEventType() == DataSetEvent.DataSetEventType.EXECUTE) {
                assertThrows(IllegalStateException.class, ds::executeQuery);
                assertThrows(IllegalStateException.class, ds::preparePage);
                assertThrows(IllegalStateException.class, ds::close);
            }
        });
        DataSetQuery<Row> query = ds.prepareQuery();
        assertEquals(1, jdbc.statementCloses);
        assertThrows(IllegalStateException.class, ds::preparePage);
        assertThrows(IllegalStateException.class, ds::prepareQuery);
        assertThrows(IllegalStateException.class, ds::executeQuery);
        assertThrows(IllegalStateException.class, ds::swappingData);
        assertThrows(IllegalStateException.class, ds::close);
        assertThrows(IllegalStateException.class, () -> ds.applyQuery(query));

        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        jdbc.beforeExecute = () -> {
            reading.countDown();
            await(release);
        };
        FutureTask<Void> worker = startWorker(query);
        try {
            await(reading);
            assertThrows(IllegalStateException.class, () -> ds.discardQuery(query));
            assertThrows(IllegalStateException.class, () -> ds.applyQuery(query));
            assertThrows(IllegalStateException.class, query::read);
            assertThrows(IllegalStateException.class, ds::close);
            assertEquals(1, jdbc.statementCloses);
        }
        finally {
            release.countDown();
        }
        worker.get(5, TimeUnit.SECONDS);

        TestDataSet other = new TestDataSet(new Jdbc());
        assertThrows(IllegalStateException.class, () -> other.applyQuery(query));
        assertThrows(IllegalStateException.class, () -> other.discardQuery(query));
        Row old = ds.getCurrentRow();
        ds.discardQuery(query);
        assertEquals(2, jdbc.statementCloses);
        assertSame(old, ds.getCurrentRow());
        assertNull(ds.preparePage());
        assertThrows(IllegalStateException.class, () -> ds.applyQuery(query));
    }

    @Test
    void discardingBeforeDispatchAllowsFirstInitializationToRunAgain() throws Exception {
        Jdbc jdbc = new Jdbc(1L);
        TestDataSet ds = new TestDataSet(jdbc);
        Row old = ds.getCurrentRow();
        DataSetQuery<Row> abandoned = ds.prepareQuery();
        ds.discardQuery(abandoned);
        assertThrows(IllegalStateException.class, abandoned::read);
        assertEquals(0, jdbc.executes);
        assertNull(ds.getProperty("ds.execute_count"));
        assertTrue(ds.predicates().isEmpty());
        assertSame(old, ds.getCurrentRow());

        DataSetQuery<Row> retry = ds.prepareQuery();
        retry.read();
        ds.applyQuery(retry);

        assertEquals(2, ds.initializations);
        assertEquals(Integer.valueOf(1), ds.getProperty("ds.execute_count"));
        assertTrue(ds.predicates().get(1).isFinal());
        assertEquals(Collections.singletonList(1L), ids(ds));
    }

    @Test
    void cannotPrepareAQueryFromTheCloseOfADiscardedPage() throws Exception {
        Jdbc jdbc = new Jdbc(1L, 2L, 3L);
        TestDataSet ds = new TestDataSet(jdbc);
        ds.setPageSize(1);
        ds.executeQuery();
        DataSetPage<Row> page = ds.preparePage();
        page.read();
        jdbc.beforeClose = () -> assertThrows(IllegalStateException.class, ds::prepareQuery);

        ds.discardPage(page);

        assertEquals(1, jdbc.statementCloses);
        assertEquals(Collections.singletonList(1L), ids(ds));
        DataSetQuery<Row> query = ds.prepareQuery();
        ds.discardQuery(query);
    }

    @Test
    void readFailureClosesTheResultAndFirstRetryCanPublishAnEmptyResult() throws Exception {
        Jdbc jdbc = new Jdbc(1L, 2L);
        jdbc.failRead = true;
        TestDataSet ds = new TestDataSet(jdbc);
        Row old = ds.getCurrentRow();
        List<String> events = traceEvents(ds);
        DataSetQuery<Row> failed = ds.prepareQuery();

        assertThrows(DataSetException.class, failed::read);
        assertEquals(1, jdbc.statementCloses);
        assertEquals(1, jdbc.resultCloses);
        assertThrows(IllegalStateException.class, () -> ds.applyQuery(failed));
        ds.discardQuery(failed);

        assertEquals(asList("EXECUTE BEFORE", "FIRST_TIME_EXECUTE BEFORE"), events);
        assertSame(old, ds.getCurrentRow());
        assertNull(ds.getProperty("ds.execute_count"));
        assertTrue(ds.predicates().isEmpty());

        jdbc.failRead = false;
        jdbc.ids = Collections.emptyList();
        DataSetQuery<Row> retry = ds.prepareQuery();
        retry.read();
        assertSame(old, ds.getCurrentRow());
        ds.applyQuery(retry);

        assertEquals(2, ds.initializations);
        assertEquals(-1, ds.getCurrentRowNum());
        assertTrue(ds.getRows().isEmpty());
        assertTrue(ds.predicates().get(1).isFinal());
        assertEquals(2, jdbc.statementCloses);
        assertEquals(2, jdbc.resultCloses);
    }

    @Test
    void missingParameterFailsOnOwnerBeforeJdbcAndNullCanBeBoundOnRetry() throws Exception {
        Jdbc jdbc = new Jdbc(1L);
        TestDataSet ds = new TestDataSet(jdbc);
        ds.setSQL("select id from records where code = :code");
        Row old = ds.getCurrentRow();

        DataSetException failure = assertThrows(DataSetException.class, ds::prepareQuery);
        assertTrue(failure.getCause().getMessage().contains(":code"));
        assertNull(ds.getProperty("ds.execute_count"));
        assertSame(old, ds.getCurrentRow());
        assertEquals(0, jdbc.executes);
        assertTrue(ds.predicates().isEmpty());

        ds.setParameter("code", null);
        DataSetQuery<Row> query = ds.prepareQuery();
        query.read();
        ds.applyQuery(query);
        assertEquals(asList(0, null), jdbc.binds);
        assertEquals(2, ds.initializations);
    }

    @Test
    void executeBeforeCanVetoPreparationWithoutClosingThePreviousReader() throws Exception {
        Jdbc jdbc = new Jdbc(1L, 2L);
        TestDataSet ds = new TestDataSet(jdbc);
        ds.setPageSize(1);
        ds.executeQuery();
        Row old = ds.getCurrentRow();
        IllegalStateException veto = new IllegalStateException("Отказ до выполнения");
        ds.addDataSetListener(event -> {
            if (event.isBefore() && event.getEventType() == DataSetEvent.DataSetEventType.EXECUTE)
                throw veto;
        });

        assertSame(veto, assertThrows(DataSetException.class, ds::prepareQuery).getCause());
        assertEquals(0, jdbc.statementCloses);
        assertEquals(1, jdbc.executes);
        assertEquals(Integer.valueOf(1), ds.getProperty("ds.execute_count"));
        assertSame(old, ds.getCurrentRow());
        assertTrue(ds.swappingData());
        assertEquals(asList(1L, 2L), ids(ds));
    }

    @Test
    void fetchLimitAndSingleRowAreEvaluatedBeforeReplacingOldRows() throws Exception {
        String property = "ru.inversion.db.maximum_records_fetched";
        String previousLimit = System.getProperty(property);
        System.setProperty(property, "1");
        try {
            Jdbc jdbc = new Jdbc(1L, 2L, 3L);
            TestDataSet ds = new TestDataSet(jdbc);
            Row old = ds.getCurrentRow();
            DataSetQuery<Row> tooMany = ds.prepareQuery(true);
            DataSetException failure = assertThrows(DataSetException.class, tooMany::read);
            assertTrue(failure.getCause().getMessage().contains("Max fetch size: 1"));
            assertEquals(2, jdbc.mappedRows);
            assertEquals(1, jdbc.statementCloses);
            ds.discardQuery(tooMany);
            assertSame(old, ds.getCurrentRow());

            ds.setDataQueryModeEnum(ISQLDataSet.DataQueryModeEnum.SINGLE_ROW);
            DataSetQuery<Row> single = ds.prepareQuery();
            single.read();
            assertEquals(2, jdbc.statementCloses);
            assertSame(old, ds.getCurrentRow());
            ds.applyQuery(single);
            assertEquals(Collections.singletonList(1L), ids(ds));
            assertNull(ds.preparePage());
        }
        finally {
            if (previousLimit == null)
                System.clearProperty(property);
            else
                System.setProperty(property, previousLimit);
        }
    }

    @Test
    void notificationFailureAfterApplyKeepsTheNewReaderAndFinalizedPredicates() throws Exception {
        TestDataSet ds = new TestDataSet(new Jdbc(1L, 2L));
        ds.setPageSize(1);
        List<String> events = traceEvents(ds);
        IllegalStateException listenerFailure = new IllegalStateException("ошибка AFTER");
        ds.addDataSetListener(event -> {
            if (!event.isBefore() && event.getEventType() == DataSetEvent.DataSetEventType.EXECUTE)
                throw listenerFailure;
        });
        DataSetQuery<Row> query = ds.prepareQuery();
        query.read();

        DataSetChange.NotificationException failure = assertThrows(
                DataSetChange.NotificationException.class, () -> ds.applyQuery(query));

        assertSame(listenerFailure, failure.getCause());
        assertEquals("CHANGE", events.get(events.size() - 1));
        assertEquals(Collections.singletonList(1L), ids(ds));
        assertTrue(ds.predicates().get(1).isFinal());
        assertTrue(ds.swappingData());
        assertEquals(asList(1L, 2L), ids(ds));
    }

    private static List<String> traceEvents(TestDataSet ds) {
        List<String> events = new ArrayList<>();
        ds.addDataSetListener(event -> events.add(event.getEventType() + (event.isBefore() ? " BEFORE" : " AFTER")));
        ds.addNavigationListener(event -> events.add("NAV"));
        ds.addRowListener(event -> events.add(event.getRowOperation().name()));
        ds.setChangeListener(change -> events.add("CHANGE"));
        ds.addMarkDataSetListener(event -> events.add(event.getMarkAction().name()));
        return events;
    }

    private static List<Long> ids(TestDataSet ds) {
        return ds.getRows().stream().map(Row::getMarkLongID).collect(Collectors.toList());
    }

    private static void runOnWorker(DataSetQuery<?> query) throws Exception {
        startWorker(query).get(5, TimeUnit.SECONDS);
    }

    private static FutureTask<Void> startWorker(DataSetQuery<?> query) {
        FutureTask<Void> task = new FutureTask<>(() -> { query.read(); return null; });
        new Thread(task, "dataset-query-worker").start();
        return task;
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        }
        catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }

    private static TaskContext taskContext(Connection connection) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field singleton = unsafeClass.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        TaskContext tc = (TaskContext) unsafeClass.getMethod("allocateInstance", Class.class)
                .invoke(singleton.get(null), TaskContext.class);
        Field connectionField = TaskContext.class.getDeclaredField("connection");
        connectionField.setAccessible(true);
        connectionField.set(tc, connection);
        tc.setProperty("ru.inversion.db_prod_name", 2);
        return tc;
    }

    private static final class TestDataSet extends XXIDataSet<Row> {
        int initializations;
        Thread firstInitializationThread;

        TestDataSet(Jdbc jdbc) throws Exception {
            super(DataSetQueryTest.taskContext(jdbc.connection()), Row.class);
            setSQL("select id from records");
            setRowMapper((rs, index) -> new Row(rs.getLong(1)));
            getRows().addAll(asList(new Row(98), new Row(99)));
            setCurrentRowNum(1);
        }

        @Override
        protected void onBeforeFirstExecute() {
            initializations++;
            firstInitializationThread = Thread.currentThread();
            predicates().put(1, new PredicateItem("id is not null", PredicateTypeEnum.TEMPORARY_FILTER));
        }
    }

    public static final class Row implements IIDMarkable {
        private final long id;
        private boolean mark;

        Row(long id) { this.id = id; }
        @Override @Id @Column(name = "ID") public Long getMarkLongID() { return id; }
        @Override public boolean isMark() { return mark; }
        @Override public void setMark(boolean mark) { this.mark = mark; }
    }

    private static final class Jdbc {
        List<Long> ids;
        final List<Object> binds = new ArrayList<>();
        int executes;
        int mappedRows;
        int statementCloses;
        int resultCloses;
        Thread executeThread;
        boolean failRead;
        Runnable beforeExecute;
        Runnable beforeClose;

        Jdbc(Long... ids) {
            this.ids = asList(ids);
        }

        Connection connection() {
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Connection.class},
                    (proxy, method, args) -> {
                        if ("prepareStatement".equals(method.getName()))
                            return statement();
                        throw new AssertionError(method);
                    });
        }

        private PreparedStatement statement() {
            return (PreparedStatement) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{PreparedStatement.class}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "setObject": binds.add(args[1]); return null;
                            case "setFetchSize": return null;
                            case "executeQuery":
                                executeThread = Thread.currentThread();
                                executes++;
                                if (beforeExecute != null)
                                    beforeExecute.run();
                                return resultSet();
                            case "close":
                                statementCloses++;
                                if (beforeClose != null)
                                    beforeClose.run();
                                return null;
                            default: throw new AssertionError(method);
                        }
                    });
        }

        private ResultSet resultSet() {
            int[] index = {-1};
            return (ResultSet) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{ResultSet.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "next": return ++index[0] < ids.size();
                            case "getLong":
                                if (failRead)
                                    throw new SQLException("Ошибка при чтении", "22000");
                                mappedRows++;
                                return ids.get(index[0]);
                            case "getBoolean": return false;
                            case "isClosed": return false;
                            case "close": resultCloses++; return null;
                            default: throw new AssertionError(method);
                        }
                    });
        }
    }
}
