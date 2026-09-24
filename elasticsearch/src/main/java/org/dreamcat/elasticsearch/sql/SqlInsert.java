package org.dreamcat.elasticsearch.sql;

import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Function;
import net.sf.jsqlparser.expression.NullValue;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.select.Values;
import net.sf.jsqlparser.statement.update.UpdateSet;
import org.dreamcat.elasticsearch.exception.EsSqlException;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Literal VALUES rows translated to Elasticsearch create, index, or upsert actions. */
public final class SqlInsert implements SqlCommand {

    public enum Mode { CREATE, REPLACE, UPSERT }

    public final String index;
    public final List<Row> rows;
    public final Mode mode;

    private SqlInsert(String index, List<Row> rows, Mode mode) {
        this.index = index;
        this.rows = Collections.unmodifiableList(rows);
        this.mode = mode;
    }

    static SqlInsert parse(String sql, String catalog) throws SQLException {
        List<SqlTokens> tokens = SqlTokens.scan(sql);
        if (tokens.isEmpty()) throw new EsSqlException("INSERT statement is empty");
        boolean replace = tokens.get(0).is("REPLACE");
        if (!replace && !tokens.get(0).is("INSERT")) {
            throw new EsSqlException("Only INSERT and REPLACE statements are supported");
        }

        String normalized = replace
                ? sql.substring(0, tokens.get(0).start) + "INSERT" + sql.substring(tokens.get(0).end)
                : sql;
        Alias alias = stripRowAlias(normalized);
        normalized = alias.sql;
        Statement statement = SqlSupport.parse(normalized);
        if (!(statement instanceof Insert)) {
            throw new EsSqlException("Only INSERT INTO ... (columns) VALUES (...) is supported");
        }
        return from((Insert) statement, catalog, replace ? Mode.REPLACE : Mode.CREATE, alias.name);
    }

    static SqlInsert from(Insert insert, String catalog) throws SQLException {
        return from(insert, catalog, Mode.CREATE, null);
    }

    private static SqlInsert from(Insert insert, String catalog, Mode requestedMode, String rowAlias)
            throws SQLException {
        if (!(insert.getSelect() instanceof Values)
                || insert.getWithItemsList() != null && !insert.getWithItemsList().isEmpty()
                || insert.getSetUpdateSets() != null && !insert.getSetUpdateSets().isEmpty()
                || insert.getConflictAction() != null || insert.getConflictTarget() != null
                || insert.getReturningClause() != null || insert.getOutputClause() != null
                || insert.isModifierIgnore() || insert.getModifierPriority() != null) {
            throw new EsSqlException("Only INSERT/REPLACE INTO ... (columns) VALUES (...) is supported");
        }
        List<UpdateSet> duplicateSets = insert.getDuplicateUpdateSets();
        boolean upsert = duplicateSets != null && !duplicateSets.isEmpty();
        if (requestedMode == Mode.REPLACE && upsert) {
            throw new EsSqlException("REPLACE cannot be combined with ON DUPLICATE KEY UPDATE");
        }
        Values values = (Values) insert.getSelect();
        if (values.getLimit() != null || values.getLimitBy() != null || values.getOffset() != null
                || values.getFetch() != null || values.getForClause() != null || values.getIsolation() != null
                || values.getOrderByElements() != null && !values.getOrderByElements().isEmpty()
                || values.getWithItemsList() != null && !values.getWithItemsList().isEmpty()) {
            throw new EsSqlException("INSERT VALUES modifiers are not supported");
        }
        String index = SqlSupport.writeIndex(insert.getTable(), catalog);
        String qualifier = SqlSupport.writeQualifier(insert.getTable(), index);
        if (insert.getColumns() == null || insert.getColumns().isEmpty()) {
            throw new EsSqlException("An explicit column list is required for INSERT");
        }
        List<String> columns = new ArrayList<>();
        for (Column column : insert.getColumns()) {
            String field = SqlSupport.field(column, qualifier);
            if (columns.contains(field)) throw new EsSqlException("Duplicate INSERT column: " + field);
            columns.add(field);
        }
        ExpressionList<?> expressions = values.getExpressions();
        if (expressions == null || expressions.isEmpty()) throw new EsSqlException("VALUES rows are required");

        List<UpdateAssignment> assignments = upsert ? assignments(duplicateSets, rowAlias, qualifier) :
                Collections.emptyList();
        List<Row> rows = new ArrayList<>();
        if (expressions.get(0) instanceof ExpressionList) {
            for (Expression expression : expressions) {
                if (!(expression instanceof ExpressionList)) throw new EsSqlException("Invalid VALUES row");
                rows.add(row(columns, (ExpressionList<?>) expression, assignments, upsert));
            }
        } else if (expressions.get(0) instanceof Parenthesis) {
            for (Expression expression : expressions) {
                if (!(expression instanceof Parenthesis)) throw new EsSqlException("Invalid VALUES row");
                rows.add(row(columns, new ExpressionList<>(((Parenthesis) expression).getExpression()),
                        assignments, upsert));
            }
        } else {
            rows.add(row(columns, expressions, assignments, upsert));
        }
        return new SqlInsert(index, rows, upsert ? Mode.UPSERT : requestedMode);
    }

    private static List<UpdateAssignment> assignments(List<UpdateSet> sets, String rowAlias, String qualifier)
            throws SQLException {
        List<UpdateAssignment> result = new ArrayList<>();
        List<String> targets = new ArrayList<>();
        for (UpdateSet set : sets) {
            if (set.getColumns() == null || set.getValues() == null
                    || set.getColumns().size() != set.getValues().size()) {
                throw new EsSqlException("Invalid ON DUPLICATE KEY UPDATE assignment");
            }
            for (int i = 0; i < set.getColumns().size(); i++) {
                Column target = set.getColumn(i);
                String field = SqlSupport.field(target, qualifier);
                if ("_id".equals(field)) throw new EsSqlException("_id cannot be updated by ON DUPLICATE KEY UPDATE");
                if (targets.contains(field)) throw new EsSqlException("Duplicate upsert field: " + field);
                targets.add(field);

                Expression value = set.getValue(i);
                String sourceField = incomingField(value, rowAlias);
                Object literal = sourceField == null
                        ? value instanceof NullValue ? null : SqlSupport.literal(value)
                        : null;
                result.add(new UpdateAssignment(field, sourceField, literal));
            }
        }
        if (result.isEmpty()) throw new EsSqlException("ON DUPLICATE KEY UPDATE assignments are required");
        return result;
    }

    private static String incomingField(Expression expression, String rowAlias) throws SQLException {
        if (expression instanceof Function) {
            Function function = (Function) expression;
            if (!"VALUES".equalsIgnoreCase(function.getName()) || function.getParameters() == null
                    || function.getParameters().size() != 1
                    || !(function.getParameters().getExpressions().get(0) instanceof Column)) {
                throw new EsSqlException("Only VALUES(column) is supported as an upsert value reference");
            }
            Column column = (Column) function.getParameters().getExpressions().get(0);
            if (column.getTable() != null && column.getTable().getName() != null) {
                throw new EsSqlException("VALUES() must reference an unqualified column");
            }
            return SqlSupport.requireUsableField(SqlSupport.identifier(column.getColumnName()));
        }
        if (expression instanceof Column && rowAlias != null) {
            Column column = (Column) expression;
            String table = column.getTable() == null ? null : SqlSupport.identifier(column.getTable().getName());
            if (rowAlias.equalsIgnoreCase(table)) {
                return SqlSupport.requireUsableField(SqlSupport.identifier(column.getColumnName()));
            }
        }
        return null;
    }

    private static Row row(List<String> columns, ExpressionList<?> values, List<UpdateAssignment> assignments,
            boolean upsert) throws SQLException {
        if (columns.size() != values.size()) throw new EsSqlException("INSERT column and value counts must match");
        String id = null;
        Map<String, Object> doc = new LinkedHashMap<>();
        for (int i = 0; i < columns.size(); i++) {
            String field = columns.get(i);
            Expression value = values.get(i);
            if ("_id".equals(field)) {
                id = SqlSupport.documentId(value);
            } else {
                doc.put(field, value instanceof NullValue ? null : SqlSupport.literal(value));
            }
        }
        Map<String, Object> updateDoc = new LinkedHashMap<>();
        if (upsert) {
            if (id == null) throw new EsSqlException("_id is required for ON DUPLICATE KEY UPDATE");
            for (UpdateAssignment assignment : assignments) {
                if (assignment.sourceField != null) {
                    if (!doc.containsKey(assignment.sourceField)) {
                        throw new EsSqlException("Upsert value references a column not present in INSERT: "
                                + assignment.sourceField);
                    }
                    updateDoc.put(assignment.target, doc.get(assignment.sourceField));
                } else {
                    updateDoc.put(assignment.target, assignment.literal);
                }
            }
        }
        return new Row(id, doc, updateDoc);
    }

    private static Alias stripRowAlias(String sql) throws SQLException {
        List<SqlTokens> tokens = SqlTokens.scan(sql);
        int depth = 0;
        int duplicate = -1;
        for (int i = 0; i + 3 < tokens.size(); i++) {
            if (depth == 0 && tokens.get(i).is("ON") && tokens.get(i + 1).is("DUPLICATE")
                    && tokens.get(i + 2).is("KEY") && tokens.get(i + 3).is("UPDATE")) {
                duplicate = i;
                break;
            }
            if (tokens.get(i).is("(")) depth++;
            else if (tokens.get(i).is(")")) depth--;
        }
        if (duplicate < 2 || !tokens.get(duplicate - 2).is("AS")) return new Alias(sql, null);
        SqlTokens aliasToken = tokens.get(duplicate - 1);
        if (!aliasToken.text.matches("[A-Za-z_][A-Za-z0-9_$]*")) {
            throw new EsSqlException("Invalid INSERT row alias");
        }
        String alias = aliasToken.text;
        int start = tokens.get(duplicate - 2).start;
        return new Alias(sql.substring(0, start) + sql.substring(aliasToken.end), alias);
    }

    private static final class Alias {
        private final String sql;
        private final String name;
        private Alias(String sql, String name) { this.sql = sql; this.name = name; }
    }

    private static final class UpdateAssignment {
        private final String target;
        private final String sourceField;
        private final Object literal;
        private UpdateAssignment(String target, String sourceField, Object literal) {
            this.target = target;
            this.sourceField = sourceField;
            this.literal = literal;
        }
    }

    public static final class Row {
        public final String id;
        public final Map<String, Object> doc;
        public final Map<String, Object> updateDoc;
        private Row(String id, Map<String, Object> doc, Map<String, Object> updateDoc) {
            this.id = id;
            this.doc = Collections.unmodifiableMap(doc);
            this.updateDoc = Collections.unmodifiableMap(updateDoc);
        }
    }
}
