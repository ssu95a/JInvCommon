package ru.inversion.dataset;

import org.junit.Test;
import ru.inversion.dataset.aggr.AggrFuncEnum;
import ru.inversion.dataset.aggr.IAggregator;
import ru.inversion.dataset.impl.DataSetSelectBuilder;
import ru.inversion.db.dialect.SqlDialect;
import ru.inversion.tc.TaskContext;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class MarkAggregatorReaderLifecycleTest {

    @Test
    public void changingOrderDuringReadLeavesReaderOpenAndInvalidatesPlan() throws Exception {
        AggregateJdbc jdbc = new AggregateJdbc();
        MarkedDataSet ds = new MarkedDataSet();
        ds.setRowClass(AggregatorContractTest.MarkRow.class);
        ds.setSQL("select id from records");
        ds.setTaskContext(taskContext(jdbc.connection()));
        ds.setMarkerID(1L);
        ds.resetReaderFlag();

        try (IAggregator<Object> aggregator = ds.createMarkedAggregatorBuilder(false)
                .add("id", AggrFuncEnum.SUM).build()) {
            AtomicInteger notifications = new AtomicInteger();
            aggregator.addListener(ignored -> notifications.incrementAndGet());
            FutureTask<Void> worker = new FutureTask<>(() -> {
                ds.refreshMarks();
                return null;
            });
            new Thread(worker, "marked-aggregate-test").start();

            boolean closedDuringRead;
            try {
                await(jdbc.reading);
                ds.setOrderBy("id desc");
                closedDuringRead = jdbc.closedResults.get() != 0;
            }
            finally {
                jdbc.resume.countDown();
            }

            // Сначала проверяем исход чтения, чтобы на старом коде получить тот же NPE.
            worker.get(5, TimeUnit.SECONDS);
            assertFalse(closedDuringRead);
            assertEquals(1, jdbc.closedResults.get());
            assertEquals(1, jdbc.closedStatements.get());
            assertEquals(1, notifications.get());
            assertEquals(7, aggregator.getValues().get("TOTAL"));

            aggregator.execute();
            assertEquals(2, ds.planBuilds);
            assertEquals(8, aggregator.getValues().get("TOTAL"));

            aggregator.execute();
            assertEquals(2, ds.planBuilds);
            assertEquals(9, aggregator.getValues().get("TOTAL"));
            assertEquals(3, notifications.get());
            assertEquals(3, jdbc.closedResults.get());
            assertEquals(3, jdbc.closedStatements.get());
        }
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue("Истекло время ожидания чтения агрегата", latch.await(5, TimeUnit.SECONDS));
    }

    private static TaskContext taskContext(Connection connection) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field singleton = unsafeClass.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        TaskContext tc = (TaskContext)unsafeClass.getMethod("allocateInstance", Class.class)
                .invoke(singleton.get(null), TaskContext.class);
        Field connectionField = TaskContext.class.getDeclaredField("connection");
        connectionField.setAccessible(true);
        connectionField.set(tc, connection);
        tc.setProperty("ru.inversion.db_prod_name", 2);
        return tc;
    }

    private static final class MarkedDataSet extends XXIDataSet<Object> {
        private int planBuilds;

        @Override
        DataSetSelectBuilder createMarkedAggregateSourceBuilder(List<String> predicates, SqlDialect dialect) {
            planBuilds++;
            return super.createMarkedAggregateSourceBuilder(predicates, dialect);
        }

        void resetReaderFlag() {
            needReCreateReader.setValue(false);
        }

        void refreshMarks() {
            fireMarkDataSetEvent(DataSetMarkEvent.MarkActionEnum.REFRESH);
        }
    }

    private static final class AggregateJdbc {
        private final CountDownLatch reading = new CountDownLatch(1);
        private final CountDownLatch resume = new CountDownLatch(1);
        private final AtomicInteger executions = new AtomicInteger();
        private final AtomicInteger closedResults = new AtomicInteger();
        private final AtomicInteger closedStatements = new AtomicInteger();

        private final ResultSetMetaData metadata = proxy(ResultSetMetaData.class, (unused, method, args) -> {
            switch (method.getName()) {
                case "getColumnCount": return 1;
                case "getColumnLabel": return "TOTAL";
                default: throw new AssertionError(method);
            }
        });

        Connection connection() {
            return proxy(Connection.class, (unused, method, args) -> {
                if ("prepareStatement".equals(method.getName()))
                    return statement();
                throw new AssertionError(method);
            });
        }

        private PreparedStatement statement() {
            return proxy(PreparedStatement.class, (unused, method, args) -> {
                switch (method.getName()) {
                    case "setObject":
                    case "setFetchSize": return null;
                    case "executeQuery": return result(executions.incrementAndGet());
                    case "close": closedStatements.incrementAndGet(); return null;
                    default: throw new AssertionError(method);
                }
            });
        }

        private ResultSet result(int execution) {
            AtomicInteger advances = new AtomicInteger();
            return proxy(ResultSet.class, (unused, method, args) -> {
                switch (method.getName()) {
                    case "next": return advances.getAndIncrement() == 0;
                    case "isClosed": return false;
                    case "getMetaData": return metadata;
                    case "getObject":
                        if (execution == 1) {
                            reading.countDown();
                            await(resume);
                        }
                        return 6 + execution;
                    case "close": closedResults.incrementAndGet(); return null;
                    default: throw new AssertionError(method);
                }
            });
        }

        private static <T> T proxy(Class<T> type, InvocationHandler handler) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
        }
    }
}
