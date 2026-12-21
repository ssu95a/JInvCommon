package ru.inversion.datacall;

import ru.inversion.dataset.IParameters;
import ru.inversion.dataset.parser.lexer.SqlScanner.Token;
import ru.inversion.tc.TaskContext;
import ru.inversion.utils.Checks;
import ru.inversion.utils.Jt2St;
import ru.inversion.utils.ParametersValues;
import ru.inversion.utils.Tags;
import ru.inversion.utils.lstn.IListenerManEvent;
import ru.inversion.utils.lstn.ListenerManFactory;

import javax.json.JsonArray;
import javax.json.JsonObjectBuilder;
import javax.json.JsonReader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.JDBCType;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import static javax.persistence.ParameterMode.IN;
import static ru.inversion.dataset.parser.lexer.SqlScanner.Kind.NAMED_PARAMETER;
import static ru.inversion.dataset.parser.lexer.SqlScanner.Kind.OPERATOR;
import static ru.inversion.dataset.parser.lexer.SqlScanner.Kind.QUOTED_IDENTIFIER;
import static ru.inversion.dataset.parser.lexer.SqlScanner.Kind.SYMBOL;
import static ru.inversion.dataset.parser.lexer.SqlScanner.Kind.WORD;
import static ru.inversion.datacall.PGAnonymousSqlValues.JSON;

/**
 * Выполняет анонимный блок PL/pgSQL через DO с передачей параметров через pg_variables.
 * <p>
 * Для обёртки зарезервированы идентификаторы {@code jinv_outer} и {@code jinv_outer_*}
 * без учёта регистра.
 * <p>
 * Тег {@code $jinv_do$} зарезервирован во всём исходном тексте,
 * включая строки и комментарии. При создании вызова проверяются токены
 * идентификаторов и вхождение тега в исходный текст.
 * <p>
 * Для STRUCT указывается имя составного типа, для ARRAY — например
 * {@code int4[]}, {@code _int4} или {@code schema.record_type[]}.
 * JSON_STRUCT и JSON_ARRAY передаются в пользовательский блок как varchar.
 * При наличии OUT-параметров {@code RETURN;} завершает пользовательский блок,
 * после чего обёртка передаёт текущие значения параметров.
 */
public class PGAnonymousSqlCall implements IDataCall {

    private static final String PGV_SLOT = "'jinv_anonymous_call', 'payload'";
    private static final String PGV_SET = "pgv_set(" + PGV_SLOT + ", ";
    private static final String PGV_GET = "pgv_get(" + PGV_SLOT + ", NULL::jsonb, true)";
    private static final String PGV_REMOVE = "pgv_remove(" + PGV_SLOT + ")";
    private static final String OUTER_LABEL = "jinv_outer";
    private static final String BODY_LABEL = OUTER_LABEL + "_body";
    private static final String DO_TAG = "$jinv_do$";

    /** Данные параметра */
    private static final class Parameter {
        private final   ParameterMetadata<?> metadata;
        private String  variable;
        private int     bindPosition = -1;
        private Object  value = IParameters.NO_PARAMETER_VALUE;
        private Supplier<?> inputCallback;
        private BiConsumer<Object, Object> outputListener;

        private Parameter(ParameterMetadata<?> metadata) {
            this.metadata = metadata;
        }
    }

    private final TaskContext tc;
    private final boolean requiresAutoCommit;
    private final boolean closeAfterExecute;

    private final IParameters callBackParameters;
    private final Map<Comparable<?>, Parameter> parameters = new TreeMap<>(ParametersValues.ParamIdComparator);

    private final Parameter[] bound;
    private final boolean hideValues;

    private final IListenerManEvent<IDataCallListener, DataCallEvent> listeners = ListenerManFactory.createListenerManEvent(IDataCallListener::dataCallChanged);
    private BiConsumer<Object, Object> outputListener;
    private Map<String, Object> properties;

    // Границы деклараций внутри preparedSql.
    // До первого execute() этот участок пуст.
    private final int declarationsOffset;
    private int declarationsLength;
    private String preparedSql;
    private String[] declarationTypes;
    private PreparedStatement reusableStatement;
    private int bindCount;
    private int outputCount;
    private String name;
    private boolean closed;

    /** */
    public PGAnonymousSqlCall (
        TaskContext tc,
        CallStatement callStatement,
        IParameters callBackParameters,
        String name
    )
    {
        this(tc, callStatement, callBackParameters, name, true);
    }

    PGAnonymousSqlCall(TaskContext tc, CallStatement callStatement, IParameters callBackParameters,
                       String name, boolean closeAfterExecute)
    {
        this.tc = Checks.Require.object(tc, "tc");
        this.closeAfterExecute = closeAfterExecute;
        this.requiresAutoCommit = Checks.Require.object(callStatement, "callStatement").isAutoCommit();
        this.name = name;
        this.callBackParameters = callBackParameters == null ? IParameters.EMPTY : callBackParameters;

        String source = callStatement.sourceSql();

        if( source.contains(DO_TAG) )
            throw new CallException( Tags.PRODUCT_LABEL + "Reserved PL/pgSQL delimiter: " + DO_TAG + ", in script source" );

        for( ParameterMetadata<?> parameter : callStatement.getParameterIter() )
        {
            if (!(parameter instanceof RawParameterMetadata) || ((RawParameterMetadata)parameter).isDeclared())
                parameters.put(parameter.getIdentifier(), new Parameter(parameter) );
        }

        List<Token> tokens = callStatement.sqlTokens();

        Set<String> identifiers = new HashSet<>();
        identifiers.add("found");
        boolean hasReturnWord = false;

        for( Token token : tokens )
        {
            String identifier;

            if( token.kind() == WORD )
                identifier = token.text(source).toLowerCase(Locale.ROOT);
            else
                if( token.kind() == QUOTED_IDENTIFIER )
                {
                    String quoted = token.text(source);
                    identifier = quoted.substring(1, quoted.length() - 1).replace("\"\"", "\"").toLowerCase(Locale.ROOT);
                }
                else
                    continue;

            if( identifier.equals(OUTER_LABEL) || identifier.startsWith(OUTER_LABEL + "_") )
                throw new CallException(Tags.PRODUCT_LABEL + "Reserved PL/pgSQL identifier: " + identifier + ", in script source" );

            if( token.kind() == WORD && identifier.equals("return") )
                hasReturnWord = true;
            identifiers.add( identifier );
        }

        BitSet earlyReturns = hasReturnWord && parameters.values().stream().anyMatch(p -> p.metadata.isOut())
                ? findEarlyReturns(source, tokens) : null;
        String block = replaceParameters(source, tokens, identifiers, earlyReturns);

        for( Parameter parameter : parameters.values() )
        {
            if( parameter.metadata.isOut() )
                bind( parameter, identifiers );
        }

        hideValues = parameters.values().stream().anyMatch(parameter -> parameter.bindPosition >= 0 && parameter.metadata.isIn() && !parameter.metadata.isLogValue());

        bound = collectBoundParameters();

        StringBuilder sql = jdbcHeader(bound);

        declarationsOffset = sql.length();
        appendJdbcBody(sql, block, bound, earlyReturns != null);
        preparedSql = sql.toString();
    }

    /** */
    private void bind(Parameter parameter, Set<String> identifiers)
    {
        if( parameter.bindPosition >= 0)
            return;

        String variable = parameter.metadata.getName();

        // Позиционному параметру или имени, уже встречающемуся в блоке, даём отдельное имя.
        if( variable == null
            || !variable.matches("[\\p{L}_][\\p{L}\\p{N}_.]*")
            || variable.getBytes(StandardCharsets.UTF_8).length > 63
            || variable.toLowerCase(Locale.ROOT).startsWith(OUTER_LABEL)
            || !identifiers.add(variable.toLowerCase(Locale.ROOT)))
        {
            variable = OUTER_LABEL + "_p" + bindCount;
        }
        parameter.variable     = variable;
        parameter.bindPosition = bindCount++;

        if( parameter.metadata.isOut() )
            outputCount++;
    }

    /** */
    private String replaceParameters(String source, List<Token> tokens, Set<String> identifiers, BitSet earlyReturns)
    {
        StringBuilder result = new StringBuilder( source.length() );

        Token last = null;

        int position = 0;

        for( int index = 0; index < tokens.size(); index++ )
        {
            Token token = tokens.get(index);
            switch (token.kind())
            {
                case NAMED_PARAMETER:
                case POSITIONAL_PARAMETER:
                    Comparable<?> id = token.kind() == NAMED_PARAMETER ? CallDescriptor.namedParameterId( source, token ) : position++;
                    Parameter parameter = parameters.computeIfAbsent(id, key -> new Parameter(inferredInput(key)));
                    bind(parameter, identifiers);

                    result.append(OUTER_LABEL).append(".\"").append(parameter.variable).append('"');

                    break;
                case NUMBERED_PARAMETER:
                    throw new CallException(Tags.PRODUCT_LABEL + "Use :name or ? for anonymous block parameters");
                case OPERATOR:
                    // Внутри DO оператор доходит до сервера без JDBC-экранирования.
                    result.append(token.text(source).replace("??", "?"));
                    break;
                case WHITESPACE:
                case COMMENT:
                case HINT:
                case PARAMETERIZE_OFF:
                case PARAMETERIZE_ON:
                    result.append( source, token.start(), token.end() );
                    continue;
                case WORD:
                    if( earlyReturns != null && earlyReturns.get(index) )
                        result.append("EXIT ").append(BODY_LABEL);
                    else
                        result.append(source, token.start(), token.end());
                    break;
                default:
                    result.append( source, token.start(), token.end() );
            }

            last = token;
        }

        if( last == null )
            throw new CallException(Tags.PRODUCT_LABEL + "Empty PostgreSQL anonymous block");

        if( last.end() - last.start() != 1 || source.charAt( last.start() ) != ';')
            result.append("\n;");

        return result.toString();
    }

    /** Ищет RETURN без выражения только в начале PL/pgSQL-оператора. */
    private static BitSet findEarlyReturns(String source, List<Token> tokens) {
        BitSet returns = null;
        Token statement = null;
        int depth = 0;
        boolean declaring = false;

        for( int index = 0; index < tokens.size(); index++ ) {
            Token token = tokens.get(index);
            if( token.kind().isTrivia() )
                continue;
            if( matchesSymbol(source, token, "(") || matchesSymbol(source, token, "[") )
                depth++;
            if( matchesSymbol(source, token, ")") || matchesSymbol(source, token, "]") )
                depth--;

            if( statement == null ) {
                if( token.isWord(source, "declare") ) {
                    declaring = true;
                    continue;
                }
                if( token.isWord(source, "begin") ) {
                    declaring = false;
                    continue;
                }
                if( !declaring ) {
                    if( token.isWord(source, "else") || token.isWord(source, "loop") )
                        continue;
                    if( token.isWord(source, "return") && endsStatement(source, tokens, index + 1) ) {
                        if( returns == null )
                            returns = new BitSet();
                        returns.set(index);
                    }
                }
                statement = token;
            }

            if( depth == 0 && (matchesSymbol(source, token, ";")
                    || (matchesSymbol(source, statement, "<<") && matchesSymbol(source, token, ">>"))
                    || (!declaring && startsControlBody(source, statement, token))) )
                statement = null;
        }

        return returns;
    }

    /** Границы веток и циклов PL/pgSQL. */
    private static boolean startsControlBody(String source, Token statement, Token token) {
        if( token.isWord(source, "then") )
            return statement.isWord(source, "if") || statement.isWord(source, "elsif")
                    || statement.isWord(source, "elseif") || statement.isWord(source, "case")
                    || statement.isWord(source, "when") || statement.isWord(source, "exception");
        if( token.isWord(source, "loop") )
            return statement.isWord(source, "for") || statement.isWord(source, "foreach")
                    || statement.isWord(source, "while");
        return false;
    }

    private static boolean endsStatement(String source, List<Token> tokens, int index) {
        while( index < tokens.size() && tokens.get(index).kind().isTrivia() )
            index++;
        return index == tokens.size() || matchesSymbol(source, tokens.get(index), ";");
    }

    private static boolean matchesSymbol(String source, Token token, String symbol) {
        return token.end() - token.start() == symbol.length()
                && (token.kind() == SYMBOL || token.kind() == OPERATOR)
                && source.startsWith(symbol, token.start());
    }

    /** */
    private static ParameterMetadata<?> inferredInput(Comparable<?> id)
    {
        return id instanceof String
                ? new RawParameterMetadata((String )id, null, null, IN, null, false, null, true, false)
                : new RawParameterMetadata((Integer)id, null, null, IN, null, false, null, true, false);
    }

    /** */
    private Parameter requireParameter(Comparable<?> id)
    {
        Parameter parameter = parameters.get(id);
        if (parameter == null || parameter.metadata == null)
            throw new CallException(Tags.PRODUCT_LABEL + "No parameter with Id " + id);

        return parameter;
    }

    /** */
    private Object value(Comparable<?> id, Parameter parameter)
    {
        if( parameter != null && parameter.value != IParameters.NO_PARAMETER_VALUE )
            return parameter.value;

        return id instanceof String ? callBackParameters.getParameter((String)id) : callBackParameters.getParameter((Integer)id);
    }

    /** */
    private Object inputValue(Parameter parameter)
    {
        if( parameter.inputCallback != null )
            return parameter.inputCallback.get();

        ParameterMetadata<?> metadata = parameter.metadata;
        Object value = value(metadata.getIdentifier(), parameter);
        if( value != null || parameter.value != IParameters.NO_PARAMETER_VALUE || metadata.getDefaultValue() == null )
            return value;

        boolean supplied = metadata.isIndexed() ? callBackParameters.hasParameter(metadata.getPosition()) : callBackParameters.hasParameter(metadata.getName());

        return supplied ? null : metadata.getDefaultValue();
    }

    /** */
    private String pgType( ParameterMetadata<?> parameter, Object value )
    {
        Integer declared = parameter.getSQLType();
        if (PGAnonymousSqlValues.isNativeStructured(declared))
            return PGAnonymousSqlValues.nativeType(tc, parameter);
        if (PGAnonymousSqlValues.isJsonDocument(declared))
            return "varchar";

        Class<?> javaType = value == null ? parameter.getParameterType() : value.getClass();

        int inferred = Types.NULL;

        if (javaType != null && (value != null || declared == null) )
        {
            try {
                inferred = Jt2St.get(javaType, Types.BOOLEAN);
            } catch (IllegalArgumentException ex) {
                throw new CallException("Parameter " + parameter.getIdentifier() + " requires a scalar value", ex);
            }
            pgScalarType(inferred, parameter);
        }

        if( declared == null && parameter.isOut() )
            throw new CallException(Tags.PRODUCT_LABEL + "No SQL type for OUT parameter " + parameter.getIdentifier() );

        int type = declared == null ? inferred : declared;
        if (type == Types.OTHER)

        {
            String element = parameter.getElementType();
            boolean uuid = element == null ? javaType == UUID.class || parameter.getParameterType() == UUID.class : "uuid".equalsIgnoreCase(element) || "pg_catalog.uuid".equalsIgnoreCase(element);
            if (!uuid)
                throw unsupportedType(parameter, element == null ? "OTHER" : element);
        }

        return pgScalarType(type, parameter);
    }

    /** */
    private static String pgScalarType(int sqlType, ParameterMetadata<?> parameter) {
        switch (sqlType) {
            case Types.BIT:
            case Types.BOOLEAN:
                return "bool";
            case Types.TINYINT:
            case Types.SMALLINT:
                return "int2";
            case Types.INTEGER:
                return "int4";
            case Types.BIGINT:
                return "int8";
            case Types.NUMERIC:
            case Types.DECIMAL:
                return "numeric";
            case Types.REAL:
                return "float4";
            case Types.FLOAT:
            case Types.DOUBLE:
                return "float8";
            case Types.DATE:
                return "date";
            case Types.TIME:
                return "time";
            case Types.TIME_WITH_TIMEZONE:
                return "timetz";
            case Types.TIMESTAMP:
                return "timestamp";
            case Types.TIMESTAMP_WITH_TIMEZONE:
                return "timestamptz";
            case Types.CHAR:
            case Types.NCHAR:
                return "bpchar";
            case Types.VARCHAR:
            case Types.NVARCHAR:
            case Types.NULL:
                return "varchar";
            case Types.LONGVARCHAR:
            case Types.LONGNVARCHAR:
                return "text";
            case Types.OTHER:
                return "uuid";
            case -1026:
                throw unsupportedType(parameter, "IN_LIST");
            default:
                throw unsupportedType(parameter, JDBCType.valueOf(sqlType).getName());
        }
    }

    /** */
    private static CallException unsupportedType(ParameterMetadata<?> parameter, String type)
    {
        return new CallException(Tags.PRODUCT_LABEL + "Unsupported type " + type + " for parameter " + parameter.getIdentifier() + ". Use a stored procedure for complex parameters.");
    }


    /** */
    private StringBuilder jdbcHeader( Parameter[] bound )
    {
        StringBuilder sql = new StringBuilder("SELECT ").append(PGV_SET).append("?::jsonb, false);\nDO ").append(DO_TAG).append('\n');

        if( Arrays.stream(bound).anyMatch(parameter -> parameter.metadata.isIn()) )
            sql.append("DECLARE\n").append(OUTER_LABEL).append("_input jsonb := ").append(PGV_GET).append(";\n");

        // Удаляем вход до преобразования параметров и выполнения пользовательского SQL.
        sql.append("BEGIN\nPERFORM ").append(PGV_REMOVE).append(";\n<<").append(OUTER_LABEL).append(">>\n");
        if( bound.length > 0)
            sql.append("DECLARE\n");

        return sql;
    }


    /** */
    private void appendJdbcBody(StringBuilder sql, String block, Parameter[] bound, boolean hasEarlyReturns)
    {
        sql.append("BEGIN\n");
        if( hasEarlyReturns )
            sql.append("<<").append(BODY_LABEL).append(">>\nBEGIN\n");
        sql.append(block).append('\n');
        if( hasEarlyReturns )
            sql.append("END ").append(BODY_LABEL).append(";\n");

        if( outputCount > 0 )
        {
            StringJoiner result = new StringJoiner(", ", "ARRAY[", "]");
            for( Parameter parameter : bound )
            {
                if( parameter.metadata.isOut() )
                    result.add("to_jsonb(\"" + parameter.variable + "\")");
            }
            sql.append("PERFORM ").append(PGV_SET).append("to_jsonb(").append(result).append("), false);\n");
        }
        sql.append("END ").append(OUTER_LABEL).append(";\nEND;\n").append(DO_TAG).append(";\n");

        if( outputCount > 0 )
        {
            // Материализация читает значение до вызова pgv_remove.
            sql.append("WITH result AS MATERIALIZED (SELECT ").append(PGV_GET)
               .append(" AS data)\nSELECT data::text, ").append(PGV_REMOVE)
               .append(" FROM result WHERE jsonb_array_length(data) = ")
               .append(outputCount).append(";\n");
        }

        if( hideValues )
            sql.append("--lhv:1\n");
    }

    /** */
    private String executeSql(String sql, String input) throws SQLException
    {
        Connection connection = tc.getConnection();

        boolean autoCommit = connection.getAutoCommit();
        boolean switchAutoCommit = requiresAutoCommit && !autoCommit;

        if( (autoCommit || switchAutoCommit) &&  tc.dialect().requiresTransactionForAnonymousBlock(connection) )
             throw new CallException(Tags.PRODUCT_LABEL + "PostgreSQL anonymous calls in simple query mode require a transaction");

        if( !closeAfterExecute && !switchAutoCommit )
        {
            if( reusableStatement != null
                    && (reusableStatement.isClosed() || reusableStatement.getConnection() != connection) )
                closeReusableStatement();

            if( reusableStatement == null )
                reusableStatement = connection.prepareStatement(sql);

            String result = executeStatement(reusableStatement, input);
            reusableStatement.clearParameters();
            return result;
        }

        closeReusableStatement();
        try (
            TaskContext.AutoCommitScope ignored = switchAutoCommit ? tc.autoCommitScope(true) : null;
            PreparedStatement statement = connection.prepareStatement(sql)
        )
        {
            return executeStatement(statement, input);
        }
    }

    private static String executeStatement(PreparedStatement statement, String input) throws SQLException
    {
        statement.setString(1, input);

        String result = null;
        int resultSets = 0;

        boolean hasResult = statement.execute();
        while (hasResult || statement.getUpdateCount() != -1)
        {
            if( hasResult )
            {
                try (ResultSet rows = statement.getResultSet())
                {
                    if (++resultSets == 2 && rows.next())
                        result = rows.getString(1);
                }
            }

            hasResult = statement.getMoreResults();
        }
        return result;
    }

    private void closeReusableStatement() throws SQLException
    {
        PreparedStatement statement = reusableStatement;
        reusableStatement = null;
        if( statement != null )
            statement.close();
    }

    private void closeReusableStatementAfterFailure(Throwable failure)
    {
        try {
            closeReusableStatement();
        }
        catch( SQLException | RuntimeException | Error closeFailure ) {
            if( closeFailure != failure )
                failure.addSuppressed(closeFailure);
        }
    }

    /** */
    private void applyOutputs( String result, Parameter[] bound ) throws SQLException
    {
        if( outputCount == 0)
            return;

        if( result == null)
            throw new CallException(Tags.PRODUCT_LABEL + "PostgreSQL anonymous block returned no OUT values");

        JsonArray json;

        try( JsonReader reader = JSON.createReader(new StringReader(result)) )
        {
            json = reader.readArray();
        }

        if( json.size() != outputCount )
            throw new CallException( Tags.PRODUCT_LABEL + "Unexpected number of OUT values.");

        // Сначала конвертируем все OUT, чтобы ошибка не оставила частично обновлённые значения.
        Object[] converted = new Object[outputCount];

        int index = 0;
        for (Parameter parameter : bound)
        {
            if( parameter.metadata.isOut() ) {
                converted[index] = PGAnonymousSqlValues.output(tc, parameter.metadata, json.get(index));
                index++;
            }
        }

        index = 0;

        for( Parameter parameter : bound )
        {
            if( parameter.metadata.isOut() )
                parameter.value = converted[index++];
        }

        index = 0;

        for( Parameter parameter : bound )
        {
            if( !parameter.metadata.isOut() )
                continue;

            Comparable<?> id = parameter.metadata.getIdentifier();
            Object value = converted[index++];

            if( outputListener != null)
                outputListener.accept(id, value);

            if( parameter.outputListener != null )
                parameter.outputListener.accept(id, value);
        }
    }

    /** */
    private Parameter[] collectBoundParameters()
    {
        Parameter[] bound = new Parameter[bindCount];

        for (Parameter parameter : parameters.values())
        {
            if (parameter.bindPosition >= 0)
                bound[parameter.bindPosition] = parameter;
        }

        return bound;
    }

    /** */
    @Override
    public PGAnonymousSqlCall execute() {

        if( closed )
            throw new CallException(Tags.PRODUCT_LABEL + "DataCall is closed");

        if(!listeners.isEmpty() )
            listeners.fire( new DataCallEvent(this, DataCallEvent.Type.EXECUTE, true ) );

        Throwable failure = null;
        String sql = null;

        try {

            JsonObjectBuilder input = JSON.createObjectBuilder();
            String[] previousTypes = declarationTypes;
            String[] types = previousTypes == null ? new String[bound.length] : previousTypes;

            for( int i = 0; i < bound.length; i++ )
            {
                Parameter parameter = bound[i];
                boolean isInput = parameter.metadata.isIn();
                Object value = isInput ? inputValue(parameter) : null;
                Integer declared = parameter.metadata.getSQLType();
                boolean nativeStructured = PGAnonymousSqlValues.isNativeStructured(declared);
                String type = nativeStructured && types[i] != null ? types[i] : pgType(parameter.metadata, value);

                if( !type.equals(types[i]) )
                {
                    // При стабильных типах используем существующий массив и текст SQL.
                    if( types == previousTypes )
                        types = previousTypes.clone();
                    types[i] = type;
                }

                if( isInput )
                {
                    if( value == null )
                        input.addNull(parameter.variable);
                    else if (nativeStructured)
                        input.add(parameter.variable, PGAnonymousSqlValues.input(tc, parameter.metadata, value));
                    else if (PGAnonymousSqlValues.isJsonDocument(declared))
                        input.add(parameter.variable, PGAnonymousSqlValues.documentInput(tc, parameter.metadata, value));
                    else
                        input.add(parameter.variable, PGAnonymousSqlValues.scalarText(value, declared));
                }
            }

            if( types != declarationTypes )
                updateDeclarations(types);

            sql = preparedSql;
            applyOutputs( executeSql(sql, input.build().toString()), bound );

            return this;

        } catch (SQLException | RuntimeException ex) {
            CallException error = new CallException(Tags.PRODUCT_LABEL + "Error on execute PostgreSQL anonymous block", name, sql, ex);
            failure = error;
            closeReusableStatementAfterFailure(error);
            throw error;
        } catch (Error error) {
            failure = error;
            closeReusableStatementAfterFailure(error);
            throw error;
        }
        finally {
            try {
                if(!listeners.isEmpty() )
                    listeners.fire (new DataCallEvent(this, DataCallEvent.Type.EXECUTE, false, failure == null));
            } catch (RuntimeException | Error listenerFailure) {
                if( failure == null )
                    throw listenerFailure;

                if( listenerFailure != failure )
                    failure.addSuppressed(listenerFailure);
            }
        }
    }

    private void updateDeclarations(String[] types) throws SQLException
    {
        if( types.length > 0 )
        {
            StringBuilder declarations = new StringBuilder(declarationsLength);
            for( int i = 0; i < bound.length; i++ )
            {
                Parameter parameter = bound[i];
                String type = types[i];
                declarations.append('"').append(parameter.variable).append("\" ").append(type);

                if( parameter.metadata.isIn() )
                {
                    if (PGAnonymousSqlValues.isNativeStructured(parameter.metadata.getSQLType()))
                        declarations.append(" := (SELECT \"").append(parameter.variable)
                                    .append("\" FROM jsonb_to_record(").append(OUTER_LABEL).append("_input) AS ")
                                    .append(OUTER_LABEL).append("_record(\"").append(parameter.variable)
                                    .append("\" ").append(type).append("))");
                    else
                        declarations.append(" := (").append(OUTER_LABEL).append("_input ->> '")
                                    .append(parameter.variable).append("')::").append(type);
                }

                declarations.append(";\n");
            }

            closeReusableStatement();
            int declarationsEnd = declarationsOffset + declarationsLength;
            preparedSql = new StringBuilder(preparedSql.length() - declarationsLength + declarations.length())
                            .append(preparedSql, 0, declarationsOffset)
                            .append(declarations)
                            .append(preparedSql, declarationsEnd, preparedSql.length())
                            .toString();
            declarationsLength = declarations.length();
        }

        declarationTypes = types;
    }

    @Override
    public String getName() {
        return name;
    }

    @Override
    public void setName(String name) {
        this.name = name;
    }

    @Override
    public void setProperty(String propertyName, Object value) {
        if (properties == null)
            properties = new HashMap<>();
        properties.put(propertyName, value);
    }

    @Override
    public Object getProperty(String propertyName) {
        return properties == null ? null : properties.get(propertyName);
    }

    private static Comparable<?> parameterId(Object id) {
        Checks.Require.object(id, "id");
        return id instanceof Number ? ((Number)id).intValue() : id.toString();
    }

    @Override
    public <V> void setValueCallback(Object id, Supplier<V> supplier) {
        // Явный null перекрывает локальное значение, источник параметров и default.
        requireParameter(parameterId(id)).inputCallback = supplier == null ? () -> null : supplier;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <V> void setValueListener(Object id, BiConsumer<Object, V> listener) {
        Parameter parameter = requireParameter(parameterId(id));
        if (!parameter.metadata.isOut())
            throw new CallException(Tags.PRODUCT_LABEL + "Parameter '" + id + "' is not OUT or INOUT");
        parameter.outputListener = (BiConsumer<Object, Object>)listener;
    }

    @Override
    public void setValueListener(BiConsumer<Object, Object> listener) {
        outputListener = listener;
    }

    @Override
    public void addDataCallListener(IDataCallListener listener) {
        listeners.addListener(listener);
    }

    @Override
    public void removeDataCallListener(IDataCallListener listener) {
        listeners.removeListener(listener);
    }

    @Override
    public ParameterMetadata<?> getParameterMetadata(Object id) {
        Parameter parameter = id == null ? null : parameters.get(parameterId(id));
        return parameter == null ? null : parameter.metadata;
    }

    @Override
    public Iterable<ParameterMetadata<?>> getParameterIter() {
        return () -> parameters.values().stream().filter(parameter -> parameter.metadata != null)
                .<ParameterMetadata<?>>map(parameter -> parameter.metadata).iterator();
    }

    @Override
    public Object getParameter(String parameterName) {
        return value(parameterName, parameters.get(parameterName));
    }

    @Override
    public Object getParameter(int parameterIndex) {
        return value(parameterIndex, parameters.get(parameterIndex));
    }

    @Override
    public void setParameter(String parameterName, Object value) {
        parameters.computeIfAbsent(parameterName, ignored -> new Parameter(null)).value = value;
    }

    @Override
    public void setParameter(int parameterIndex, Object value) {
        parameters.computeIfAbsent(parameterIndex, ignored -> new Parameter(null)).value = value;
    }

    @Override
    public boolean hasParameter(String parameterName) {
        return getParameterMetadata(parameterName) != null;
    }

    @Override
    public boolean hasParameter(int parameterIndex) {
        return getParameterMetadata(parameterIndex) != null;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getReturnValue() {
        for (Parameter parameter : parameters.values()) {
            if (parameter.metadata != null && parameter.metadata.isReturnValue())
                return (T)value(parameter.metadata.getIdentifier(), parameter);
        }
        return null;
    }

    @Override
    public void close() {
        if (closed)
            return;
        try {
            listeners.fire(new DataCallEvent(this, DataCallEvent.Type.CLOSE, true));
        }
        catch( RuntimeException | Error failure ) {
            closeReusableStatementAfterFailure(failure);
            throw failure;
        }

        closed = true;
        try {
            closeReusableStatement();
        }
        catch( SQLException ex ) {
            throw new CallException(Tags.PRODUCT_LABEL + "Error on close PostgreSQL anonymous block", ex);
        }
        listeners.fire(new DataCallEvent(this, DataCallEvent.Type.CLOSE, false));
    }
}
