package ru.inversion.dataset;

import org.junit.Test;
import ru.inversion.db.dialect.SqlDialectFactory;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.*;

public class SQLExpressionCompletedSqlTest {

    @Test
    public void postgresNamedAndPositionalParametersRespectQuotedText() {
        SQLExpression expression = new SQLExpression(
                "name = :name and code = ? and text = '?' /* :ignored ? */");
        expression.setParameter("name", "O'Brien");
        expression.setParameter(0, 42);

        assertEquals(
                "name =  'O''Brien'  and code = 42 and text = '?' /* :ignored ? */",
                expression.getCompletedSQL(SqlDialectFactory.POSTGRES));
    }

    @Test
    public void namedBindingsIgnoreCaseInBothSqlRenderers() {
        SQLExpression expression = new SQLExpression("a = :ID and b = :id");
        expression.setParameters(Collections.<String, Object>singletonMap("Id", 42));

        assertTrue(expression.hasParameter("iD"));
        assertEquals(42, expression.getParameter("ID"));
        assertEquals("a = 42 and b = 42", expression.getCompletedSQL());
        assertEquals("a = 42 and b = 42", expression.getCompletedSQL(SqlDialectFactory.POSTGRES));
        assertEquals("a = 42 and b = 42", expression.getCompletedSQL(SqlDialectFactory.ORACLE));

        expression.setParameter("id", null);
        assertTrue(expression.hasParameter("ID"));
        assertNull(expression.getParameterOrDefault("ID", 42));
        assertEquals(42, expression.getParameterOrDefault("missing", 42));
    }

    @Test
    public void indexedValuesKeepTheirOrderAndRemainSeparateFromNamedValues() {
        SQLExpression expression = new SQLExpression();
        assertTrue(expression.getParametersList().isEmpty());

        expression.setParameter(4, "tail");
        expression.setParameter("4", "named");
        expression.setParameters(Arrays.asList("first", null));

        assertEquals(Arrays.asList("first", null, "tail"), expression.getParametersList());
        assertEquals("named", expression.getParameter("4"));
        assertTrue(expression.hasParameter(1));
        assertFalse(expression.hasParameter(2));
    }

    @Test
    public void postgresNumberedParametersUseZeroBasedParameterIndex() {
        SQLExpression expression = new SQLExpression("id = $2 and status = $1");
        expression.setParameter(0, "ACTIVE");
        expression.setParameter(1, 17);

        assertEquals(
                "id = 17 and status =  'ACTIVE' ",
                expression.getCompletedSQL(SqlDialectFactory.POSTGRES));
    }

    @Test
    public void dialectCompletedSqlUsesJdbcRuntimeConversion() {
        SQLExpression expression = new SQLExpression(
                "empty = :empty and chr = :chr and flag = :flag"
        );
        expression.setParameter("empty", "");
        expression.setParameter("chr", Character.valueOf('X'));
        expression.setParameter("flag", true);

        assertEquals(
                "empty =  NULL  and chr =  'X'  and flag = 1",
                expression.getCompletedSQL(SqlDialectFactory.POSTGRES)
        );
    }

    @Test(expected = IllegalArgumentException.class)
    public void unsupportedOracleQQuotedStringIsRejected() {
        SQLExpression expression = new SQLExpression(
                "text = q'[?:name]' and id = :id");
        expression.setParameter("id", 5);

        expression.getCompletedSQL(SqlDialectFactory.ORACLE);
    }

    @Test
    public void explicitNullAndEmptySqlAreSupported() {
        SQLExpression expression = new SQLExpression("value = :value");
        expression.setParameter("value", null);
        assertEquals("value =  NULL ", expression.getCompletedSQL(SqlDialectFactory.POSTGRES));

        expression.setSQL(null);
        assertEquals("", expression.getCompletedSQL(SqlDialectFactory.POSTGRES));
    }
}
