package ru.inversion.meta;

import org.junit.jupiter.api.Test;
import ru.inversion.meta.impl.EntityDao;
import ru.inversion.tc.TaskContext;
import ru.inversion.utils.Jt2St;

import javax.persistence.Column;
import javax.persistence.Id;
import javax.persistence.Table;
import java.io.Serializable;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static java.util.Arrays.asList;
import static java.util.Collections.singletonMap;
import static org.junit.jupiter.api.Assertions.*;

class EntityDaoGetByKeyTest {

    @Test
    void bindsCompositeKeyInMetadataOrderOnBothDialects() throws Exception {
        for (int dialect : new int[]{1, 2}) {
            Jdbc jdbc = new Jdbc();
            IEntityMetaData<CompositeRow> metadata = EntityMetadataFactory.getEntityMetaData(CompositeRow.class);
            IEntityDao<CompositeRow, Long> dao = new EntityDao<>(metadata, taskContext(jdbc, dialect));
            Map<String, Object> values = new LinkedHashMap<>();
            Map<String, Object> key = new AbstractMap<String, Object>() {
                @Override
                public Set<Entry<String, Object>> entrySet() {
                    return values.entrySet();
                }
            };
            assertFalse(key instanceof Serializable);

            List<IEntityProperty<CompositeRow, ?>> ids = metadata.getIDList();
            assertEquals(2, ids.size());
            for (int i = ids.size() - 1; i >= 0; i--) {
                String name = ids.get(i).getPropertyName();
                values.put(name, "branch".equals(name) ? 70L : "A-17");
            }

            assertNull(dao.getByKey(key));
            assertEquals(1, jdbc.executes);
            assertEquals(Jt2St.convert(values.get(ids.get(0).getPropertyName())), jdbc.binds.get(0));
            assertEquals(Jt2St.convert(values.get(ids.get(1).getPropertyName())), jdbc.binds.get(1));
            String sql = jdbc.sql.toLowerCase(Locale.ROOT);
            int branch = sql.indexOf("branch_id = ?");
            int code = sql.indexOf("item_code = ?");
            assertTrue(branch >= 0 && code >= 0, sql);
            assertEquals("branch".equals(ids.get(0).getPropertyName()), branch < code);
            assertEquals(1, jdbc.statementCloses);
            assertEquals(1, jdbc.resultCloses);

            values.remove("code");
            assertThrows(IllegalArgumentException.class, () -> dao.getByKey(key));
            assertEquals(1, jdbc.executes);
        }
    }

    @Test
    void singleKeyUsesTheSameBindingAsGetById() throws Exception {
        Jdbc jdbc = new Jdbc();
        IEntityDao<SingleRow, Long> dao = new EntityDao<>(
                EntityMetadataFactory.getEntityMetaData(SingleRow.class), taskContext(jdbc, 2));

        assertNull(dao.getByKey(singletonMap("number", 55L)));
        assertNull(dao.getById(41L));

        assertEquals(2, jdbc.executes);
        assertEquals(asList(55, 41), jdbc.binds);
    }

    @Test
    void rejectsMissingExtraWrongAndNullKeyValuesBeforeJdbc() throws Exception {
        Jdbc jdbc = new Jdbc();
        TaskContext tc = taskContext(jdbc, 2);
        IEntityDao<CompositeRow, Long> dao = new EntityDao<>(
                EntityMetadataFactory.getEntityMetaData(CompositeRow.class), tc);
        Map<String, Object> key = new LinkedHashMap<>();

        assertThrows(IllegalArgumentException.class, () -> dao.getByKey(null));
        assertThrows(IllegalArgumentException.class, () -> dao.getByKey(key));
        key.put("branch", 5L);
        assertThrows(IllegalArgumentException.class, () -> dao.getByKey(key));
        key.put("ITEM_CODE", "A");
        assertThrows(IllegalArgumentException.class, () -> dao.getByKey(key));
        key.remove("ITEM_CODE");
        key.put("code", null);
        assertThrows(IllegalArgumentException.class, () -> dao.getByKey(key));
        key.put("code", "A");
        key.put("extra", "B");
        assertThrows(IllegalArgumentException.class, () -> dao.getByKey(key));

        IEntityDao<NoKeyRow, Long> noKey = new EntityDao<>(
                EntityMetadataFactory.getEntityMetaData(NoKeyRow.class), tc);
        assertThrows(IllegalStateException.class, () -> noKey.getByKey(singletonMap("number", 1L)));
        assertNull(jdbc.sql);
    }

    private static TaskContext taskContext(Jdbc jdbc, int dialect) throws Exception {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field singleton = unsafeClass.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        TaskContext tc = (TaskContext)unsafeClass.getMethod("allocateInstance", Class.class)
                .invoke(singleton.get(null), TaskContext.class);
        Field connection = TaskContext.class.getDeclaredField("connection");
        connection.setAccessible(true);
        connection.set(tc, jdbc.connection());
        tc.setProperty("ru.inversion.db_prod_name", dialect);
        return tc;
    }

    private static final class Jdbc {
        final List<Object> binds = new ArrayList<>();
        String sql;
        int executes;
        int statementCloses;
        int resultCloses;

        Connection connection() {
            return proxy(Connection.class, (unused, method, args) -> {
                if ("prepareStatement".equals(method.getName())) {
                    sql = (String)args[0];
                    return statement();
                }
                throw new AssertionError(method);
            });
        }

        private PreparedStatement statement() {
            return proxy(PreparedStatement.class, (unused, method, args) -> {
                switch (method.getName()) {
                    case "setObject": binds.add(args[1]); return null;
                    case "setFetchSize": return null;
                    case "executeQuery": executes++; return result();
                    case "close": statementCloses++; return null;
                    default: throw new AssertionError(method);
                }
            });
        }

        private ResultSet result() {
            return proxy(ResultSet.class, (unused, method, args) -> {
                switch (method.getName()) {
                    case "next": return false;
                    case "close": resultCloses++; return null;
                    default: throw new AssertionError(method);
                }
            });
        }

        private static <T> T proxy(Class<T> type, InvocationHandler handler) {
            return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
        }
    }

    @Table(name = "COMPOSITE_PK")
    public static class CompositeRow {
        private Long branch;
        private String code;

        @Id @Column(name = "BRANCH_ID") public Long getBranch() { return branch; }
        public void setBranch(Long branch) { this.branch = branch; }

        @Id @Column(name = "ITEM_CODE") public String getCode() { return code; }
        public void setCode(String code) { this.code = code; }
    }

    @Table(name = "SINGLE_PK")
    public static class SingleRow {
        private Long number;

        @Id @Column(name = "ROW_ID") public Long getNumber() { return number; }
        public void setNumber(Long number) { this.number = number; }
    }

    @Table(name = "NO_PK")
    public static class NoKeyRow {
        private Long number;

        @Column(name = "ROW_ID") public Long getNumber() { return number; }
        public void setNumber(Long number) { this.number = number; }
    }
}
