package ru.inversion.dataset;

import java.util.Collections;
import java.util.List;

/** Изменение строк и итоговый курсор за одну операцию DataSet. */
public final class DataSetChange<P> {
    /** Операция завершилась. Исключение возникло при доставке уведомления. */
    public static final class NotificationException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        NotificationException(Throwable cause) {
            super("Ошибка уведомления об изменении DataSet", cause);
        }
    }

    public enum Kind { REMOVE, INSERT, UPDATE, PERMUTE }

    public static final class Range<P> {
        private final Kind kind;
        private final int from;
        private final int to;
        private final List<P> removed;
        private final int[] permutation;

        Range(Kind kind, int from, int to, List<P> removed, int[] permutation) {
            this.kind = kind;
            this.from = from;
            this.to = to;
            this.removed = removed == null ? Collections.emptyList() : Collections.unmodifiableList(removed);
            this.permutation = permutation;
        }

        public Kind getKind() { return kind; }

        /** Нижняя граница включительно. Удаления используют индексы до операции. */
        public int getFrom() { return from; }

        /** Верхняя граница исключительно. Вставки и замены используют итоговые индексы. */
        public int getTo() { return to; }

        /** Ссылки на удалённые или заменённые строки в порядке исходных индексов. */
        public List<P> getRemoved() { return removed; }

        /** Итоговая позиция строки, находившейся на указанной исходной позиции. */
        public int getNewIndex(int oldIndex) {
            if (permutation == null)
                throw new IllegalStateException("Нет перестановки");
            if (oldIndex < from || oldIndex >= to)
                throw new IndexOutOfBoundsException(String.valueOf(oldIndex));
            return permutation[oldIndex - from];
        }
    }

    private final List<Range<P>> ranges;
    private final int currentIndex;
    private final P currentRow;

    DataSetChange(List<Range<P>> ranges, int currentIndex, P currentRow) {
        this.ranges = ranges == null ? Collections.emptyList() : Collections.unmodifiableList(ranges);
        this.currentIndex = currentIndex;
        this.currentRow = currentRow;
    }

    /** Диапазоны в порядке изменения. Для группового удаления идут с конца списка. */
    public List<Range<P>> getRanges() { return ranges; }

    /** Индекс курсора после операции. При отсутствии выбора возвращает -1. */
    public int getCurrentIndex() { return currentIndex; }

    /** Ссылка на выбранную строку после операции. */
    public P getCurrentRow() { return currentRow; }
}
