package ru.inversion.dataset.parser.select;

import org.junit.Test;
import ru.inversion.dataset.parser.jdbc.Parameter;
import ru.inversion.dataset.parser.jdbc.PreparedSql;
import ru.inversion.dataset.parser.lexer.OracleSqlScanner;
import ru.inversion.dataset.parser.lexer.PostgresSqlScanner;
import ru.inversion.dataset.parser.lexer.SqlScanner;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

public class SqlSelectPrepareTest {
    private static SqlSelect pg(String sql) { return new SqlSelect(sql, new PostgresSqlScanner()); }
    private static SqlSelect ora(String sql) { return new SqlSelect(sql, new OracleSqlScanner()); }

    private static void assertParameterKinds(PreparedSql sql, Parameter.Kind... expected) {
        assertEquals("parameters size", expected.length, sql.getParameters().size());
        for (int i = 0; i < expected.length; i++) {
            assertEquals("Parameter at JDBC " + (i+1), expected[i], sql.getParameters().get(i).getKind());
        }
    }

    private static void assertRejected(Runnable action) {
        try {
            action.run();
            fail("Expected unsupported SQL syntax");
        }
        catch (IllegalArgumentException expected) {
            // supported contract: unsupported syntax may fail during scan or prepare
        }
    }

    @Test public void parameterizerRejectsClosingParenthesisBeforeOpeningOne() {
        String sql = "select ) (";
        PostgresSqlScanner scanner = new PostgresSqlScanner();

        assertRejected(() -> SqlParameterizer.prepare(
                sql,
                scanner.scan(sql),
                false
        ));
    }

    @Test public void mixedParameterSourcesAndRepeatedNames() {
        PreparedSql p = pg("select * from t where a=? and b=:userId and c=$2 and d='OPEN' and e=:userId and f=15 and g=?").prepare();
        assertEquals("select * from t where a=? and b=? and c=? and d=? and e=? and f=? and g=?", p.getSql());
        assertParameterKinds(p, Parameter.Kind.POSITIONAL, Parameter.Kind.NAMED,
                Parameter.Kind.NUMBERED, Parameter.Kind.LITERAL, Parameter.Kind.NAMED,
                Parameter.Kind.LITERAL, Parameter.Kind.POSITIONAL);
        assertEquals("userId", p.getParameters().get(1).getName());
        assertEquals(2, p.getParameters().get(2).getNumber());
        assertEquals("OPEN", p.getParameters().get(3).getValue());
        assertEquals("userId", p.getParameters().get(4).getName());
        assertEquals(15, p.getParameters().get(5).getValue());
    }

    @Test public void plainLatinCyrillicAndEmptyStringsAreParameterized() {
        PreparedSql p = pg("select id from t where a='Hello World' and b='Привет мир' and c=''").prepare();
        assertParameterKinds(p, Parameter.Kind.LITERAL, Parameter.Kind.LITERAL, Parameter.Kind.LITERAL);
        assertEquals("Hello World", p.getParameters().get(0).getValue());
        assertEquals("Привет мир", p.getParameters().get(1).getValue());
        assertEquals("", p.getParameters().get(2).getValue());
    }

    @Test public void predicatesAreBeforeSourceWhereAndAreInPhysicalBindingOrder() {
        SqlSelect select = pg("select id from t where (a=? or b=:b) and c=10");
        select.setPredicates(Arrays.asList("tenant=?", "flag='Y'"));
        PreparedSql p = select.prepare();
        assertParameterKinds(p, Parameter.Kind.POSITIONAL, Parameter.Kind.LITERAL,
                Parameter.Kind.POSITIONAL, Parameter.Kind.NAMED, Parameter.Kind.LITERAL);
        assertEquals("Y", p.getParameters().get(1).getValue());
        assertEquals("b", p.getParameters().get(3).getName());
        assertEquals(10, p.getParameters().get(4).getValue());
        assertTrue(p.getSql().contains("(a=? or b=?)"));
    }

    @Test public void replacesOrderAndRemovesOldOrderParameter() {
        SqlSelect select = pg("select id from t where id=:id ORDER BY case when id=:old then 0 else 1 end limit 30");
        select.setOrderBy("case when id=:new then 2 else 3 end");
        PreparedSql p = select.prepare();
        assertFalse(p.getSql(), p.getSql().contains(":old"));
        assertTrue(p.getSql(), p.getSql().contains("case when id=? then 2 else 3 end"));
        assertTrue(p.getSql(), p.getSql().contains("limit ?"));
        assertParameterKinds(p, Parameter.Kind.NAMED, Parameter.Kind.NAMED, Parameter.Kind.LITERAL);
        assertEquals("id", p.getParameters().get(0).getName());
        assertEquals("new", p.getParameters().get(1).getName());
        assertEquals(30, p.getParameters().get(2).getValue());
    }

    @Test public void castParameterizesValuesButKeepsTypeModifiers() {
        PreparedSql p = ora(
                "select cast(:x as number(10,2)), "
                + "cast(case when a=:a then 'YES' else 'NO' end as varchar2(100)) "
                + "from t where id=9").prepare();

        assertTrue(p.getSql(), p.getSql().contains("number(10,2)"));
        assertTrue(p.getSql(), p.getSql().contains("then ? else ?"));
        assertTrue(p.getSql(), p.getSql().contains("varchar2(100)"));
        assertTrue(p.getSql(), p.getSql().contains("where id=?"));

        assertParameterKinds(p,
                Parameter.Kind.NAMED,
                Parameter.Kind.NAMED,
                Parameter.Kind.LITERAL,
                Parameter.Kind.LITERAL,
                Parameter.Kind.LITERAL);

        assertEquals("YES", p.getParameters().get(2).getValue());
        assertEquals("NO", p.getParameters().get(3).getValue());
        assertEquals(9, p.getParameters().get(4).getValue());
    }
    @Test public void postgresCastValuesAreBoundButLengthsRemainTypeSyntax() {
        PreparedSql p = pg(
                "select cast(42 as numeric(10,2)), "
                + "cast('Hello' as varchar(32)), "
                + "cast('101' as bit varying(16)), "
                + "x::numeric(12,5) from t where id=7").prepare();

        assertTrue(p.getSql(), p.getSql().contains("cast(? as numeric(10,2))"));
        assertTrue(p.getSql(), p.getSql().contains("cast(? as varchar(32))"));
        assertTrue(p.getSql(), p.getSql().contains("cast(? as bit varying(16))"));
        assertTrue(p.getSql(), p.getSql().contains("x::numeric(12,5)"));
        assertTrue(p.getSql(), p.getSql().contains("where id=?"));

        assertParameterKinds(p,
                Parameter.Kind.LITERAL,
                Parameter.Kind.LITERAL,
                Parameter.Kind.LITERAL,
                Parameter.Kind.LITERAL);

        assertEquals(42, p.getParameters().get(0).getValue());
        assertEquals("Hello", p.getParameters().get(1).getValue());
        assertEquals("101", p.getParameters().get(2).getValue());
        assertEquals(7, p.getParameters().get(3).getValue());
    }

    @Test public void nestedOrderScopeDoesNotSwallowOuterWhereAndLimit() {
        PreparedSql p = pg("select id from (select id from t order by 1 limit 5) x where id=10 order by 1 limit 20").prepare();
        assertTrue(p.getSql(), p.getSql().contains("order by 1 limit ?"));
        assertTrue(p.getSql(), p.getSql().contains("where id=? order by 1 limit ?"));
        assertParameterKinds(p, Parameter.Kind.LITERAL, Parameter.Kind.LITERAL, Parameter.Kind.LITERAL);
        assertEquals(5, p.getParameters().get(0).getValue());
        assertEquals(10, p.getParameters().get(1).getValue());
        assertEquals(20, p.getParameters().get(2).getValue());
    }


    @Test public void windowOrderScopeEndsAtClosingParenthesis() {
        PreparedSql p = pg(
                "select row_number() over (order by 1) rn from t where id=10"
        ).prepare();

        assertTrue(p.getSql(), p.getSql().contains("order by 1"));
        assertTrue(p.getSql(), p.getSql().contains("where id=?"));
        assertParameterKinds(p, Parameter.Kind.LITERAL);
        assertEquals(10, p.getParameters().get(0).getValue());
    }

    @Test public void ordinaryFunctionArgumentsAreValues() {
        PreparedSql p = pg(
                "select year(2025), custom_fn(10) from t where id=7"
        ).prepare();

        assertTrue(p.getSql(), p.getSql().contains("year(?)"));
        assertTrue(p.getSql(), p.getSql().contains("custom_fn(?)"));
        assertTrue(p.getSql(), p.getSql().contains("where id=?"));
        assertParameterKinds(
                p,
                Parameter.Kind.LITERAL,
                Parameter.Kind.LITERAL,
                Parameter.Kind.LITERAL
        );
    }

    @Test public void numericLiteralTypesFollowIntegerAndLongRanges() {
        PreparedSql p = pg(
                "select 17, 2, 2147483647, 2147483648, 9223372036854775807, "
                        + "9223372036854775808, -9223372036854775808, 1.25, 2e+3"
        ).prepare();

        assertEquals("select ?, ?, ?, ?, ?, 9223372036854775808, -9223372036854775808, ?, ?", p.getSql());
        assertEquals(Arrays.asList(17, 2, Integer.MAX_VALUE, 2147483648L, Long.MAX_VALUE,
                        new BigDecimal("1.25"), new BigDecimal("2e+3")),
                p.getParameters().stream().map(Parameter::getValue).collect(Collectors.toList()));
    }

    @Test public void currentTimestampPrecisionIsRejected() {
        assertRejected(() -> pg(
                "select current_timestamp(3) from t"
        ).prepare());
    }

    @Test public void allFragmentsParticipateInSharedProtectionState() {
        SqlSelect select = pg("select id from t where /* @parameterize:off */ x = 10");
        select.setPredicates(Collections.singletonList("z=20"));
        select.setOrderBy("id + 30");
        PreparedSql p = select.prepare();
        // Runtime predicate is located BEFORE source WHERE (and therefore BEFORE its OFF).
        assertEquals(20, p.getParameters().get(0).getValue());
        assertTrue(p.getSql().contains("x = 10"));
        assertTrue(p.getSql().contains("ORDER BY id + 30"));
        assertEquals(1, p.getParameters().size());
    }

    @Test public void directiveOnInInsertedOrderRestoresLiteralParameterizationForTail() {
        SqlSelect select = pg("select id from t where /* @parameterize:off */ x=7 order by 1 limit 25");
        select.setOrderBy("1 /* @parameterize:on */");
        PreparedSql p = select.prepare();
        assertTrue(p.getSql().contains("x=7"));
        assertTrue(p.getSql().contains("ORDER BY 1"));
        assertTrue(p.getSql().contains("limit ?"));
        assertParameterKinds(p, Parameter.Kind.LITERAL);
        assertEquals(25, p.getParameters().get(0).getValue());
    }

    @Test public void hintsCommentsAndQuotedIdentifiersAreUntouched() {
        String sql = "select /*+ INDEX(t t_idx_10) */ \"col:1?\" from t -- ? 123\nwhere x='Y' /* ? :wrong 'BAD' */";
        PreparedSql p = ora(sql).prepare();
        assertTrue(p.getSql(), p.getSql().contains("/*+ INDEX(t t_idx_10) */"));
        assertTrue(p.getSql(), p.getSql().contains("\"col:1?\""));
        assertTrue(p.getSql(), p.getSql().contains("-- ? 123"));
        assertTrue(p.getSql(), p.getSql().contains("/* ? :wrong 'BAD' */"));
        assertParameterKinds(p, Parameter.Kind.LITERAL);
        assertEquals("Y", p.getParameters().get(0).getValue());
    }

    @Test public void unsupportedTypedStringLiteralsAreRejected() {
        assertRejected(() -> pg(
                "select id from t where tm > time '12:00'").prepare());
        assertRejected(() -> pg(
                "select id from t where ts > timestamp '2026-01-01 12:00:00'").prepare());
        assertRejected(() -> pg(
                "select id from t where a > interval '1' day").prepare());
    }

    @Test public void plainStringWithBackslashIsBound() {
        PreparedSql p = pg("select x from t where a='A\\B'").prepare();

        assertEquals("select x from t where a=?", p.getSql());
        assertParameterKinds(p, Parameter.Kind.LITERAL);
        assertEquals("A\\B", p.getParameters().get(0).getValue());
    }
    @Test public void postgresRegexOperatorIsNotLegacyMarker() {
        PreparedSql p = pg("select id from t where name ~ :pattern and code ~ :codePattern and id = 12").prepare();
        assertTrue(p.getSql(), p.getSql().contains("name ~ ?"));
        assertTrue(p.getSql(), p.getSql().contains("code ~ ?"));
        assertParameterKinds(p, Parameter.Kind.NAMED, Parameter.Kind.NAMED, Parameter.Kind.LITERAL);
    }

    @Test public void postgresLegacyEqualsTildeCoexistsWithRegexOperators() {
        PreparedSql p = pg("select id from t where code=~coalesce(:code,'A')~ AND status=~'B'~"
                + " AND (name~:pattern OR name~*:pattern OR name!~:pattern OR name!~*:pattern)").prepare();

        assertEquals("select id from t where code=coalesce(?,'A') AND status='B'"
                + " AND (name~? OR name~*? OR name!~? OR name!~*?)", p.getSql());
        assertParameterKinds(p, Parameter.Kind.NAMED, Parameter.Kind.NAMED, Parameter.Kind.NAMED,
                Parameter.Kind.NAMED, Parameter.Kind.NAMED);
    }

    @Test public void postgresUnpairedLegacyEqualsTildeIsRejected() {
        assertRejected(() -> pg("select id from t where code=~'A'").prepare());
    }

    @Test public void postgresLegacyMarkerAroundJdbcParameterAfterComparisonIsRemoved() {
        PreparedSql p = pg(
                "select * from (select 1 v) x where v > ~?~"
        ).prepare();

        assertEquals(
                "select * from (select ? v) x where v > ?",
                p.getSql()
        );
        assertParameterKinds(
                p,
                Parameter.Kind.LITERAL,
                Parameter.Kind.POSITIONAL
        );
        assertEquals(
                1,
                p.getParameters().get(0).getValue()
        );
    }


    @Test public void postgresUnpairedLegacyConcatOperatorIsPreserved() {
        PreparedSql p = pg(
                "select a ~|| b from t where id=10"
        ).prepare();

        assertTrue(p.getSql(), p.getSql().contains("a ~|| b"));
        assertTrue(p.getSql(), p.getSql().contains("where id=?"));
        assertParameterKinds(p, Parameter.Kind.LITERAL);
    }

    @Test public void postgresLegacyConcatMarkersProtectInnerLiterals() {
        PreparedSql p = pg(
                "select ~||'A'||~ from t where id=10"
        ).prepare();

        assertEquals(
                "select ||'A'|| from t where id=?",
                p.getSql()
        );
        assertParameterKinds(p, Parameter.Kind.LITERAL);
        assertEquals(
                10,
                p.getParameters().get(0).getValue()
        );
    }

    @Test public void oracleUnpairedLegacyMarkerIsRejected() {
        assertRejected(() -> ora(
                "select ~replace(code, 'a', 'b') from t"
        ).prepare());
    }

    @Test public void postgresLegacyWhereAfterFromAliasRemovesPairedMarkers() {
        String source =
                "SELECT cmnamenu CMNBMNA, cMnaName CMNBNAME FROM xmna "
                + "~WHERE ( desk_Dsbl is null or desk_Dsbl <> ?) "
                + "AND ( xMNA.secured = ?~ OR exists ( "
                + "select NULL from MNQ, MNB WHERE mnb.CMNBMNA = xMNA.CMNAMENU "
                + "AND MNQ.iMNQmnb=MNB.iMNBid AND MNQ.iMNQusr=Access_1.Get_Cur_User_Id() "
                + ") ) ORDER BY cMnbName";

        PreparedSql prepared = pg(source).prepare();

        assertEquals(source.replace("~", ""), prepared.getSql());
        assertParameterKinds(prepared,
                Parameter.Kind.POSITIONAL,
                Parameter.Kind.POSITIONAL);
    }

    @Test public void legacyTildeProtectsExpressionAndIsRemoved() {
        SqlSelect select = ora("select id from t order by 1 limit 100");
        select.setOrderBy("~replace(code, 'a', 'b')~");
        PreparedSql p = select.prepare();
        assertTrue(p.getSql(), p.getSql().contains("ORDER BY replace(code, 'a', 'b')"));
        assertFalse(p.getSql(), p.getSql().contains("~"));
        assertParameterKinds(p, Parameter.Kind.LITERAL);
        assertEquals(100, p.getParameters().get(0).getValue());
    }

    @Test public void legacyTildeProtectsWholeSelectDuringStructuralEdits() {
        String source = "/* начало */ ~with q as (select 'A' code from t) "
                + "select code from q where id = :id order by code desc~; -- конец";
        for (SqlSelect select : Arrays.asList(pg(source), ora(source))) {
            select.setOrderBy("case when code = 'B' then 1 else 2 end");
            select.setAfterOrderBy("FOR UPDATE");

            PreparedSql sql = select.prepare();

            assertEquals("/* начало */ with q as (select 'A' code from t) "
                    + "select code from q where id = ? ORDER BY case when code = 'B' then 1 else 2 end\n"
                    + "\nFOR UPDATE\n; -- конец", sql.getSql());
            assertParameterKinds(sql, Parameter.Kind.NAMED);
            assertEquals("id", sql.getParameters().get(0).getName());
        }
    }

    @Test public void legacyTildeStillRequiresOneSelectAndBothMarkers() {
        assertRejected(() -> pg("~select id from t").prepare());
        assertRejected(() -> pg("~select 1; select 2~").prepare());
        assertRejected(() -> pg("~update t set id = 1~").prepare());
    }

    @Test public void legacyWhereMarkerIsPredicateInsertionPoint() {
        SqlSelect select = pg(
                "select * from t where (TRUE <w>) order by id"
        );
        select.setPredicates(Collections.singletonList("code != :code"));

        PreparedSql p = select.prepare();

        assertFalse(p.getSql(), p.getSql().contains("<w>"));
        assertTrue(p.getSql(), p.getSql().contains(
                "where (TRUE  AND (code != ?"
        ));
        assertParameterKinds(p, Parameter.Kind.NAMED);
        assertEquals("code", p.getParameters().get(0).getName());
    }

    @Test public void legacyWhereMarkerIsRemovedWithoutPredicates() {
        PreparedSql p = pg(
                "select * from t where (TRUE <w>)"
        ).prepare();

        assertFalse(p.getSql(), p.getSql().contains("<w>"));
        assertTrue(p.getSql(), p.getSql().contains("where (TRUE )"));
        assertTrue(p.getParameters().isEmpty());
    }

    @Test public void cacheIsReusedAndAllMutationsInvalidate() {
        SqlSelect select = pg("select id from t where x=:x and a=10");
        PreparedSql first = select.prepare();
        assertSame(first, select.prepare());
        assertEquals(first.getSql(), select.prepare().getSql());
        select.setPredicates(Collections.singletonList("z=20"));
        PreparedSql second = select.prepare();
        assertNotEquals(first.getSql(), second.getSql());
        assertSame(second, select.prepare());
        select.setMark("1", "marked");
        PreparedSql third = select.prepare();
        assertNotEquals(second.getSql(), third.getSql());
        select.setOrderBy("id DESC");
        assertNotEquals(third.getSql(), select.prepare().getSql());
    }

    @Test public void sourceIsNotModifiedAndBuildSqlIsNotAutoParameterized() {
        SqlSelect select = pg("select id from t where id=:id and x=1");
        assertEquals("select id from t where id=:id and x=1", select.buildSql());
        PreparedSql p = select.prepare();
        assertEquals("select id from t where id=? and x=?", p.getSql());
        assertEquals("select id from t where id=:id and x=1", select.buildSql());
    }


    @Test public void generatedPostgresRowLimitIsParameterized() {
        SqlSelect select = pg("select id from t order by id");
        select.setRowLimit(10);

        PreparedSql p = select.prepare();

        assertTrue(p.getSql(), p.getSql().contains("LIMIT ?"));
        assertParameterKinds(p, Parameter.Kind.LITERAL);
        assertEquals(
                10,
                p.getParameters().get(0).getValue()
        );
    }

    @Test public void generatedOracleRowLimitIsParameterized() {
        SqlSelect select = ora("select id from t order by id");
        select.setRowLimit(10);

        PreparedSql p = select.prepare();

        assertTrue(p.getSql(), p.getSql().contains(
                "FETCH FIRST ? ROWS ONLY"));
        assertParameterKinds(p, Parameter.Kind.LITERAL);
        assertEquals(
                10,
                p.getParameters().get(0).getValue()
        );
    }


    @Test public void unsupportedPrefixedStringFormsAreRejected() {
        assertRejected(() -> pg("select E'abc'").prepare());
        assertRejected(() -> pg("select U&'abc'").prepare());
        assertRejected(() -> pg("select $abc$").prepare());
        assertRejected(() -> ora("select q'[abc]' from dual").prepare());
        assertRejected(() -> ora("select N'abc' from dual").prepare());
    }

    @Test public void unsupportedNumericFormsAreRejected() {
        assertRejected(() -> pg("select 1_000").prepare());
        assertRejected(() -> pg("select 0xFF").prepare());
        assertRejected(() -> pg("select 0b1010").prepare());
        assertRejected(() -> pg("select 0o755").prepare());
        assertRejected(() -> ora("select 1f from dual").prepare());
        assertRejected(() -> ora("select 1d from dual").prepare());
    }

    @Test public void orderByNumberedParameterSurvivesProtection() {
        PreparedSql p = pg("select id from t where a=$1 order by case when b=:b then 0 else 1 end, $2 limit 10").prepare();
        assertTrue(p.getSql().contains("order by case when b=? then 0 else 1 end, ? limit ?"));
        assertParameterKinds(p, Parameter.Kind.NUMBERED, Parameter.Kind.NAMED,
                Parameter.Kind.NUMBERED, Parameter.Kind.LITERAL);
    }

    @Test public void sqlWithNoStructuralModificationsCanContainUnion() {
        PreparedSql p = pg("select x from a where id=1 union all select x from b where id=2").prepare();
        assertEquals("select x from a where id=? union all select x from b where id=?", p.getSql());
        assertParameterKinds(p, Parameter.Kind.LITERAL, Parameter.Kind.LITERAL);
    }

    @Test public void markParametersAreBeforeOriginalFromWhereParameters() {
        SqlSelect select = pg("select a from t where a=? and b=:b");
        select.setMark("case when :markFlag = 1 then 'X' else 'Y' end", "marked");
        PreparedSql p = select.prepare();
        assertParameterKinds(p, Parameter.Kind.NAMED, Parameter.Kind.LITERAL, Parameter.Kind.LITERAL,
                Parameter.Kind.LITERAL, Parameter.Kind.POSITIONAL, Parameter.Kind.NAMED);
        assertEquals("markFlag", p.getParameters().get(0).getName());
        assertEquals("b", p.getParameters().get(5).getName());
    }

    @Test public void explicitParametersSurviveOffAndCastAndOrder() {
        PreparedSql p = pg("select cast(:x as numeric(10,2)) from t where /* @parameterize:off */ a=? and b=$3 order by case when x=:k then 1 else 0 end limit 5").prepare();
        assertParameterKinds(p, Parameter.Kind.NAMED, Parameter.Kind.POSITIONAL,
                Parameter.Kind.NUMBERED, Parameter.Kind.NAMED);
        assertTrue(p.getSql().contains("numeric(10,2)"));
        assertTrue(p.getSql().contains("then 1 else 0"));
        assertTrue(p.getSql().contains("limit 5"));
    }

    @Test public void pgJdbcOperatorEscapeIsPreserved() {
        PreparedSql p = pg("select data from t where data ?? 'key' and id = :id").prepare();
        assertTrue(p.getSql().contains("data ?? ?"));
        assertParameterKinds(p, Parameter.Kind.LITERAL, Parameter.Kind.NAMED);
    }

    @Test public void postgresCastTypeModifiersAreNeverParameterized() {
        PreparedSql p = pg("select x::numeric(10, 2), y::pg_catalog.numeric(12,5), :v::varchar(32) from t where id=7").prepare();
        assertTrue(p.getSql().contains("::numeric(10, 2)"));
        assertTrue(p.getSql().contains("::pg_catalog.numeric(12,5)"));
        assertTrue(p.getSql().contains("?::varchar(32)"));
        assertParameterKinds(p, Parameter.Kind.NAMED, Parameter.Kind.LITERAL);
        assertEquals(7, p.getParameters().get(1).getValue());
    }

    @Test public void precisionTypedStringIsRejected() {
        assertRejected(() -> pg(
                "select x from t where ts > timestamp(3) '2026-01-01 12:00:00'")
                .prepare());
    }

    @Test public void dateLiteralOutsideOrderByStaysInSql() {
        String source = "select id from t where dt < DATE '2013-12-14' and flag='A' and id=:id";
        for (SqlSelect select : Arrays.asList(ora(source), pg(source))) {
            PreparedSql p = select.prepare();
            assertEquals("select id from t where dt < DATE '2013-12-14' and flag=? and id=?", p.getSql());
            assertParameterKinds(p, Parameter.Kind.LITERAL, Parameter.Kind.NAMED);
            assertEquals("A", p.getParameters().get(0).getValue());
            assertEquals("id", p.getParameters().get(1).getName());
        }
    }

}
