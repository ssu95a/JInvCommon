package ru.inversion.dataset;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.*;
import static ru.inversion.dataset.DataSetChange.Kind.*;
import static ru.inversion.dataset.IDataSet.InsertRowModeEnum.FIRST;
import static ru.inversion.dataset.IDataSet.InsertRowModeEnum.LAST;

class DataSetChangeTest {
    @Test
    void deletionAndClearExposeTheOriginalInstancesAndTheFinalCursor() {
        String first = new String("равные");
        String second = new String("равные");
        ArrayDataSet<String> ds = new ArrayDataSet<>(String.class);
        ds.insertRows(asList(first, second, "B", "D", "E"), LAST, false);
        List<DataSetChange<String>> events = new ArrayList<>();
        ds.setChangeListener(change -> {
            assertEquals(ds.getCurrentRowNum(), change.getCurrentIndex());
            assertSame(ds.getCurrentRow(), change.getCurrentRow());
            if (change.getCurrentIndex() >= 0) {
                assertTrue(ds.setCurrentRowNum(change.getCurrentIndex()));
                assertTrue(ds.setCurrentRow(change.getCurrentRow()));
            }
            events.add(change);
        });

        ds.setCurrentRow(second);
        assertEquals(1, ds.getCurrentRowNum());
        events.clear();

        assertEquals(3, ds.removeRows((r, ignored) -> r == first || r == second || r.equals("D"), null));

        DataSetChange<String> deletion = events.get(0);
        assertEquals(2, deletion.getRanges().size());
        assertRange(deletion.getRanges().get(0), REMOVE, 3, 4);
        assertEquals(Collections.singletonList("D"), deletion.getRanges().get(0).getRemoved());
        assertRange(deletion.getRanges().get(1), REMOVE, 0, 2);
        assertSame(first, deletion.getRanges().get(1).getRemoved().get(0));
        assertSame(second, deletion.getRanges().get(1).getRemoved().get(1));
        assertEquals(asList("B", "E"), ds.getRows());
        assertEquals(0, deletion.getCurrentIndex());
        assertEquals("B", deletion.getCurrentRow());

        List<String> rows = ds.getRows();
        ds.clear();

        DataSetChange<String> clear = events.get(1);
        assertRange(clear.getRanges().get(0), REMOVE, 0, 2);
        assertEquals(asList("B", "E"), clear.getRanges().get(0).getRemoved());
        assertEquals(-1, clear.getCurrentIndex());
        assertNull(clear.getCurrentRow());
        assertSame(rows, ds.getRows());
        assertTrue(rows.isEmpty());
        assertEquals(2, events.size());
    }

    @Test
    void groupRemovalNotifiesInlineAndReportsFailuresAfterThePreciseChange() {
        ArrayDataSet<String> ds = new ArrayDataSet<>(String.class);
        ds.insertRows(asList("A", "B", "C", "D"), LAST, true);
        List<String> trace = new ArrayList<>();
        IllegalStateException firstFailure = new IllegalStateException("первый DELETE");
        IllegalStateException secondFailure = new IllegalStateException("второй DELETE");
        ds.setChangeListener(change -> {
            trace.add("точное " + ds.getRows() + " курсор " + change.getCurrentRow());
            if (change.getRanges().get(0).getKind() == REMOVE) {
                assertEquals(2, change.getRanges().size());
                assertEquals(Collections.singletonList("C"), change.getRanges().get(0).getRemoved());
                assertEquals(Collections.singletonList("A"), change.getRanges().get(1).getRemoved());
            }
        });
        ds.addRowListener(event -> {
            trace.add(event.getRowOperation() + " " + ds.getRows());
            if ("C".equals(event.getOldRow())) {
                assertThrows(IllegalStateException.class, () -> ds.insertRow("X", FIRST, false));
                throw firstFailure;
            }
            if ("A".equals(event.getOldRow()))
                throw secondFailure;
        });

        DataSetChange.NotificationException failure = assertThrows(DataSetChange.NotificationException.class,
                () -> ds.removeRows((r, ignored) -> r.equals("A") || r.equals("C"), null));

        assertSame(firstFailure, failure.getCause());
        assertArrayEquals(new Throwable[]{secondFailure}, firstFailure.getSuppressed());
        assertEquals(asList("B", "D"), ds.getRows());
        assertEquals(asList("DELETE [A, B, D]", "DELETE [B, D]", "точное [B, D] курсор B"), trace);

        ds.insertRow("X", FIRST, false);
        assertEquals(asList("X", "B", "D"), ds.getRows());
        assertEquals("B", ds.getCurrentRow());
    }

    @Test
    void legacyNavigationAndAfterRunBeforeThePreciseChange() {
        Pages reader = new Pages(Collections.singletonList("A"));
        ReaderDataSet<String> ds = new ReaderDataSet<>(String.class, ignored -> reader);
        List<String> trace = new ArrayList<>();
        IllegalStateException afterFailure = new IllegalStateException("EXECUTE AFTER");
        ds.addRowListener(event -> trace.add("INSERT " + ds.getCurrentRowNum()));
        ds.addNavigationListener(event -> {
            trace.add("навигация " + ds.getCurrentRowNum());
            assertThrows(IllegalStateException.class, ds::clear);
        });
        ds.addDataSetListener(event -> {
            if (event.isBefore())
                trace.add("BEFORE " + reader.reads);
            else {
                trace.add("AFTER " + ds.getCurrentRowNum());
                throw afterFailure;
            }
        });
        ds.setChangeListener(event -> trace.add("точное " + event.getCurrentRow()));

        DataSetChange.NotificationException failure = assertThrows(DataSetChange.NotificationException.class,
                ds::executeQuery);

        assertSame(afterFailure, failure.getCause());
        assertEquals(asList("BEFORE 0", "INSERT -1", "навигация 0", "AFTER 0", "точное A"), trace);
        assertEquals(Collections.singletonList("A"), ds.getRows());
    }

    @Test
    void legacyBeforeCanStillAbortTheQueryBeforeReading() {
        Pages reader = new Pages(Collections.singletonList("A"));
        ReaderDataSet<String> ds = new ReaderDataSet<>(String.class, ignored -> reader);
        ds.setChangeListener(event -> fail("Данные ещё не изменены"));
        IllegalStateException beforeFailure = new IllegalStateException("EXECUTE BEFORE");
        ds.addDataSetListener(event -> {
            assertTrue(event.isBefore());
            throw beforeFailure;
        });

        DataSetException failure = assertThrows(DataSetException.class, ds::executeQuery);

        assertSame(beforeFailure, failure.getCause());
        assertEquals(0, reader.reads);
        assertTrue(ds.isEmpty());
    }

    @Test
    void publishesInsertionReplacementAndStablePermutation() {
        String b = new String("B");
        String otherB = new String("B");
        ArrayDataSet<String> ds = new ArrayDataSet<>(String.class);
        List<DataSetChange<String>> events = new ArrayList<>();
        ds.setChangeListener(events::add);

        ds.insertRows(asList(b, "C", "A", otherB, b), LAST, false);
        ds.setCurrentRowNum(4);
        ds.sort(Comparator.naturalOrder());
        ds.updateCurrentRow("D");

        assertRange(events.get(0).getRanges().get(0), INSERT, 0, 5);
        assertTrue(events.get(1).getRanges().isEmpty());
        DataSetChange<String> reorder = events.get(2);
        DataSetChange.Range<String> permutation = reorder.getRanges().get(0);
        assertRange(permutation, PERMUTE, 0, 5);
        assertArrayEquals(new int[] {1, 4, 0, 2, 3}, new int[] {permutation.getNewIndex(0),
                permutation.getNewIndex(1), permutation.getNewIndex(2), permutation.getNewIndex(3),
                permutation.getNewIndex(4)});
        assertSame(b, ds.getRows().get(1));
        assertSame(otherB, ds.getRows().get(2));
        assertSame(b, reorder.getCurrentRow());
        assertEquals(3, reorder.getCurrentIndex());
        assertRange(events.get(3).getRanges().get(0), UPDATE, 3, 4);
        assertSame(b, events.get(3).getRanges().get(0).getRemoved().get(0));
        assertEquals("D", events.get(3).getCurrentRow());
    }

    @Test
    void reentrantPredicateAndFailingComparatorLeaveRowsAndCursorIntact() {
        ArrayDataSet<String> ds = new ArrayDataSet<>(String.class);
        ds.insertRows(asList("C", "A", "B"), LAST, true);
        ds.setChangeListener(event -> fail("Данные ещё не изменены"));

        assertThrows(IllegalStateException.class, () -> ds.removeRows((row, ignored) -> {
            ds.clear();
            return true;
        }, null));
        assertThrows(IllegalArgumentException.class, () -> ds.sort((a, b) -> {
            if (a.equals("B") || b.equals("B"))
                throw new IllegalArgumentException("компаратор");
            return a.compareTo(b);
        }));

        assertEquals(asList("C", "A", "B"), ds.getRows());
        assertEquals(0, ds.getCurrentRowNum());
        assertEquals("C", ds.getCurrentRow());
    }

    @Test
    void legacyListenersKeepTheirOriginalTimingAfterUnsubscribe() {
        ArrayDataSet<String> ds = new ArrayDataSet<>(String.class);
        ds.insertRows(asList("A", "B", "C", "D"), LAST, false);
        ds.setChangeListener(event -> fail("Подписка снята"));
        ds.setChangeListener(null);

        List<String> trace = new ArrayList<>();
        ds.addRowListener(event -> trace.add(event.getRowIndex() + ":" + event.getOldRow() + ":" + ds.getRows()));
        ds.removeRows((r, ignored) -> r.equals("A") || r.equals("C"), null);
        ds.clear();

        assertEquals(asList("2:C:[A, B, D]", "0:A:[B, D]", "-1:null:[]"), trace);
    }

    @Test
    void readerQueryAndExplicitPageFetchPublishSynchronously() throws Exception {
        Pages old = new Pages(Collections.singletonList("OLD"));
        ReaderDataSet<String> ds = new ReaderDataSet<>(String.class, ignored -> old);
        ds.executeQuery();

        Pages current = new Pages(asList("A", "B"), asList("C", "D"));
        ds.setDataReaderSupplier(ignored -> current);
        List<DataSetChange<String>> events = new ArrayList<>();
        List<DataSetRowEvent<String>> legacy = new ArrayList<>();
        Thread caller = Thread.currentThread();
        ds.setChangeListener(event -> {
            assertSame(caller, Thread.currentThread());
            assertEquals(ds.getCurrentRowNum(), event.getCurrentIndex());
            assertSame(ds.getCurrentRow(), event.getCurrentRow());
            events.add(event);
        });
        ds.addRowListener(legacy::add);

        ds.executeQuery();

        assertEquals(1, current.reads);
        assertEquals(1, old.closes);
        assertEquals(asList("A", "B"), ds.getRows());
        assertEquals(1, events.size());
        DataSetChange<String> replacement = events.get(0);
        assertRange(replacement.getRanges().get(0), REMOVE, 0, 1);
        assertEquals(Collections.singletonList("OLD"), replacement.getRanges().get(0).getRemoved());
        assertRange(replacement.getRanges().get(1), INSERT, 0, 2);
        assertEquals("A", replacement.getCurrentRow());

        assertTrue(ds.swappingData());
        assertEquals(2, current.reads);
        assertEquals(asList("A", "B", "C", "D"), ds.getRows());
        assertEquals(2, events.size());
        assertRange(events.get(1).getRanges().get(0), INSERT, 2, 4);
        assertEquals(2, legacy.get(2).getRowIndex());
        assertEquals("C", legacy.get(2).getNewRow());

        assertFalse(ds.swappingData());
        assertEquals(2, events.size());
    }

    @Test
    void sqlDataSetUsesTheSameExplicitPageContract() throws Exception {
        Pages reader = new Pages(asList("A", "B"), Collections.singletonList("C"));
        SQLDataSet<String> ds = new TestSqlDataSet(reader);
        List<DataSetChange<String>> events = new ArrayList<>();
        ds.setChangeListener(events::add);

        ds.executeQuery();
        assertEquals(1, reader.reads);
        assertEquals(1, events.size());
        assertRange(events.get(0).getRanges().get(0), INSERT, 0, 2);
        assertEquals(0, events.get(0).getCurrentIndex());

        assertTrue(ds.swappingData());
        assertEquals(2, reader.reads);
        assertEquals(2, events.size());
        assertRange(events.get(1).getRanges().get(0), INSERT, 2, 3);
        assertEquals(asList("A", "B", "C"), ds.getRows());

        ds.refreshCurrentDependentData();
        assertEquals(2, events.size());
    }

    private static void assertRange(DataSetChange.Range<?> range, DataSetChange.Kind kind, int from, int to) {
        assertEquals(kind, range.getKind());
        assertEquals(from, range.getFrom());
        assertEquals(to, range.getTo());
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
        private int closes;

        @SafeVarargs
        Pages(List<String>... pages) { this.pages = Arrays.asList(pages); }

        @Override public boolean isEOF() { return reads == pages.size(); }
        @Override public List<String> getNextPage(int count) { return pages.get(reads++); }
        @Override public void close() { closes++; }
        @Override public void executeQuery(IParameters parameters) { reads = 0; }
    }
}
