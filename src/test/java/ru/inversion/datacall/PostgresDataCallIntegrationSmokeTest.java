package ru.inversion.datacall;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import ru.inversion.db.session.SessionEnvironment;
import ru.inversion.db.session.cfg_impl.Pg_DataSourceCfgBuilder;
import ru.inversion.parser.statement.LangEnum;
import ru.inversion.tc.TaskContext;
import ru.inversion.utils.Jt2St;

import javax.json.Json;
import javax.json.JsonArray;
import javax.json.JsonReader;
import javax.persistence.Entity;
import java.io.StringReader;
import java.lang.reflect.Field;
import java.sql.Array;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Struct;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;

import static javax.persistence.ParameterMode.IN;
import static javax.persistence.ParameterMode.INOUT;
import static javax.persistence.ParameterMode.OUT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Запуск на тестовой PostgreSQL через JUnit 5 в IDE или Maven:
 * {@code mvn "-Dversion.surefire.plugin=2.22.2" "-Dtest=PostgresDataCallIntegrationSmokeTest" test}.
 * Задайте JINV_TEST_PG_URL, JINV_TEST_PG_USER и JINV_TEST_PG_PASSWORD
 * или инициализируйте SessionEnvironment через Logon.login перед тестами.
 * Нужны совместимые с TaskContext USERENV/DUAL, право TEMP и, для штатного
 * маршрута, установленный jf_exec.execute.
 */
@Isolated
class PostgresDataCallIntegrationSmokeTest {

    private static final String DIRECT_PROPERTY = "ru.inversion.datacall.pg_anonymous_direct";
    private static final String SQL = "BEGIN\n"
            + "  :doubled := :amount * 2;\n"
            + "  :balance := :%s + COALESCE(:amount, 0) + 1;\n"
            + "  INSERT INTO pg_temp.jinv_datacall_smoke (value) VALUES (:balance);\n"
            + "END;";

    @Test
    void jfExec() throws Exception {
        checkCall(false, JsonSqlCall.class);
    }

    @Test
    void direct() throws Exception {
        checkCall(true, PGAnonymousSqlCall.class);
    }

    @Test
    void directEarlyReturnPublishesCurrentOutAndInoutValues() throws Exception {
        withContext(true, tc -> {
            CallStatement block = CallBuilder.NEW().lang(LangEnum.PL_pgSQL)
                    .sql("BEGIN\n"
                            + "  IF :mode = 0 THEN RETURN; END IF;\n"
                            + "  :balance := :balance + 1;\n"
                            + "  BEGIN\n"
                            + "    IF :mode = 1 THEN\n"
                            + "      :answer := 42;\n"
                            + "      RETURN /* завершение вложенного блока */;\n"
                            + "    END IF;\n"
                            + "    IF :mode = 2 THEN RAISE EXCEPTION 'проверка обработчика'; END IF;\n"
                            + "  EXCEPTION WHEN raise_exception THEN\n"
                            + "    :answer := 84;\n"
                            + "    RETURN;\n"
                            + "  END;\n"
                            + "  CASE :mode WHEN 3 THEN\n"
                            + "    FOR i IN 1..1 LOOP :answer := 126; RETURN; END LOOP;\n"
                            + "  ELSE NULL; END CASE;\n"
                            + "  :answer := 99;\n"
                            + "END;")
                    .parameter(IN, "mode", Types.INTEGER, null, Integer.class, null, false)
                    .parameter(INOUT, "balance", Types.INTEGER, null, Integer.class, null, false)
                    .parameter(OUT, "answer", Types.INTEGER, null, Integer.class, null, false)
                    .build();

            try (IDataCall call = new PGAnonymousSqlCall(tc, block, null, "early_return", false)) {
                Integer[] answers = {null, 42, 84, 126, 99};
                for (int mode = 0; mode < answers.length; mode++) {
                    call.setParameter("mode", mode);
                    call.setParameter("balance", 10);
                    call.execute();
                    assertEquals(answers[mode], call.getParameter("answer"));
                    assertEquals(mode == 0 ? 10 : 11, call.getParameter("balance"));
                }
            }
        });
    }

    @Test
    void directLegacyVarcharArrayAliasAcceptsFlatInput() throws Exception {
        withContext(true, tc -> {
            try (Statement statement = tc.getConnection().createStatement()) {
                statement.execute("CREATE DOMAIN pg_temp.t_tab_varchar2_2000 AS varchar(2000)[]");
            }

            CallStatement block = CallBuilder.NEW().lang(LangEnum.PL_pgSQL)
                    .sql("BEGIN :column := array_append(:column, 'BS3'); END;")
                    .parameter(INOUT, "column", Types.ARRAY, "T_TAB_VARCHAR2_2000", String.class, null, true)
                    .build();

            try (IDataCall call = new PGAnonymousSqlCall(tc, block, null, "legacy_array")) {
                call.setParameter("column", Collections.singletonList("BS2"));
                call.execute();
                assertEquals(Arrays.asList("BS2", "BS3"), call.getParameter("column"));
            }
        });
    }

    @Test
    void directStructuredValuesAndIsoDates() throws Exception {
        withContext(true, tc -> {
            Connection connection = tc.getConnection();
            String type = createRecordType(connection);
            Timestamp stamp = Timestamp.valueOf("2026-12-08 14:25:00.123456");
            LocalDate day = LocalDate.of(2026, 12, 8);
            OffsetDateTime offset = OffsetDateTime.parse("2026-12-08T14:25:00.123456+03:00");
            Rec row = new Rec(5, stamp.toLocalDateTime());
            CallStatement block = CallBuilder.NEW().lang(LangEnum.PL_pgSQL)
                    .sql("BEGIN\n"
                            + "  :rec := ROW((:rec).n + 1, (:rec).stamp);\n"
                            + "  :raw := :rec;\n"
                            + "  :records := array_append(:records, :rec);\n"
                            + "  :doc := jsonb_set(:doc::jsonb, '{n}', to_jsonb((:rec).n))::text;\n"
                            + "  :copied := :docs;\n"
                            + "  :stamp := :stamp + INTERVAL '1 microsecond';\n"
                            + "  :stamp_text := :wire::jsonb ->> 'stamp';\n"
                            + "END;")
                    .parameter(INOUT, "rec", Types.STRUCT, type, Rec.class, null, true)
                    .parameter(OUT, "raw", Types.STRUCT, type, null, null, true)
                    .parameter(INOUT, "records", Types.ARRAY, type + "[]", Rec.class, null, true)
                    .parameter(INOUT, "numbers", Types.ARRAY, "integer[]", Integer.class, null, true)
                    .parameter(INOUT, "doc", Jt2St.typeOf("JSON_STRUCT"), null, null, null, true)
                    .parameter(IN, "docs", Jt2St.typeOf("JSON_ARRAY"), null, null, null, true)
                    .parameter(OUT, "copied", Jt2St.typeOf("JSON_ARRAY"), null, Rec.class, null, true)
                    .parameter(INOUT, "stamp", Types.TIMESTAMP, null, Timestamp.class, null, true)
                    .parameter(INOUT, "day", Types.DATE, null, LocalDate.class, null, true)
                    .parameter(INOUT, "tz_value", Types.TIMESTAMP_WITH_TIMEZONE, null, OffsetDateTime.class, null, true)
                    .parameter(IN, "wire", Jt2St.typeOf("JSON_STRUCT"), null, null, null, true)
                    .parameter(OUT, "stamp_text", Types.VARCHAR, null, null, null, true)
                    .build();

            try (IDataCall call = new PGAnonymousSqlCall(tc, block, null, "structured", false);
                 Statement statement = connection.createStatement();
                 ResultSet rs = statement.executeQuery("SELECT ARRAY[ROW(7, NULL)::" + type + ", NULL]")) {
                assertTrue(rs.next());
                Array jdbcArray = rs.getArray(1);
                try {
                    call.setParameter("rec", row);
                    call.setParameter("records", jdbcArray);
                    call.setParameter("numbers", new int[]{3, 9});
                    call.setParameter("doc", "{\"n\":0}");
                    call.setParameter("docs", Arrays.asList(row, null));
                    call.setParameter("stamp", stamp);
                    call.setParameter("day", day);
                    call.setParameter("tz_value", offset);
                    call.setParameter("wire", Collections.singletonMap("stamp", new Date(stamp.getTime())));
                    call.execute();

                    assertEquals(6, ((Rec)call.getParameter("rec")).getN());
                    Struct raw = (Struct)call.getParameter("raw");
                    assertEquals(6L, ((Number)raw.getAttributes()[0]).longValue());
                    assertEquals(stamp, raw.getAttributes()[1]);
                    List<?> records = (List<?>)call.getParameter("records");
                    assertEquals(3, records.size());
                    assertEquals(7, ((Rec)records.get(0)).getN());
                    assertNull(records.get(1));
                    assertEquals(stamp.toLocalDateTime(), ((Rec)records.get(2)).getStamp());
                    assertEquals(Arrays.asList(3, 9), call.getParameter("numbers"));
                    try (JsonReader reader = Json.createReader(new StringReader((String)call.getParameter("doc")))) {
                        assertEquals(6, reader.readObject().getInt("n"));
                    }
                    List<?> copied = (List<?>)call.getParameter("copied");
                    assertEquals(stamp.toLocalDateTime(), ((Rec)copied.get(0)).getStamp());
                    assertNull(copied.get(1));
                    assertEquals(Timestamp.valueOf("2026-12-08 14:25:00.123457"), call.getParameter("stamp"));
                    assertEquals(day, call.getParameter("day"));
                    assertEquals(offset.toInstant(), ((OffsetDateTime)call.getParameter("tz_value")).toInstant());
                    assertEquals("2026-12-08T14:25:00.123", call.getParameter("stamp_text"));
                    assertEquals(2, ((Object[])jdbcArray.getArray()).length);

                    call.setParameter("rec", raw);
                    call.setParameter("records", Collections.emptyList());
                    call.setParameter("numbers", null);
                    call.setParameter("doc", null);
                    call.setParameter("docs", Json.createArrayBuilder().build());
                    call.setParameter("wire", Collections.singletonMap("stamp", stamp));
                    call.execute();
                    assertEquals(7, ((Rec)call.getParameter("rec")).getN());
                    assertEquals(Collections.emptyList(), call.getParameter("copied"));
                    assertNull(call.getParameter("numbers"));
                    assertNull(call.getParameter("doc"));
                    assertEquals("2026-12-08T14:25:00.123456", call.getParameter("stamp_text"));
                } finally {
                    jdbcArray.free();
                }
            }
        });
    }

    @Test
    void jdbcJsonArrayBindsIsoDatesInStructsAndTimestamps() throws Exception {
        withContext(true, tc -> {
            try (Statement jdbc = tc.getConnection().createStatement()) {
                jdbc.execute("CREATE TEMP TABLE jinv_json_array_payload (payload jsonb)");
                String recordType = createRecordType(tc.getConnection());
                LocalDateTime stamp = LocalDateTime.parse("2026-12-16T14:25:00.123456");

                JsonArray structs = bindJsonArray(tc, jdbc, recordType + "[]", Arrays.asList(new Rec(7, stamp), null));
                JsonArray times = bindJsonArray(tc, jdbc, "timestamp[]", Arrays.asList(Timestamp.valueOf(stamp), null));
                Timestamp instant = Timestamp.from(OffsetDateTime.parse("2026-12-16T14:25:00.123456+03:00").toInstant());
                JsonArray zonedTimes = bindJsonArray(tc, jdbc, "timestamptz[]", Collections.singletonList(instant));

                assertEquals("2026-12-16T14:25:00.123456", structs.getJsonObject(0).getString("stamp"));
                assertEquals("7", structs.getJsonObject(0).getString("n"));
                assertTrue(structs.isNull(1));
                assertEquals("2026-12-16T14:25:00.123456", times.getString(0));
                assertTrue(times.isNull(1));
                assertEquals("2026-12-16T11:25:00.123456Z", zonedTimes.getString(0));
            }
        });
    }

    private static JsonArray bindJsonArray(TaskContext tc, Statement jdbc, String elementType, List<?> values) throws SQLException {
        CallStatement call = CallBuilder.NEW()
                .sql("INSERT INTO jinv_json_array_payload VALUES (CAST(:payload AS jsonb))")
                .parameter(IN, "payload", Jt2St.typeOf("JSON_ARRAY"), elementType, null, null, true)
                .build();
        try (CallWork work = call.createCallWork(tc, null)) {
            work.set("payload", values).execute();
        }
        JsonArray json;
        try (ResultSet rows = jdbc.executeQuery("SELECT payload FROM jinv_json_array_payload")) {
            assertTrue(rows.next());
            try (JsonReader reader = Json.createReader(new StringReader(rows.getString(1)))) {
                json = reader.readArray();
            }
        }
        jdbc.executeUpdate("DELETE FROM jinv_json_array_payload");
        return json;
    }

    private static String createRecordType(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE TYPE pg_temp.jinv_anonymous_rec AS (n integer, stamp timestamp)");
            try (ResultSet rs = statement.executeQuery("SELECT nspname FROM pg_namespace WHERE oid = pg_my_temp_schema()")) {
                assertTrue(rs.next());
                return rs.getString(1) + ".jinv_anonymous_rec";
            }
        }
    }

    @Entity
    public static class Rec {
        private Integer n;
        private LocalDateTime stamp;

        public Rec() {}

        Rec(Integer n, LocalDateTime stamp) {
            this.n = n;
            this.stamp = stamp;
        }

        public Integer getN() { return n; }
        public void setN(Integer n) { this.n = n; }
        public LocalDateTime getStamp() { return stamp; }
        public void setStamp(LocalDateTime stamp) { this.stamp = stamp; }
    }

    private static void checkCall(boolean direct, Class<? extends IDataCall> implementation) throws Exception {
        withContext(direct, tc -> {
            Connection connection = tc.getConnection();
            assertFalse(connection.getAutoCommit());
            try (Statement statement = connection.createStatement()) {
                statement.execute("CREATE TEMP TABLE jinv_datacall_smoke (value integer) ON COMMIT PRESERVE ROWS");
            }
            // Коммитим только создание временной таблицы, чтобы проверять полный rollback вызовов.
            connection.commit();

            // В jf_exec начальное значение передаётся отдельным IN-параметром.
            String initialBalanceParam = direct ? "balance" : "opening_balance";
            CallBuilder callBuilder = CallBuilder.NEW()
                    .sql(String.format(SQL, initialBalanceParam))
                    .lang(LangEnum.PL_pgSQL)
                    .parameter(IN, "amount", Types.INTEGER, null, Integer.class, null, false)
                    .parameter(OUT, "doubled", Types.INTEGER, null, Integer.class, null, false)
                    .parameter(direct ? INOUT : OUT, "balance", Types.INTEGER, null, Integer.class, null, false);
            if (!direct)
                callBuilder.parameter(IN, initialBalanceParam, Types.INTEGER, null, Integer.class, null, false);

            // Разным описаниям параметров нужны разные имена в кэше SQLCallBuilder.
            try (IDataCall call = SQLCallBuilder.NEW(tc)
                    .name(direct ? "postgresDatacallSmokeDirect" : "postgresDatacallSmokeJfExec")
                    .callStatement(name -> callBuilder.build())
                    .build()) {
                assertInstanceOf(implementation, call);

                call.setParameter("amount", 7);
                call.setParameter(initialBalanceParam, 10);
                call.execute();
                assertEquals(7, call.getParameter("amount"));
                assertEquals(14, call.getParameter("doubled"));
                assertEquals(18, call.getParameter("balance"));

                // Для jf_exec переносим OUT первого вызова во вход второго явно.
                if (!direct)
                    call.setParameter(initialBalanceParam, call.getParameter("balance"));
                call.setParameter("amount", null);
                call.execute();
                assertNull(call.getParameter("amount"));
                assertNull(call.getParameter("doubled"));
                assertEquals(19, call.getParameter("balance"));

                assertFalse(connection.getAutoCommit());
                assertEquals(2, rowCount(connection));
                connection.rollback();
                assertEquals(0, rowCount(connection));
            }
        });
    }

    @FunctionalInterface
    private interface ContextTest {
        void run(TaskContext tc) throws Exception;
    }

    private static void withContext(boolean direct, ContextTest test) throws Exception {
        String url = System.getenv("JINV_TEST_PG_URL");
        boolean configureSession = url != null && !url.isEmpty();

        // У SessionEnvironment нет публичного сброса. После теста восстанавливаем исходное окружение.
        Field session = SessionEnvironment.class.getDeclaredField("instance");
        session.setAccessible(true);
        Object previousSession = session.get(null);
        assumeTrue(configureSession || previousSession != null,
                "Задайте JINV_TEST_PG_* или вызовите Logon.login перед тестами");

        String previousMode = System.getProperty(DIRECT_PROPERTY);
        try {
            if (configureSession) {
                assertTrue(url.startsWith("jdbc:postgresql:"), "JINV_TEST_PG_URL должен быть JDBC URL PostgreSQL");
                session.set(null, null);
                SessionEnvironment.initialize(new Pg_DataSourceCfgBuilder("DataCallSmoke")
                        .dbUrl(url)
                        .login(requiredEnv("JINV_TEST_PG_USER"))
                        .password(requiredEnv("JINV_TEST_PG_PASSWORD"))
                        .usePseudoConnection(false)
                        .build());
            }

            System.setProperty(DIRECT_PROPERTY, Boolean.toString(direct));
            try (TaskContext tc = new TaskContext()) {
                assertTrue(tc.isPostgreSql(), "Для smoke-теста требуется тестовая PostgreSQL");
                test.run(tc);
            }
        } finally {
            if (previousMode == null)
                System.clearProperty(DIRECT_PROPERTY);
            else
                System.setProperty(DIRECT_PROPERTY, previousMode);
            if (configureSession)
                session.set(null, previousSession);
        }
    }

    private static int rowCount(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SELECT count(*) FROM pg_temp.jinv_datacall_smoke")) {
            assertTrue(rows.next());
            return rows.getInt(1);
        }
    }

    private static String requiredEnv(String name) {
        String value = System.getenv(name);
        assertTrue(value != null && !value.isEmpty(), "Задайте " + name);
        return value;
    }
}
