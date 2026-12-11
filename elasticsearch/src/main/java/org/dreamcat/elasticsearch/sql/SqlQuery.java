package org.dreamcat.elasticsearch.sql;

import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.CaseExpression;
import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.LongValue;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.SignedExpression;
import net.sf.jsqlparser.expression.StringValue;
import net.sf.jsqlparser.expression.WhenClause;
import net.sf.jsqlparser.expression.operators.arithmetic.Addition;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.Between;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.expression.operators.relational.IsNullExpression;
import net.sf.jsqlparser.expression.operators.relational.LikeExpression;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.select.AllColumns;
import net.sf.jsqlparser.statement.select.AllTableColumns;
import net.sf.jsqlparser.statement.select.FromItem;
import net.sf.jsqlparser.statement.select.Limit;
import net.sf.jsqlparser.statement.select.OrderByElement;
import net.sf.jsqlparser.statement.select.PlainSelect;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.select.SelectItem;
import net.sf.jsqlparser.statement.select.Top;

import java.math.BigInteger;
import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class SqlQuery implements SqlCommand {

    static final int DEFAULT_LIMIT = 500;
    private static final FieldResolver ORIGINAL_FIELD = (field, type) -> field;

    public final String index;
    public final boolean allColumns;
    public final boolean count;
    public final List<String> columns;
    public final List<String> columnLabels;
    public final Map<String, Object> body;
    public final Map<String, Object> probeRow;
    public final SqlScroll.Open scroll;
    private final Expression where;
    private final String tableAlias;

    private SqlQuery(String index, boolean allColumns, boolean count, List<String> columns, List<String> columnLabels,
            Map<String, Object> body, Map<String, Object> probeRow, Expression where, String tableAlias,
            SqlScroll.Open scroll) {
        this.index = index;
        this.allColumns = allColumns;
        this.count = count;
        this.columns = columns;
        this.columnLabels = columnLabels;
        this.body = body;
        this.probeRow = probeRow;
        this.where = where;
        this.tableAlias = tableAlias;
        this.scroll = scroll;
    }

    static SqlQuery parse(String sql) throws SQLException {
        return parse(sql, null);
    }

    static SqlQuery parse(String sql, String catalog) throws SQLException {
        SqlCommand command = SqlCommands.parse(sql, catalog);
        if (!(command instanceof SqlQuery)) {
            throw new SQLException("Only SELECT statements are supported");
        }
        return (SqlQuery) command;
    }

    static SqlQuery from(Select select, String catalog, SqlPagination pagination) throws SQLException {
        if (!(select instanceof PlainSelect)) {
            throw new SQLException("Only a single SELECT is supported");
        }
        PlainSelect plain = (PlainSelect) select;
        if (plain.getDistinct() != null || plain.getGroupBy() != null || plain.getHaving() != null) {
            throw new SQLException("DISTINCT, GROUP BY and HAVING are not supported");
        }
        if (select.getWithItemsList() != null && !select.getWithItemsList().isEmpty()
                || select.getFetch() != null || select.getLimitBy() != null || select.getForClause() != null
                || plain.getSkip() != null || plain.getFirst() != null
                || plain.getForMode() != null || plain.getQualify() != null
                || plain.getIntoTables() != null && !plain.getIntoTables().isEmpty()
                || plain.getIntoTempTable() != null) {
            throw new SQLException("Unsupported SELECT clause");
        }
        if (plain.getJoins() != null && !plain.getJoins().isEmpty()) {
            throw new SQLException("JOIN is not supported");
        }
        Top top = plain.getTop();
        Limit limitNode = select.getLimit();
        int limit = DEFAULT_LIMIT;
        if (top != null) {
            if (limitNode != null) {
                throw new SQLException("TOP and LIMIT cannot be used together");
            }
            if (pagination.open != null) {
                throw new SQLException("WITH SCROLL disallows TOP");
            }
            limit = topLimit(top);
        }
        FromItem from = plain.getFromItem();
        if (from == null) {
            if (pagination.searchAfter != null || pagination.open != null) {
                throw new SQLException("Paging requires an index in FROM");
            }
            return connectionProbe(select, plain, limit > 0);
        }
        if (!(from instanceof Table)) {
            throw new SQLException("A single index is required in FROM");
        }
        Table table = (Table) from;
        String index = table.getName() == null ? null : SqlSupport.identifier(table.getName());
        if (table.getNameParts().size() > 2 || table.getPivot() != null || table.getUnPivot() != null
                || index == null || !index.matches("[A-Za-z0-9._-]+")) {
            throw new SQLException("Only a plain single index is supported");
        }
        if (table.getSchemaName() != null && (catalog == null
                || !SqlSupport.identifier(table.getSchemaName()).equals(catalog))) {
            throw new SQLException("Unknown catalog: " + table.getSchemaName());
        }
        String alias = table.getAlias() == null ? null : SqlSupport.identifier(table.getAlias().getName());
        if (alias != null && !alias.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new SQLException("Invalid table alias");
        }
        if (index.isEmpty() || ".".equals(index) || "..".equals(index)) {
            throw new SQLException("Invalid index name");
        }

        List<String> columns = new ArrayList<>();
        List<String> columnLabels = new ArrayList<>();
        Map<String, String> columnAliases = new LinkedHashMap<>();
        boolean allColumns = false;
        boolean count = false;
        for (SelectItem<?> item : plain.getSelectItems()) {
            Expression expression = item.getExpression();
            if (expression instanceof Function && "COUNT".equalsIgnoreCase(((Function) expression).getName())) {
                if (plain.getSelectItems().size() != 1 || !isSupportedCount((Function) expression)) {
                    throw new SQLException("SELECT supports COUNT(*) or COUNT(1) as a single projection");
                }
                count = true;
                columns.add(expression.toString());
                columnLabels.add(item.getAlias() == null ? expression.toString()
                        : SqlSupport.identifier(item.getAlias().getName()));
                continue;
            }
            if (item.getAlias() != null && !(expression instanceof Column)) {
                throw new SQLException("Only named columns can have aliases");
            }
            if (expression instanceof AllTableColumns) {
                if (plain.getSelectItems().size() != 1) {
                    throw new SQLException("* cannot be combined with columns");
                }
                String qualifier = SqlSupport.identifier(((AllTableColumns) expression).getTable().getName());
                if (!qualifier.equals(alias == null ? index : alias)) {
                    throw new SQLException("Unknown table qualifier: " + qualifier);
                }
                allColumns = true;
            } else if (expression instanceof AllColumns) {
                if (plain.getSelectItems().size() != 1) {
                    throw new SQLException("* cannot be combined with columns");
                }
                allColumns = true;
            } else if (expression instanceof Column) {
                String field = SqlSupport.field((Column) expression, alias);
                String label = item.getAlias() == null ? field : SqlSupport.identifier(item.getAlias().getName());
                columns.add(field);
                columnLabels.add(label);
                if (item.getAlias() != null) {
                    columnAliases.putIfAbsent(label, field);
                }
            } else {
                throw new SQLException("Only column names or * are supported in SELECT");
            }
        }
        if (!allColumns && columns.isEmpty()) {
            throw new SQLException("At least one column is required");
        }

        Map<String, Object> body = new LinkedHashMap<>();
        if (!count) {
            List<String> sourceColumns = new ArrayList<>(columns);
            sourceColumns.removeIf(column -> "_id".equals(column) || "_score".equals(column));
            body.put("_source", allColumns || columns.contains("_source") ? true : sourceColumns);
            if (columns.contains("_score")) {
                body.put("track_scores", true);
            }
        }
        body.put("query", plain.getWhere() == null
                ? SqlSupport.map("match_all", Collections.emptyMap())
                : toQuery(plain.getWhere(), alias, ORIGINAL_FIELD));
        if (select.getOrderByElements() != null && !select.getOrderByElements().isEmpty()) {
            if (count) {
                throw new SQLException("ORDER BY is not supported with COUNT");
            }
            List<Map<String, Object>> sorts = new ArrayList<>();
            for (OrderByElement order : select.getOrderByElements()) {
                String field = sortField(order.getExpression(), alias, columnAliases);
                if (pagination.open != null && "_id".equals(field)) {
                    throw new SQLException("WITH SCROLL cannot sort by _id; use _doc or a sortable ID field");
                }
                sorts.add(SqlSupport.map(field, order.isAsc() ? "asc" : "desc"));
            }
            body.put("sort", sorts);
        }
        int offset = 0;
        if (limitNode != null) {
            if (limitNode.isLimitAll() || limitNode.getRowCount() == null) {
                throw new SQLException("LIMIT ALL is not supported");
            }
            limit = SqlSupport.nonNegativeInt(limitNode.getRowCount(), "LIMIT");
            if (limitNode.getOffset() != null) {
                offset = SqlSupport.nonNegativeInt(limitNode.getOffset(), "OFFSET");
            }
        }
        if (select.getOffset() != null) {
            offset = SqlSupport.nonNegativeInt(select.getOffset().getOffset(), "OFFSET");
        }
        boolean hasOffset = select.getOffset() != null || limitNode != null && limitNode.getOffset() != null;
        if (pagination.searchAfter != null) {
            if (hasOffset || count || !body.containsKey("sort")) {
                throw new SQLException("SEARCH_AFTER requires ORDER BY and disallows OFFSET and COUNT");
            }
            if (pagination.searchAfter.size() != select.getOrderByElements().size()) {
                throw new SQLException("SEARCH_AFTER requires one value per ORDER BY item");
            }
            body.put("search_after", pagination.searchAfter);
        } else if (pagination.open != null) {
            if (hasOffset || limitNode != null || count) {
                throw new SQLException("WITH SCROLL disallows LIMIT, OFFSET and COUNT");
            }
            if (select.getOrderByElements() == null || select.getOrderByElements().isEmpty()) {
                body.put("sort", Collections.singletonList(SqlSupport.map("_doc", "asc")));
            }
            limit = pagination.open.batchSize;
        } else {
            body.put("from", offset);
        }
        body.put("size", limit);
        return new SqlQuery(index, allColumns, count, columns, columnLabels, body, null, plain.getWhere(), alias,
                pagination.open);
    }

    private static int topLimit(Top top) throws SQLException {
        if (top.hasParenthesis() || top.isPercentage() || top.isWithTies()
                || !(top.getExpression() instanceof LongValue)) {
            throw new SQLException("TOP requires a non-negative integer literal");
        }
        BigInteger count = ((LongValue) top.getExpression()).getBigIntegerValue();
        if (count.signum() < 0 || count.bitLength() > 31) {
            throw new SQLException("TOP is out of range");
        }
        return count.intValue();
    }

    private static String sortField(Expression expression, String alias, Map<String, String> columnAliases)
            throws SQLException {
        if (expression instanceof Column) {
            Column column = (Column) expression;
            String field = SqlSupport.field(column, alias);
            return column.getTable() == null ? columnAliases.getOrDefault(field, field) : field;
        }
        if (expression instanceof Function) {
            Function function = (Function) expression;
            if ("SCORE".equalsIgnoreCase(function.getName()) && !hasFunctionModifiers(function)
                    && !function.isAllColumns()
                    && (function.getParameters() == null || function.getParameters().isEmpty())) {
                return "_score";
            }
        }
        throw new SQLException("ORDER BY only supports columns and SCORE()");
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> searchBody(FieldResolver resolver) throws SQLException {
        Map<String, Object> resolved = new LinkedHashMap<>(body);
        if (where != null) {
            resolved.put("query", toQuery(where, tableAlias, resolver));
        }
        List<Map<String, Object>> sorts = (List<Map<String, Object>>) body.get("sort");
        if (sorts != null) {
            List<Map<String, Object>> resolvedSorts = new ArrayList<>();
            for (Map<String, Object> sort : sorts) {
                Map.Entry<String, Object> entry = sort.entrySet().iterator().next();
                resolvedSorts.add(SqlSupport.map(resolver.resolveSort(entry.getKey()), entry.getValue()));
            }
            resolved.put("sort", resolvedSorts);
        }
        return resolved;
    }

    @FunctionalInterface
    public interface FieldResolver {

        String resolve(String field, String type) throws SQLException;

        default String resolveSort(String field) throws SQLException {
            return field;
        }
    }

    static boolean hasFunctionModifiers(Function function) {
        return function.isDistinct() || function.isUnique() || function.isIgnoreNulls() || function.isEscaped()
                || function.getNamedParameters() != null || function.getKeep() != null
                || function.getAttribute() != null || function.getOrderByElements() != null;
    }

    private static boolean isSupportedCount(Function function) {
        if (hasFunctionModifiers(function)) {
            return false;
        }
        ExpressionList<?> parameters = function.getParameters();
        if (parameters == null || parameters.size() != 1) {
            return false;
        }
        Expression argument = parameters.get(0);
        return argument.getClass() == AllColumns.class && "*".equals(argument.toString())
                || argument instanceof LongValue && BigInteger.ONE.equals(((LongValue) argument).getBigIntegerValue());
    }

    public boolean isConnectionProbe() {
        return index == null;
    }

    private static SqlQuery connectionProbe(Select select, PlainSelect plain, boolean returnRow) throws SQLException {
        if (plain.getWhere() != null || select.getOrderByElements() != null || select.getOffset() != null
                || select.getLimit() != null && (select.getLimit().getOffset() != null
                || select.getLimit().isLimitAll() || select.getLimit().getRowCount() == null
                || SqlSupport.nonNegativeInt(select.getLimit().getRowCount(), "LIMIT") != 1)) {
            throw new SQLException("Only literal connection probes are supported without FROM");
        }
        Map<String, Object> row = new LinkedHashMap<>();
        for (SelectItem<?> item : plain.getSelectItems()) {
            Expression expression = item.getExpression();
            Object value;
            try {
                value = SqlSupport.literal(expression);
            } catch (SQLException e) {
                throw new SQLException("Only literal connection probes are supported without FROM", e);
            }
            String label = item.getAlias() == null ? expression.toString() : item.getAlias().getName();
            if (row.containsKey(label)) {
                throw new SQLException("Duplicate probe column: " + label);
            }
            row.put(label, value);
        }
        if (row.isEmpty()) {
            throw new SQLException("Only literal connection probes are supported without FROM");
        }
        List<String> columns = new ArrayList<>(row.keySet());
        return new SqlQuery(null, false, false, columns, columns, Collections.emptyMap(), returnRow ? row : null,
                null, null, null);
    }

    private static Map<String, Object> toQuery(Expression expression, String alias, FieldResolver resolver)
            throws SQLException {
        if (expression instanceof Parenthesis) {
            return toQuery(((Parenthesis) expression).getExpression(), alias, resolver);
        }
        if (expression instanceof AndExpression) {
            return bool("must", toQuery(((AndExpression) expression).getLeftExpression(), alias, resolver),
                    toQuery(((AndExpression) expression).getRightExpression(), alias, resolver));
        }
        if (expression instanceof OrExpression) {
            OrExpression or = (OrExpression) expression;
            return should(Arrays.asList(toQuery(or.getLeftExpression(), alias, resolver),
                    toQuery(or.getRightExpression(), alias, resolver)), 1);
        }
        if (expression instanceof LikeExpression) {
            return like((LikeExpression) expression, alias, resolver);
        }
        if (expression instanceof Between) {
            return between((Between) expression, alias);
        }
        if (expression instanceof InExpression) {
            return in((InExpression) expression, alias, resolver);
        }
        if (expression instanceof IsNullExpression) {
            return isNull((IsNullExpression) expression, alias);
        }
        if (expression instanceof Function) {
            Function function = (Function) expression;
            if ("NESTED".equalsIgnoreCase(SqlSupport.identifier(function.getName()))) {
                return nested(function, alias, resolver);
            }
            Map<String, Object> predicate = SqlPredicates.query(function, alias, resolver);
            return predicate == null ? fullText(function, alias, resolver) : predicate;
        }
        if (expression instanceof CaseExpression || expression instanceof Addition) {
            throw invalidCaseThreshold("expected a comparison with >=", expression);
        }
        if (expression instanceof BinaryExpression) {
            return comparison((BinaryExpression) expression, alias, resolver);
        }
        throw unsupportedExpression(expression);
    }

    private static Map<String, Object> nested(Function function, String alias, FieldResolver resolver)
            throws SQLException {
        ExpressionList<?> parameters = function.getParameters();
        if (parameters == null || parameters.size() < 2 || parameters.size() > 3
                || !(parameters.get(0) instanceof Column) || hasFunctionModifiers(function)) {
            throw new SQLSyntaxErrorException("NESTED requires a path, a condition and an optional score mode",
                    "42000");
        }
        String scoreMode = null;
        if (parameters.size() == 3) {
            Expression mode = parameters.get(2);
            if (mode instanceof StringValue) {
                scoreMode = ((String) SqlSupport.literal(mode)).toLowerCase(Locale.ROOT);
            }
            if (!Arrays.asList("avg", "max", "min", "sum", "none").contains(scoreMode)) {
                throw new SQLSyntaxErrorException("NESTED score mode must be 'avg', 'max', 'min', 'sum' or 'none'",
                        "42000");
            }
        }
        String path = SqlSupport.field((Column) parameters.get(0), alias);
        Map<String, Object> nested = SqlSupport.map("path", path);
        nested.put("query", toQuery(parameters.get(1), alias, resolver));
        if (scoreMode != null) {
            nested.put("score_mode", scoreMode);
        }
        return SqlSupport.map("nested", nested);
    }

    private static Map<String, Object> fullText(Function function, String alias, FieldResolver resolver)
            throws SQLException {
        String name = SqlSupport.identifier(function.getName());
        String queryType;
        if ("MATCH".equalsIgnoreCase(name)) {
            queryType = "match";
        } else if ("MATCH_PHRASE".equalsIgnoreCase(name)) {
            queryType = "match_phrase";
        } else {
            throw unsupportedExpression(function);
        }
        ExpressionList<?> parameters = function.getParameters();
        if (parameters == null || parameters.size() != 2 || !(parameters.get(0) instanceof Column)
                || function.isDistinct() || function.isUnique() || function.isIgnoreNulls() || function.isEscaped()
                || function.getKeep() != null || function.getAttribute() != null
                || function.getOrderByElements() != null) {
            throw new SQLException(name + " requires a column and a search string");
        }
        Object value = SqlSupport.literal(parameters.get(1));
        if (!(value instanceof String)) {
            throw new SQLException(name + " requires a search string");
        }
        String field = resolver.resolve(SqlSupport.field((Column) parameters.get(0), alias), "text");
        return SqlSupport.map(queryType, SqlSupport.map(field, value));
    }

    private static Map<String, Object> comparison(BinaryExpression expression, String alias, FieldResolver resolver)
            throws SQLException {
        String operator = expression.getStringExpression();
        Expression left = unwrap(expression.getLeftExpression());
        if (left instanceof CaseExpression || left instanceof Addition) {
            if (!">=".equals(operator)) {
                throw invalidCaseThreshold("expected >=", expression);
            }
            return caseThreshold(left, expression.getRightExpression(), alias, resolver);
        }
        if (!(expression.getLeftExpression() instanceof Column)) {
            throw new SQLException("Left side of a condition must be a column");
        }
        String field = SqlSupport.field((Column) expression.getLeftExpression(), alias);
        Object value = SqlSupport.literal(expression.getRightExpression());
        if ("=".equals(operator) || "!=".equals(operator) || "<>".equals(operator)) {
            String resolved = resolver.resolve(field, "keyword");
            Map<String, Object> clause = SqlSupport.map("term", SqlSupport.map(resolved, value));
            return "=".equals(operator) ? clause : notExistingSafe(resolved, clause);
        }
        String rangeOperator;
        if (">".equals(operator)) {
            rangeOperator = "gt";
        } else if (">=".equals(operator)) {
            rangeOperator = "gte";
        } else if ("<".equals(operator)) {
            rangeOperator = "lt";
        } else if ("<=".equals(operator)) {
            rangeOperator = "lte";
        } else {
            throw new SQLException("Unsupported operator: " + operator);
        }
        return SqlSupport.map("range", SqlSupport.map(field, SqlSupport.map(rangeOperator, value)));
    }

    private static Map<String, Object> caseThreshold(Expression sum, Expression threshold, String alias,
            FieldResolver resolver) throws SQLException {
        Expression value = unwrap(threshold);
        char sign = '+';
        if (value instanceof SignedExpression) {
            SignedExpression signed = (SignedExpression) value;
            sign = signed.getSign();
            value = unwrap(signed.getExpression());
        }
        if (!(value instanceof LongValue) || sign != '+' && sign != '-') {
            throw invalidCaseThreshold("n must be an integer", threshold);
        }
        BigInteger minimum = ((LongValue) value).getBigIntegerValue();
        if (sign == '-') {
            minimum = minimum.negate();
        }

        List<Map<String, Object>> clauses = new ArrayList<>();
        collectCaseClauses(sum, alias, resolver, clauses);
        if (minimum.compareTo(BigInteger.ONE) < 0
                || minimum.compareTo(BigInteger.valueOf(clauses.size())) >= 0) {
            throw invalidCaseThreshold("n must satisfy 1 <= n < x, where x is the number of CASE items ("
                    + clauses.size() + ")", threshold);
        }
        return should(clauses, minimum.intValue());
    }

    private static void collectCaseClauses(Expression expression, String alias, FieldResolver resolver,
            List<Map<String, Object>> clauses) throws SQLException {
        Expression term = unwrap(expression);
        if (term instanceof Addition) {
            Addition addition = (Addition) term;
            collectCaseClauses(addition.getLeftExpression(), alias, resolver, clauses);
            collectCaseClauses(addition.getRightExpression(), alias, resolver, clauses);
            return;
        }
        if (!(term instanceof CaseExpression)) {
            throw invalidCaseThreshold("each summand must be a CASE expression", term);
        }
        CaseExpression caseExpression = (CaseExpression) term;
        List<WhenClause> branches = caseExpression.getWhenClauses();
        if (caseExpression.getSwitchExpression() != null || branches.size() != 1) {
            throw invalidCaseThreshold("each CASE must have exactly one WHEN <condition>", term);
        }
        WhenClause branch = branches.get(0);
        if (!isIntegerToken(branch.getThenExpression(), "1") || !isIntegerToken(caseExpression.getElseExpression(),
                "0")) {
            throw invalidCaseThreshold("each CASE must end with THEN 1 ELSE 0 END", term);
        }
        clauses.add(toQuery(branch.getWhenExpression(), alias, resolver));
    }

    private static boolean isIntegerToken(Expression expression, String token) {
        return expression instanceof LongValue && token.equals(((LongValue) expression).getStringValue());
    }

    private static Expression unwrap(Expression expression) {
        while (expression instanceof Parenthesis) {
            expression = ((Parenthesis) expression).getExpression();
        }
        return expression;
    }

    private static SQLSyntaxErrorException invalidCaseThreshold(String detail, Expression expression) {
        return new SQLSyntaxErrorException("Invalid CASE threshold in WHERE: " + detail + ": " + expression
                + ". Supported form: (CASE WHEN <condition> THEN 1 ELSE 0 END"
                + " [ + CASE WHEN <condition> THEN 1 ELSE 0 END ... ]) >= <integer n>", "42000");
    }

    private static Map<String, Object> like(LikeExpression expression, String alias, FieldResolver resolver)
            throws SQLException {
        if (!(expression.getLeftExpression() instanceof Column)) {
            throw new SQLException("LIKE left side must be a column");
        }
        if (expression.getEscape() != null || expression.isCaseInsensitive()) {
            throw new SQLException("LIKE ESCAPE and ILIKE are not supported");
        }
        Object value = SqlSupport.literal(expression.getRightExpression());
        if (!(value instanceof String)) {
            throw new SQLException("LIKE pattern must be a string");
        }
        StringBuilder wildcard = new StringBuilder();
        for (char c : ((String) value).toCharArray()) {
            if (c == '%') {
                wildcard.append('*');
            } else if (c == '_') {
                wildcard.append('?');
            } else {
                if (c == '*' || c == '?' || c == '\\') {
                    wildcard.append('\\');
                }
                wildcard.append(c);
            }
        }
        String field = resolver.resolve(SqlSupport.field((Column) expression.getLeftExpression(), alias), "text");
        Map<String, Object> clause = SqlSupport.map("wildcard", SqlSupport.map(field, wildcard.toString()));
        return expression.isNot() ? notExistingSafe(field, clause) : clause;
    }

    private static Map<String, Object> between(Between expression, String alias) throws SQLException {
        if (!(expression.getLeftExpression() instanceof Column)) {
            throw new SQLException("BETWEEN left side must be a column");
        }
        String field = SqlSupport.field((Column) expression.getLeftExpression(), alias);
        Map<String, Object> range = new LinkedHashMap<>();
        range.put("gte", SqlSupport.literal(expression.getBetweenExpressionStart()));
        range.put("lte", SqlSupport.literal(expression.getBetweenExpressionEnd()));
        Map<String, Object> clause = SqlSupport.map("range", SqlSupport.map(field, range));
        return expression.isNot() ? notExistingSafe(field, clause) : clause;
    }

    private static Map<String, Object> in(InExpression expression, String alias, FieldResolver resolver)
            throws SQLException {
        if (!(expression.getLeftExpression() instanceof Column)
                || !(expression.getRightExpression() instanceof ExpressionList)) {
            throw new SQLException("IN requires a column and a literal list");
        }
        List<Object> values = new ArrayList<>();
        for (Object item : ((ExpressionList<?>) expression.getRightExpression()).getExpressions()) {
            if (item instanceof Column && ((Column) item).getTable() == null) {
                String literal = SqlPredicates.doubleQuotedLiteral(((Column) item).getColumnName());
                if (literal != null) {
                    values.add(literal);
                    continue;
                }
            }
            values.add(SqlSupport.literal((Expression) item));
        }
        String field = resolver.resolve(SqlSupport.field((Column) expression.getLeftExpression(), alias), "keyword");
        Map<String, Object> clause = SqlSupport.map("terms", SqlSupport.map(field, values));
        return expression.isNot() ? notExistingSafe(field, clause) : clause;
    }

    private static Map<String, Object> isNull(IsNullExpression expression, String alias) throws SQLException {
        if (!(expression.getLeftExpression() instanceof Column)) {
            throw new SQLException("IS NULL left side must be a column");
        }
        Map<String, Object> exists = SqlSupport.map("exists",
                SqlSupport.map("field", SqlSupport.field((Column) expression.getLeftExpression(), alias)));
        return expression.isNot() ? exists
                : SqlSupport.map("bool", SqlSupport.map("must_not", Collections.singletonList(exists)));
    }

    private static Map<String, Object> bool(String key, Map<String, Object> left, Map<String, Object> right) {
        return SqlSupport.map("bool", SqlSupport.map(key, Arrays.asList(left, right)));
    }

    static Map<String, Object> should(List<Map<String, Object>> clauses, int minimum) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("should", clauses);
        body.put("minimum_should_match", minimum);
        return SqlSupport.map("bool", body);
    }

    static Map<String, Object> notExistingSafe(String field, Map<String, Object> clause) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("must", Collections.singletonList(SqlSupport.map("exists", SqlSupport.map("field", field))));
        body.put("must_not", Collections.singletonList(clause));
        return SqlSupport.map("bool", body);
    }

    private static SQLException unsupportedExpression(Expression expression) {
        return new SQLException("Unsupported WHERE expression: " + expression);
    }
}
