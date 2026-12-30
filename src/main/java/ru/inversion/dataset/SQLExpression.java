package ru.inversion.dataset;

import ru.inversion.dataset.parser.SQLParser;
import ru.inversion.dataset.parser.SqlScannerFactory;
import ru.inversion.dataset.parser.SqlValueFormatter;
import ru.inversion.dataset.parser.jdbc.Parameter;
import ru.inversion.dataset.parser.lexer.SqlScanner;
import ru.inversion.db.dialect.SqlDialect;
import ru.inversion.utils.Jt2St;
import ru.inversion.utils.ParametersValues;
import ru.inversion.utils.S;
import ru.inversion.utils.U;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 *
 * @author ssu @
 */
public class SQLExpression implements ISQLExpression {

	private String strSQL;
	private ParametersValues parameterValues;

    private ParametersValues parametersForWrite() {
        if (parameterValues == null)
            parameterValues = new ParametersValues();
        return parameterValues;
    }

	public SQLExpression( ) {
	}

    public SQLExpression( String strSQL, Object ... parameters ) {
        this.strSQL = strSQL;
        if( parameters != null && parameters.length > 0 )
            U.forEachWithIndex( U.toIterator(parameters), (v,i)->this.setParameter(i,v) );
    }

    public SQLExpression( String strSQL) {
		this.strSQL = strSQL;
	}

	@Override
	public String getSQL() {
		return strSQL;
	}
	public void setSQL( String strSQL ) {
		this.strSQL = strSQL;
	}

    /** */
	@Override
	public Object getParameter( int index ) {
		return parameterValues == null ? null : parameterValues.getParameter(index);
	}

    /** */
    @Override
	public void setParameter( int index, Object value ) {
		parametersForWrite().setParameter(index, value);
	}

    /** */
	public void setParameters( List<Object> parameters ) {

        if( parameters == null || parameters.isEmpty() )
            return;

        ParametersValues values = parametersForWrite();
        U.forEachWithIndex(parameters, (value, index) -> values.setParameter(index, value));
	}

    /** */
	@Override
	public Object getParameter( String parameterName ) {
		return parameterValues == null || parameterName == null
                ? null : parameterValues.getParameter(parameterName);
	}

	/** */
    @Override
    public void setParameter( String parameterName, Object value ) {
        parametersForWrite().setParameter(parameterName, value);
	}

	/** */
	public void setParameters( Map<String,Object> parameters ) {

        if( parameters == null || parameters.isEmpty() )
            return;

		parameters.forEach(parametersForWrite()::setParameter);
	}

    /** */
    @Override
    public String getCompletedSQL() {

        if( S.isNullOrEmpty(strSQL) )
            return S.EMPTY_STRING;

        SQLParser sp = new SQLParser(strSQL);
        return sp.prepareSqlWithParametersValue(this);
    }

    /** */
    public String getCompletedSQL(SqlDialect dialect) {

        if( S.isNullOrEmpty(strSQL) )
            return S.EMPTY_STRING;

        SqlScanner scanner = SqlScannerFactory.create(dialect);
        StringBuilder result = new StringBuilder(strSQL.length() + 64);
        int copiedUntil = 0;
        int positionalIndex = 0;

        for( SqlScanner.Token token : scanner.scan(strSQL) ) {
            Object value;

            switch( token.kind() ) {
                case POSITIONAL_PARAMETER:
                    value = getParameter(positionalIndex++);
                    break;
                case NAMED_PARAMETER:
                    value = getParameter(token.text(strSQL).substring(1));
                    break;
                case NUMBERED_PARAMETER:
                    value = getParameter(Parameter.numberedIndex(token.text(strSQL)));
                    break;
                default:
                    continue;
            }

            result.append(strSQL, copiedUntil, token.start());
            result.append(SqlValueFormatter.format(
                    Jt2St.convert(value)));
            copiedUntil = token.end();
        }

        result.append(strSQL, copiedUntil, strSQL.length());
        return result.toString();
    }

    /** */
    @Override
    public boolean hasParameter( String parameterName ) {
        return parameterValues != null && parameterName != null && parameterValues.hasParameter(parameterName);
    }

    /** */
    @Override
    public boolean hasParameter( int parameterIndex  ) {
        return parameterValues != null && parameterValues.hasParameter(parameterIndex);
    }

    /** */
    @Override
    public void getParametersList( List<Object> valueList ) {

        if (valueList == null || parameterValues == null)
            return;

        parameterValues.forEach((key, value) -> {
            if (key instanceof Integer)
                valueList.add(value);
        });
    }

    /** */
    @Override
    public List<Object> getParametersList( ) {

        List<Object> retList = new ArrayList<>( );

        getParametersList(retList);

        return retList;
    }

    @Override
    public void getParametersMap(Map<String, Object> valueMap, boolean onlyDef) {
        if (valueMap == null || parameterValues == null)
            return;

        if (onlyDef) {
            // Обновление значения может переставить ключ в LinkedHashMap с порядком доступа.
            for (String name : valueMap.keySet().toArray(new String[0])) {
                if (hasParameter(name))
                    valueMap.put(name, getParameter(name));
            }
        } else {
            parameterValues.forEach((key, value) -> {
                if (key instanceof String)
                    valueMap.put((String) key, value);
            });
        }
    }

}
