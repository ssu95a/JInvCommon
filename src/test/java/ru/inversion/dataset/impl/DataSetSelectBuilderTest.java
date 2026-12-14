package ru.inversion.dataset.impl;

import org.junit.Test;
import ru.inversion.dataset.IParameters;
import ru.inversion.dataset.ISQLExpression;
import ru.inversion.db.dialect.SqlDialect;
import ru.inversion.db.dialect.SqlDialectFactory;
import ru.inversion.dataset.parser.jdbc.Parameter;
import ru.inversion.dataset.parser.jdbc.PreparedSql;

import java.time.LocalDate;
import java.util.*;

import static org.junit.Assert.*;

public class DataSetSelectBuilderTest {

    private static final class Params implements IParameters {
        private final Map<String, Object> names = new HashMap<>();
        private final Map<Integer, Object> indexes = new HashMap<>();
       public Params set(String name, Object value) {names.put(name, value); return this;}
       public Params set(int number, Object value) {indexes.put(number, value); return this;}
        @Override public Object getParameter(String name) {return names.get(name);}
        @Override public Object getParameter(int index) {return indexes.get(index);}
        @Override public boolean hasParameter(String name) {return names.containsKey(name);}
        @Override public boolean hasParameter(int index) {return indexes.containsKey(index);}
    }

    private static final class Expr implements ISQLExpression {
        private final String sql;
        final Params params = new Params();
        Expr(String sql) {this.sql=sql;}
       public Expr set(String name, Object value) {params.set(name,value);return this;}
       public Expr set(int index, Object value) {params.set(index,value);return this;}
        @Override public String getSQL(){return sql;}
        @Override public Object getParameter(String name){return params.getParameter(name);}
        @Override public Object getParameter(int index){return params.getParameter(index);}
        @Override public boolean hasParameter(String name){return params.hasParameter(name);}
        @Override public boolean hasParameter(int index){return params.hasParameter(index);}
    }

    @Test public void predicateKeepsLegacyLiteralWithoutSpaceAfterEqualsInBothDialects() {
        LocalDate date = LocalDate.of(2026, 1, 1);
        for (SqlDialect dialect : Arrays.asList(SqlDialectFactory.ORACLE, SqlDialectFactory.POSTGRES)) {
            DataSetSelectBuilder builder = DataSetSelectBuilder.forDataSet(
                    "SELECT crepname, id_rep, drepstart, drepend, creptype FROM F401N_REP", dialect);
            builder.addPredicate("creptype=~'401'~ AND :date2 BETWEEN NVL(drepstart,:date2) AND NVL(drepend,:date2)");
            builder.orderBy("drepstart desc NULLS FIRST");

            PreparedSql prepared = builder.prepare();
            assertTrue(prepared.getSql(), prepared.getSql().contains(
                    "creptype='401' AND ? BETWEEN NVL(drepstart,?) AND NVL(drepend,?)"));
            assertEquals(Arrays.asList(date, date, date), builder.values(new Params().set("date2", date)));
        }
    }

    @Test public void namedParameterOutsideExpressionsWithMultipleSourcesThrows() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select id from t where root = :id", SqlDialectFactory.POSTGRES);
        b.addPredicate(new Expr("a = :id").set("id",10));
        b.addPredicate(new Expr("b = :id").set("id",20));
        try {b.values(new Params()); fail("Missing conflict");}
        catch (IllegalStateException e) {assertTrue(e.getMessage().contains("Conflicting SQL parameter :id"));}
    }

    @Test public void repeatedNamedParameterUsesItsOwnExpression() {
        DataSetSelectBuilder b = DataSetSelectBuilder.forDataSet(
                "select id from t union all select id from u", SqlDialectFactory.POSTGRES);
        Expr first = new Expr("id >= :cat or id = :cat").set("cat", 10);
        b.addPredicate(first);
        b.addPredicate(new Expr(first.getSQL()).set("cat", 20));
        b.orderBy(new Expr("case when id = :cat then 0 else 1 end").set("cat", 30));

        assertEquals(Arrays.asList(10, 10, 20, 20, 30), b.values(new Params()));
        first.set("cat", 40);
        assertEquals(Arrays.asList(40, 40, 20, 20, 30), b.values(new Params()));
    }

    @Test public void explicitNullDatasetOverridesBothExpressions() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select id from t", SqlDialectFactory.POSTGRES);
        b.addPredicate(new Expr("a = :id").set("id", 10));
        b.addPredicate(new Expr("b = :id").set("id", 20));
        Params main = new Params().set("id", null);
        PreparedSql p = b.prepare();
        assertEquals(2, p.getParameters().size());
        assertEquals(Parameter.Kind.NAMED,p.getParameters().get(0).getKind());
        assertEquals(Arrays.<Object>asList(null, null), b.values(main));
    }

    @Test public void positionalParametersUseGlobalIndexes() {
        DataSetSelectBuilder b = new DataSetSelectBuilder(
                "select id from t",
                SqlDialectFactory.POSTGRES
        );

        b.addPredicate(new Expr("a = ?").set(0, 10));
        b.addPredicate(new Expr("b = ?").set(1, 20));

        assertEquals(
                Arrays.<Object>asList(10, 20),
                b.values(new Params())
        );
    }

    @Test public void duplicatedPositionalParameterWithoutDatasetThrows() {
        DataSetSelectBuilder b = new DataSetSelectBuilder(
                "select id from t",
                SqlDialectFactory.POSTGRES
        );

        b.addPredicate(new Expr("a = ?").set(0, 10));
        b.addPredicate(new Expr("b = ?").set(0, 20));

        try {
            b.values(new Params());
            fail("Missing positional conflict");
        }
        catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains(
                    "Conflicting SQL parameter index 0"));
        }
    }

    @Test public void mainQuestionMarkGetsFinalTextualPosition() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select id from t where root = ?", SqlDialectFactory.POSTGRES);
        b.addPredicate(new Expr("a = ?").set(0, 10));
        PreparedSql p = b.prepare();
        assertEquals(2, p.getParameters().size());
        assertEquals(
                Arrays.<Object>asList(10, 55),
                b.values(new Params().set(1, 55))
        );
    }

    @Test public void datasetIndexedOverridesPredicateFallback() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select id from t", SqlDialectFactory.POSTGRES);
        b.addPredicate(new Expr("a = ?").set(0, 10));
        assertEquals(
                Collections.<Object>singletonList(null),
                b.values(new Params().set(0, null))
        );
    }

    @Test public void runtimeValuesAreReadAtExecutionWithoutRecompile() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select id from t", SqlDialectFactory.ORACLE);
        Expr x = new Expr("a = :name").set("name","x");
        b.addPredicate(x);
        PreparedSql first = b.prepare();
        assertEquals("x", b.values(new Params()).get(0));
        x.set("name","y");
        assertTrue(first == b.prepare());
        assertEquals("y", b.values(new Params()).get(0));
    }

    @Test public void questionMarkInsideStringIsBoundWithoutStealingPositionalSlot() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select id from t", SqlDialectFactory.POSTGRES);
        b.addPredicate(new Expr("txt = '?' and x = ? /* ? */").set(0,77));

        PreparedSql p = b.prepare();

        assertTrue(p.getSql(), p.getSql().contains("txt = ? and x = ? /* ? */"));
        assertEquals(2, p.getParameters().size());
        assertEquals(Parameter.Kind.LITERAL, p.getParameters().get(0).getKind());
        assertEquals("?", p.getParameters().get(0).getValue());
        assertEquals(Parameter.Kind.POSITIONAL, p.getParameters().get(1).getKind());
        assertEquals(Arrays.<Object>asList("?", 77), b.values(new Params()));
    }
    @Test public void changeOfPredicateInvalidatesPlan() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select id from t", SqlDialectFactory.POSTGRES);
        PreparedSql before=b.prepare();
        b.addPredicate("a = :x");
        PreparedSql after=b.prepare();
        assertFalse(before==after);
        assertTrue(after.getSql().contains("a = ?"));
    }

    @Test public void numberedParameterCanUseExpressionFallback() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select id from t", SqlDialectFactory.POSTGRES);
        b.addPredicate(new Expr("a = $2").set(1,7));
        PreparedSql p=b.prepare();
        assertEquals(Parameter.Kind.NUMBERED,p.getParameters().get(0).getKind());
        assertEquals(Collections.<Object>singletonList(7), b.values(new Params()));
    }


    @Test public void missingIndexedParameterReportsGlobalIndex() {
        DataSetSelectBuilder b = new DataSetSelectBuilder(
                "select id from t where a = ?",
                SqlDialectFactory.POSTGRES
        );

        try {
            b.values(new Params());
            fail("Expected missing indexed parameter");
        }
        catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains(
                    "Missing SQL parameter index 0"));
        }
    }

    @Test public void missingNamedParameterReportsName() {
        DataSetSelectBuilder b = new DataSetSelectBuilder(
                "select id from t where a = :id",
                SqlDialectFactory.POSTGRES
        );

        try {
            b.values(new Params());
            fail("Expected missing named parameter");
        }
        catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains(
                    "Missing SQL parameter :id"));
        }
    }

    @Test public void formerInternalPrefixIsAnOrdinaryNamedParameter() {
        String name = "__sparser_local_pos_0_0";
        DataSetSelectBuilder b = new DataSetSelectBuilder(
                "select id from t where x = :" + name, SqlDialectFactory.POSTGRES);
        PreparedSql prepared = b.prepare();

        assertEquals(Parameter.Kind.NAMED, prepared.getParameters().get(0).getKind());
        assertEquals(Collections.<Object>singletonList(42), b.values(new Params().set(name, 42)));
    }

    @Test public void repeatSameExpressionDoesNotConflictWithItself() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select id from t", SqlDialectFactory.POSTGRES);
        Expr one = new Expr("a = :id").set("id", 99);
        b.addPredicate(one).addPredicate(one);
        assertEquals(Arrays.<Object>asList(99, 99), b.values(new Params()));
    }

    @Test public void generatedLiteralsKeepTheirParameterType() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select id from t", SqlDialectFactory.POSTGRES);
        b.addPredicate(new Expr("a = ? and b = 42").set(0, 100));
        PreparedSql result = b.prepare();
        assertEquals(Parameter.Kind.POSITIONAL, result.getParameters().get(0).getKind());
        assertEquals(Parameter.Kind.LITERAL, result.getParameters().get(1).getKind());
        assertEquals(Arrays.<Object>asList(100, 42), b.values(new Params()));
    }

    @Test public void conflictOnNumberedParameterIsDetected() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select id from t", SqlDialectFactory.POSTGRES);
        b.addPredicate(new Expr("a = $1").set(0,11));
        b.addPredicate(new Expr("b = $1").set(0,12));
        try { b.values(new Params()); fail("Expected conflict"); }
        catch (IllegalStateException e) {assertTrue(e.getMessage().contains("Conflicting"));}
    }
    @Test public void numberedAndPositionalDuplicateThrows() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select id from t", SqlDialectFactory.POSTGRES);
        b.addPredicate(new Expr("a = ?").set(0, 11));
        b.addPredicate(new Expr("b = $1").set(0, 12));
        try { b.values(new Params()); fail("Expected mixed positional conflict"); }
        catch (IllegalStateException e) { assertTrue(e.getMessage().contains("Conflicting")); }
    }

    @Test public void datasetOverridesMixedPositionalConflictWithNull() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select id from t", SqlDialectFactory.POSTGRES);
        b.addPredicate(new Expr("a = ?").set(0, 11));
        b.addPredicate(new Expr("b = $1").set(0, 12));
        assertEquals(
                Arrays.<Object>asList(null, null),
                b.values(new Params().set(0, null))
        );
    }

    @Test public void orderByExpressionUsesGlobalPositionalIndex() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select id from t", SqlDialectFactory.POSTGRES);
        b.orderBy(new Expr("case when id = ? then 0 else 1 end").set(0, 99));
        PreparedSql prepared = b.prepare();
        assertEquals(1, prepared.getParameters().size());
        assertEquals(Parameter.Kind.POSITIONAL, prepared.getParameters().get(0).getKind());
        assertEquals(Collections.<Object>singletonList(99), b.values(new Params()));
    }

    @Test public void sameExpressionInstanceCanSupplyNamedFromOrderByAndWhere() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select id from t", SqlDialectFactory.POSTGRES);
        Expr e = new Expr("x = :id").set("id", 17);
        b.addPredicate(e);
        b.orderBy(new Expr("case when id = :id then 0 else 1 end"));
        // Второе expression не определяет параметр, первое обеспечивает fallback.
        assertEquals(Arrays.<Object>asList(17, 17), b.values(new Params()));
    }

    @Test public void malformedPredicateDoesNotCorruptCachedPreparedSql() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select id from t", SqlDialectFactory.ORACLE);
        PreparedSql initial = b.prepare();
        b.addPredicate("x = 1; delete from t");
        try { b.prepare(); fail("Expected invalid SQL fragment"); }
        catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains("semicolon")); }
        // Исправленный новый builder создаётся из актуального SQLDataSet snapshot.
        assertEquals("select id from t", initial.getSql());
    }

    @Test public void mixedSourcesFollowFinalSqlTextOrder() {
        DataSetSelectBuilder b = new DataSetSelectBuilder(
                "select id from t where root = ? and code = :code", SqlDialectFactory.POSTGRES);
        b.addPredicate(new Expr("a = ? and state = 'A'").set(0, 10));
        b.addPredicate(new Expr("b = ?").set(1, 20));
        b.orderBy(new Expr("id + ?").set(3, 30));
        PreparedSql plan = b.prepare();
        List<Object> resolved =
                b.values(new Params().set(2, 50).set("code", "X"));

        assertEquals(6, plan.getParameters().size());
        assertEquals(
                Arrays.<Object>asList(10, "A", 20, 50, "X", 30),
                resolved
        );
    }

    @Test public void changingSortingDropsOldBindings() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select id from t order by :old", SqlDialectFactory.POSTGRES);
        b.orderBy("id DESC");
        PreparedSql p = b.prepare();
        assertEquals(0, p.getParameters().size());
        assertTrue(p.getSql().contains("ORDER BY id DESC"));
        b.orderBy((String) null);
        assertEquals(Parameter.Kind.NAMED, b.prepare().getParameters().get(0).getKind());
    }

    @Test public void preparedSortingCanBeInsertedBeforeLimitAndReadsLiveValues() {
        DataSetSelectBuilder b = DataSetSelectBuilder.forDataSet(
                "select id from t where id >= :base limit ?", SqlDialectFactory.POSTGRES);
        Expr filter = new Expr("rank >= :arg").set("arg", 5);
        b.addPredicate(filter);
        DataSetSelectBuilder.PreparedQuery original = b.prepareQuery(null);

        Expr sort = new Expr("case when id = :arg then 1 else 2 end, ? DESC").set("arg", 8);
        b.orderBy(sort);
        DataSetSelectBuilder.PreparedQuery sorted = b.prepareQuery(original);
        PreparedSql full = b.prepare();

        assertEquals(full.getSql(), sorted.sql().getSql());
        assertSame(original.sql().getParameters().get(0), sorted.sql().getParameters().get(0));
        assertSame(original.sql().getParameters().get(2), sorted.sql().getParameters().get(4));
        assertEquals(b.jdbcValues(new Params().set("base", 10).set(0, 11).set(1, 12)),
                sorted.jdbcValues(new Params().set("base", 10).set(0, 11).set(1, 12)));
        filter.set("arg", 13);
        assertEquals(Arrays.asList(13, 10, 8, 11, 12),
                sorted.jdbcValues(new Params().set("base", 10).set(0, 11).set(1, 12)));
    }

    @Test public void sortDirectiveCanReparameterizeTheTail() {
        DataSetSelectBuilder b = DataSetSelectBuilder.forDataSet(
                "select id from t where id >= :base order by id limit 25", SqlDialectFactory.POSTGRES);
        DataSetSelectBuilder.PreparedQuery original = b.prepareQuery(null);
        assertEquals(2, original.sql().getParameters().size());

        b.orderBy("id DESC /* @parameterize:off */");
        PreparedSql sorted = b.prepareQuery(original).sql();
        assertEquals(b.prepare().getSql(), sorted.getSql());
        assertTrue(sorted.getSql(), sorted.getSql().contains("limit 25"));
        assertEquals(1, sorted.getParameters().size());

        b.orderBy("id ASC");
        PreparedSql ascending = b.prepareQuery(original).sql();
        assertSame(original.sql().getParameters().get(1), ascending.getParameters().get(1));
    }

    @Test public void markComesAfterOriginalSelectItems() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select x, y from t order by 1", SqlDialectFactory.ORACLE);
        b.mark("0");
        String sql = b.buildSql().toLowerCase(Locale.ROOT);
        assertTrue(sql.indexOf("x, y") < sql.indexOf("as mark"));
        assertTrue(sql.indexOf("as mark") < sql.indexOf("from t"));
        assertTrue(sql.contains("order by 1"));
    }

    @Test public void queryAliasWrapsSourceAndPredicatesUseOuterAlias() {
        DataSetSelectBuilder b =
                new DataSetSelectBuilder("select id, name from client", SqlDialectFactory.POSTGRES);
        b.queryAlias("q");
        b.addPredicate("q.id = :id");

        PreparedSql sql = b.prepare();

        assertTrue(sql.getSql().contains("SELECT q.* FROM ("));
        assertTrue(sql.getSql().contains(") q"));
        assertTrue(sql.getSql().contains("q.id = ?"));
    }

    @Test public void dataSetWrapsLegacyMarkedReportSelect() {
        String source = "select repid, to_char(to_date(SUBSTR(to_char(repid),4),'DDMMYY'),'DD.MM.YY') crep, "
                + "to_date(SUBSTR(to_char(repid),4),'DDMMYY') drep from "
                + "(Select distinct to_number_n(concat('102',TO_CHAR(c.Df102Store,'ddmmyy'))) repid "
                + "from F102_OBT_S_STORE c ) as vers  order by 3 desc";
        DataSetSelectBuilder b = DataSetSelectBuilder.forDataSet("~" + source + "~", SqlDialectFactory.POSTGRES);

        PreparedSql sql = b.prepare();

        assertEquals("SELECT qrslt.* FROM (\n" + source + "\n) qrslt", sql.getSql());
        assertTrue(sql.getParameters().isEmpty());
    }

    @Test public void dataSetAliasesTableAtEndOfLegacyMarkedSelect() {
        DataSetSelectBuilder b = DataSetSelectBuilder.forDataSet("~select id from t~", SqlDialectFactory.POSTGRES);
        b.queryAlias("q");

        assertEquals("select id from t q", b.prepare().getSql());
    }

    @Test public void compoundSourceUsesOuterFilterAndSort() {
        String source = "select name, id from a where kind = :kind"
                + " union all select name, -id from b where kind = :extra;";
        DataSetSelectBuilder b = new DataSetSelectBuilder(source, SqlDialectFactory.POSTGRES);
        assertEquals(source, b.buildSql());

        b.addPredicate("id <> :hidden");
        b.orderBy("lower(name), id DESC");
        String sql = b.prepare().getSql();

        assertTrue(sql, sql.startsWith("SELECT qrslt.* FROM ("));
        assertTrue(sql, sql.indexOf(") qrslt") < sql.indexOf("id <> ?"));
        assertTrue(sql, sql.indexOf("id <> ?") < sql.indexOf("ORDER BY lower(name), id DESC"));
        assertFalse(sql, sql.contains(";"));
        assertEquals(Arrays.asList(1, 2, 3), b.values(new Params()
                .set("kind", 1).set("extra", 2).set("hidden", 3)));
    }

    @Test public void compoundFilterKeepsSourceOrderingOnOuterSelect() {
        DataSetSelectBuilder b = new DataSetSelectBuilder(
                "select id from a union all select id from b order by id DESC", SqlDialectFactory.ORACLE);
        b.addPredicate("id <> :hidden");

        String sql = b.buildSql();

        assertTrue(sql, sql.indexOf(") qrslt") < sql.indexOf("WHERE"));
        assertTrue(sql, sql.indexOf("WHERE") < sql.indexOf("order by id DESC"));
        assertEquals(sql.indexOf("order by id DESC"), sql.lastIndexOf("order by id DESC"));
    }

    @Test public void compoundSortPreservesOrderingUsedBySourceLimit() {
        DataSetSelectBuilder b = new DataSetSelectBuilder(
                "select id from a union all select id from b order by id limit 2", SqlDialectFactory.POSTGRES);
        b.orderBy("id DESC");

        String sql = b.buildSql();

        assertTrue(sql, sql.indexOf("order by id limit 2") < sql.indexOf(") qrslt"));
        assertTrue(sql, sql.indexOf(") qrslt") < sql.indexOf("ORDER BY id DESC"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void queryAliasMustBeSingleIdentifier() {
        new DataSetSelectBuilder("select id from client", SqlDialectFactory.POSTGRES)
                .queryAlias("q where 1=1");
    }

    @Test public void rejectedAliasKeepsPreviousSqlAfterPlanRebuild() {
        DataSetSelectBuilder b = new DataSetSelectBuilder("select id from client", SqlDialectFactory.POSTGRES)
                .queryAlias("q");
        String originalSql = b.buildSql();
        PreparedSql originalPlan = b.prepare();

        assertThrows(IllegalArgumentException.class, () -> b.queryAlias("q where 1=1"));

        assertEquals(originalSql, b.buildSql());
        assertSame(originalPlan, b.prepare());

        PreparedSql rebuilt = b.addPredicate("q.id = :id").prepare();
        assertNotSame(originalPlan, rebuilt);
        assertTrue(rebuilt.getSql().contains("SELECT q.* FROM ("));
        assertTrue(rebuilt.getSql().contains("q.id = ?"));
        assertEquals("id", rebuilt.getParameters().get(0).getName());
    }

    @Test public void optimizerHintIsInsertedAfterTopLevelSelect() {
        DataSetSelectBuilder b =
                new DataSetSelectBuilder("select id from client", SqlDialectFactory.ORACLE);
        b.optimizerHint("+ index(client idx_client)");

        String sql = b.buildSql();

        assertTrue(sql, sql.contains(
                "select /*+ index(client idx_client)*/  id from client"));
    }

    @Test public void optimizerHintTargetsOuterSelectWhenAliasWrapsSource() {
        DataSetSelectBuilder b =
                new DataSetSelectBuilder("select id from client", SqlDialectFactory.POSTGRES);
        b.queryAlias("q");
        b.optimizerHint("+ test_hint");

        String sql = b.buildSql();

        assertTrue(sql, sql.startsWith("SELECT /*+ test_hint*/  q.* FROM ("));
        assertTrue(sql, sql.contains("select id from client"));
    }

    @Test public void optimizerHintSkipsSelectInsideCte() {
        DataSetSelectBuilder b = new DataSetSelectBuilder(
                "with x as (select id from client) select id from x",
                SqlDialectFactory.POSTGRES);
        b.optimizerHint("+ outer_hint");

        String sql = b.buildSql();

        assertTrue(sql, sql.contains(
                "with x as (select id from client) select /*+ outer_hint*/  id from x"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void optimizerHintRejectsCommentTerminator() {
        new DataSetSelectBuilder("select id from client", SqlDialectFactory.POSTGRES)
                .optimizerHint("+ bad */ delete");
    }


    @Test public void rowLimitIsAppliedAndParameterized() {
        DataSetSelectBuilder b = new DataSetSelectBuilder(
                "select id from client order by id",
                SqlDialectFactory.POSTGRES);

        PreparedSql p = b.rowLimit(10).prepare();

        assertTrue(p.getSql(), p.getSql().contains("LIMIT ?"));
        assertEquals(1, p.getParameters().size());
        assertEquals(
                Parameter.Kind.LITERAL,
                p.getParameters().get(0).getKind()
        );
        assertEquals(
                10,
                p.getParameters().get(0).getValue()
        );
    }

    @Test(expected = IllegalArgumentException.class)
    public void rowLimitRejectsNegativeValue() {
        new DataSetSelectBuilder(
                "select id from client",
                SqlDialectFactory.POSTGRES
        ).rowLimit(-1);
    }

    @Test public void ordinaryStringLiteralWithPunctuationIsBound() {
        DataSetSelectBuilder b = new DataSetSelectBuilder(
                "select id from t where code = 'A-1/2'",
                SqlDialectFactory.POSTGRES);

        PreparedSql p = b.prepare();

        assertEquals("select id from t where code = ?", p.getSql());
        assertEquals(1, p.getParameters().size());
        assertEquals(Parameter.Kind.LITERAL, p.getParameters().get(0).getKind());
        assertEquals("A-1/2", p.getParameters().get(0).getValue());
    }

    @Test public void escapedQuoteInStringLiteralIsDecodedForBinding() {
        DataSetSelectBuilder b = new DataSetSelectBuilder(
                "select id from t where name = 'O''Brien'",
                SqlDialectFactory.ORACLE);

        PreparedSql p = b.prepare();

        assertEquals("select id from t where name = ?", p.getSql());
        assertEquals("O'Brien", p.getParameters().get(0).getValue());
    }

    @Test(expected = IllegalArgumentException.class)
    public void unsupportedTypedStringLiteralIsRejected() {
        new DataSetSelectBuilder(
                "select id from t where d = TIMESTAMP '2026-10-26 00:00:00'",
                SqlDialectFactory.ORACLE)
                .prepare();
    }


    @Test public void composedSourceOffsetsOnlyPrimaryQuestionMarks() {
        DataSetSelectBuilder b = new DataSetSelectBuilder(
                "select id from t",
                SqlDialectFactory.POSTGRES
        );

        b.addPredicate(new Expr("a = ?").set(0, 7));

        assertEquals(
                Collections.<Object>singletonList(7),
                b.values(new Params().set(0, 100), 1)
        );

        assertEquals(
                Collections.<Object>singletonList(200),
                b.values(
                        new Params()
                                .set(0, 100)
                                .set(1, 200),
                        1
                )
        );
    }

    @Test public void composedSourceDoesNotOffsetNumberedParameters() {
        DataSetSelectBuilder b = new DataSetSelectBuilder(
                "select id from t",
                SqlDialectFactory.POSTGRES
        );

        b.addPredicate(new Expr("a = $1").set(0, 7));

        assertEquals(
                Collections.<Object>singletonList(100),
                b.values(new Params().set(0, 100), 1)
        );
    }

}
