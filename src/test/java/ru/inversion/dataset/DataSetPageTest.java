package ru.inversion.dataset;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static java.util.Arrays.asList;
import static java.util.Collections.emptyList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.*;

class DataSetPageTest {

    @Test
    void applyingFilterListDoesNotClearFiltersWhilePageIsPending() throws Exception {
        Pages reader = new Pages(singletonList("A"));
        TestSqlDataSet ds = new TestSqlDataSet(reader);
        int filterId = ds.setFilter("id = 1", false, false);
        DataSetPage<String> page = ds.preparePage();

        DataSetException failure = assertThrows(DataSetException.class, () -> ds.applyFilterList(emptyList()));

        assertTrue(failure.getCause() instanceof IllegalStateException);
        assertEquals("id = 1", ds.predicates().get(filterId).getFilterStr());
        assertEquals(0, reader.reads);
        page.read();
        assertTrue(ds.applyPage(page));
        assertEquals(singletonList("A"), ds.getRows());
    }

    @Test
    void sequenceKeepsTheCursorAndOnlyPublishesAppliedRows() throws Exception {
        Pages reader = new Pages(singletonList("A"), asList("B", "C"), emptyList());
        ReaderDataSet<String> ds = new ReaderDataSet<>(String.class, ignored -> reader);
        ds.executeQuery();
        ds.setPageSize(2);
        Thread owner = Thread.currentThread();
        List<DataSetChange<String>> changes = new ArrayList<>();
        ds.setChangeListener(change -> {
            assertSame(owner, Thread.currentThread());
            changes.add(change);
        });

        DataSetPage<String> page = ds.preparePage();
        FutureTask<Void> work = start(page);

        work.get(5, TimeUnit.SECONDS);
        assertEquals(singletonList("A"), ds.getRows());
        assertTrue(changes.isEmpty());
        assertTrue(ds.applyPage(page));
        assertEquals(asList("A", "B", "C"), ds.getRows());
        assertEquals(1, changes.size());
        DataSetChange<String> change = changes.get(0);
        assertEquals(0, change.getCurrentIndex());
        assertEquals("A", change.getCurrentRow());
        assertEquals(1, change.getRanges().get(0).getFrom());
        assertEquals(3, change.getRanges().get(0).getTo());
        assertEquals(2, reader.lastCount);
        assertThrows(IllegalStateException.class, () -> ds.applyPage(page));

        DataSetPage<String> empty = ds.preparePage();
        empty.read();
        assertTrue(ds.applyPage(empty));

        DataSetPage<String> eof = ds.preparePage();
        eof.read();
        assertFalse(ds.applyPage(eof));
        assertEquals(1, changes.size());
        assertFalse(ds.swappingData());
        ds.close();
        assertEquals(1, reader.closes);
    }

    @Test
    void activeReadExcludesReaderReuseAndDiscardsOldPageBeforeRequery() throws Exception {
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Pages old = new Pages(singletonList("OLD"), singletonList("LATE"), singletonList("SKIPPED"));
        ReaderDataSet<String> ds = new ReaderDataSet<>(String.class, ignored -> old);
        ds.executeQuery();
        List<DataSetChange<String>> changes = new ArrayList<>();
        ds.setChangeListener(changes::add);
        old.beforePage = () -> {
            reading.countDown();
            await(release);
        };
        DataSetPage<String> page = ds.preparePage();
        FutureTask<Void> work = start(page);

        try {
            await(reading);
            assertThrows(IllegalStateException.class, ds::preparePage);
            assertThrows(IllegalStateException.class, ds::swappingData);
            assertThrows(IllegalStateException.class, ds::executeQuery);
            assertThrows(IllegalStateException.class, ds::close);
            assertThrows(IllegalStateException.class, page::read);
            assertThrows(IllegalStateException.class, () -> ds.applyPage(page));
            assertThrows(IllegalStateException.class, () -> ds.discardPage(page));
            assertEquals(0, old.closes);
            assertTrue(changes.isEmpty());
        }
        finally {
            release.countDown();
        }
        work.get(5, TimeUnit.SECONDS);

        ds.discardPage(page);
        assertEquals(1, old.closes);
        assertEquals(singletonList("OLD"), ds.getRows());
        assertFalse(ds.swappingData());
        assertTrue(changes.isEmpty());

        Pages current = new Pages(singletonList("NEW"));
        ds.setDataReaderSupplier(ignored -> current);
        ds.executeQuery();
        assertThrows(IllegalStateException.class, () -> ds.applyPage(page));
        assertEquals(singletonList("NEW"), ds.getRows());
        assertEquals(0, ds.getCurrentRowNum());
        assertEquals(1, changes.size());
        assertEquals("NEW", changes.get(0).getCurrentRow());
    }

    @Test
    void cancellingBeforeReadingLeavesReaderAvailableAndRejectsLateDispatch() throws Exception {
        Pages reader = new Pages(singletonList("A"), singletonList("B"));
        TestSqlDataSet ds = new TestSqlDataSet(reader);
        ds.executeQuery();
        DataSetPage<String> page = ds.preparePage();

        ds.discardPage(page);

        assertEquals(0, reader.closes);
        assertThrows(IllegalStateException.class, page::read);
        assertThrows(IllegalStateException.class, () -> ds.discardPage(page));
        assertTrue(ds.swappingData());
        assertEquals(asList("A", "B"), ds.getRows());
    }

    @Test
    void sqlReaderIsClosedOnlyAfterStaleReadHasFinished() throws Exception {
        Pages reader = new Pages(singletonList("A"), singletonList("B"));
        TestSqlDataSet ds = new TestSqlDataSet(reader);
        ds.executeQuery();
        DataSetPage<String> page = ds.preparePage();
        assertThrows(IllegalStateException.class, ds::executeQuery);
        assertThrows(IllegalStateException.class, ds::close);
        assertEquals(0, reader.closes);

        page.read();
        ds.discardPage(page);

        assertEquals(1, reader.closes);
        assertNull(ds.preparePage());
        assertEquals(singletonList("A"), ds.getRows());
        ds.close();
        assertEquals(1, reader.closes);
    }

    @Test
    void readFailureKeepsStorageAndDiscardClosesThePossiblyAdvancedReader() throws Exception {
        Pages reader = new Pages(singletonList("A"), singletonList("B"));
        ReaderDataSet<String> ds = new ReaderDataSet<>(String.class, ignored -> reader);
        ds.executeQuery();
        IllegalStateException readFailure = new IllegalStateException("Ошибка источника");
        reader.beforePage = () -> { throw readFailure; };
        DataSetPage<String> page = ds.preparePage();

        assertSame(readFailure, assertThrows(DataSetException.class, page::read).getCause());
        assertThrows(IllegalStateException.class, () -> ds.applyPage(page));
        ds.discardPage(page);

        assertEquals(singletonList("A"), ds.getRows());
        assertEquals(1, reader.closes);
        assertFalse(ds.swappingData());
    }

    @Test
    void discardDetachesTheReaderEvenIfClosingFails() throws Exception {
        Pages reader = new Pages(singletonList("A"), singletonList("B"));
        TestSqlDataSet ds = new TestSqlDataSet(reader);
        ds.executeQuery();
        DataSetPage<String> page = ds.preparePage();
        page.read();
        DataSetException closeFailure = new DataSetException("Ошибка закрытия reader");
        reader.closeFailure = closeFailure;

        assertSame(closeFailure, assertThrows(DataSetException.class, () -> ds.discardPage(page)));
        assertNull(ds.preparePage());
        assertEquals(singletonList("A"), ds.getRows());
        ds.close();
        assertEquals(1, reader.closes);
    }

    @Test
    void sqlPageSnapshotsLimitAndNeverPublishesAnOverrun() throws Exception {
        String property = "ru.inversion.db.maximum_records_fetched";
        String original = System.getProperty(property);
        try {
            Pages reader = new Pages(singletonList("A"), asList("B", "C"));
            TestSqlDataSet ds = new TestSqlDataSet(reader);
            ds.executeQuery();
            List<DataSetChange<String>> changes = new ArrayList<>();
            ds.setChangeListener(changes::add);
            System.setProperty(property, "2");
            DataSetPage<String> page = ds.preparePage();
            System.setProperty(property, "20");

            page.read();

            assertEquals(2, reader.lastCount);
            assertThrows(IllegalStateException.class, () -> ds.applyPage(page));
            assertEquals(singletonList("A"), ds.getRows());
            assertEquals(1, reader.closes);
            assertTrue(changes.isEmpty());
            assertNull(ds.preparePage());
        }
        finally {
            if (original == null)
                System.clearProperty(property);
            else
                System.setProperty(property, original);
        }
    }

    @Test
    void pageCannotBeAppliedToAnotherDataSetAndNotificationFailureDoesNotLoseRows() throws Exception {
        Pages reader = new Pages(singletonList("A"), singletonList("B"), singletonList("C"));
        TestSqlDataSet ds = new TestSqlDataSet(reader);
        ds.executeQuery();
        DataSetPage<String> page = ds.preparePage();
        page.read();

        ArrayDataSet<String> other = new ArrayDataSet<>();
        assertThrows(IllegalStateException.class, () -> other.applyPage(page));
        ds.setChangeListener(change -> { throw new IllegalStateException("Ошибка слушателя"); });
        assertThrows(DataSetChange.NotificationException.class, () -> ds.applyPage(page));
        assertEquals(asList("A", "B"), ds.getRows());
        assertEquals(0, reader.closes);

        ds.setChangeListener(null);
        assertTrue(ds.swappingData());
        assertEquals(asList("A", "B", "C"), ds.getRows());
    }

    @Test
    void legacyReaderCloseRemainsUnchangedBeforeOptingIntoPreparedPages() throws Exception {
        Pages reader = new Pages(Collections.singletonList("A"));
        ReaderDataSet<String> ds = new ReaderDataSet<>(String.class, ignored -> reader);
        ds.executeQuery();
        ds.close();
        assertEquals(0, reader.closes);
    }

    private static FutureTask<Void> start(DataSetPage<?> page) {
        FutureTask<Void> work = new FutureTask<>(() -> {
            page.read();
            return null;
        });
        Thread worker = new Thread(work, "test-page-reader");
        worker.setDaemon(true);
        worker.start();
        return work;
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

    private static final class TestSqlDataSet extends SQLDataSet<String> {
        TestSqlDataSet(ISQLDataReader<String> reader) {
            super(null, String.class);
            dataReader = reader;
        }
    }

    private static final class Pages implements ISQLDataReader<String> {
        private final List<List<String>> pages;
        private int reads;
        private int lastCount;
        private int closes;
        private Runnable beforePage;
        private DataSetException closeFailure;

        @SafeVarargs
        Pages(List<String>... pages) { this.pages = Arrays.asList(pages); }
        @Override public boolean isEOF() { return reads == pages.size(); }
        @Override public List<String> getNextPage(int count) {
            lastCount = count;
            if (beforePage != null)
                beforePage.run();
            return pages.get(reads++);
        }
        @Override public void close() throws DataSetException {
            closes++;
            if (closeFailure != null)
                throw closeFailure;
        }
        @Override public void executeQuery(IParameters parameters) { reads = 0; }
    }
}
