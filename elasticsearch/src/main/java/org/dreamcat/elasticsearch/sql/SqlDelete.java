package org.dreamcat.elasticsearch.sql;

import net.sf.jsqlparser.expression.Expression;
import net.sf.jsqlparser.expression.Parenthesis;
import net.sf.jsqlparser.expression.operators.conditional.AndExpression;
import net.sf.jsqlparser.expression.operators.conditional.OrExpression;
import net.sf.jsqlparser.expression.operators.relational.EqualsTo;
import net.sf.jsqlparser.expression.operators.relational.ExpressionList;
import net.sf.jsqlparser.expression.BinaryExpression;
import net.sf.jsqlparser.expression.operators.relational.InExpression;
import net.sf.jsqlparser.schema.Column;
import net.sf.jsqlparser.statement.delete.Delete;
import org.dreamcat.elasticsearch.exception.EsSqlException;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** DELETE by document IDs, or by an Elasticsearch query when no ID predicate is present. */
public final class SqlDelete implements SqlCommand {

    public final String index;
    public final String id;
    public final List<String> ignoredConditions;
    public final Map<String, Object> query;

    private SqlDelete(String index, String id, Set<String> ignoredConditions, Map<String, Object> query) {
        this.index = index;
        this.id = id;
        this.ignoredConditions = Collections.unmodifiableList(new ArrayList<>(ignoredConditions));
        this.query = query;
    }

    static SqlDelete from(Delete delete, String catalog) throws SQLException {
        if (delete.getWithItemsList() != null && !delete.getWithItemsList().isEmpty()
                || delete.getTables() != null && !delete.getTables().isEmpty()
                || delete.getUsingList() != null && !delete.getUsingList().isEmpty()
                || delete.getJoins() != null && !delete.getJoins().isEmpty()
                || delete.getLimit() != null
                || delete.getOrderByElements() != null && !delete.getOrderByElements().isEmpty()
                || delete.getReturningClause() != null || delete.getOutputClause() != null
                || delete.isModifierIgnore() || delete.isModifierQuick() || delete.getModifierPriority() != null) {
            throw new EsSqlException("Only a single-table DELETE is supported");
        }
        String index = SqlSupport.writeIndex(delete.getTable(), catalog);
        String qualifier = SqlSupport.writeQualifier(delete.getTable(), index);
        Expression where = delete.getWhere();
        Set<String> idPredicates = new LinkedHashSet<>();
        boolean[] hasIdList = {false};
        collectIdPredicates(where, qualifier, idPredicates, hasIdList);
        if (idPredicates.size() == 1 && !hasIdList[0]) {
            Set<String> ignored = new LinkedHashSet<>();
            collectIgnored(where, qualifier, ignored);
            return new SqlDelete(index, idPredicates.iterator().next(), ignored, null);
        }
        return new SqlDelete(index, null, Collections.emptySet(), SqlQuery.deleteQuery(where, qualifier));
    }

    private static void collectIdPredicates(Expression expression, String qualifier, Set<String> ids,
            boolean[] hasIdList) throws SQLException {
        expression = unwrap(expression);
        if (expression instanceof BinaryExpression) {
            BinaryExpression binary = (BinaryExpression) expression;
            collectIdPredicates(binary.getLeftExpression(), qualifier, ids, hasIdList);
            collectIdPredicates(binary.getRightExpression(), qualifier, ids, hasIdList);
            return;
        }
        if (expression instanceof EqualsTo) {
            EqualsTo equality = (EqualsTo) expression;
            Expression column = unwrap(equality.getLeftExpression());
            Expression value = unwrap(equality.getRightExpression());
            if (!(column instanceof Column) && value instanceof Column) {
                Expression swap = column;
                column = value;
                value = swap;
            }
            if (column instanceof Column && "_id".equals(SqlSupport.field((Column) column, qualifier))) {
                if (equality.getOldOracleJoinSyntax() != 0 || equality.getOraclePriorPosition() != 0) {
                    throw unsupported();
                }
                ids.add(SqlSupport.documentId(value));
            }
        } else if (expression instanceof InExpression) {
            InExpression in = (InExpression) expression;
            Expression column = unwrap(in.getLeftExpression());
            if (column instanceof Column && "_id".equals(SqlSupport.field((Column) column, qualifier))) {
                if (in.isNot() || in.isGlobal() || in.getOldOracleJoinSyntax() != 0
                        || in.getOraclePriorPosition() != 0 || !(in.getRightExpression() instanceof ExpressionList)) {
                    throw unsupported();
                }
                ExpressionList<?> values = (ExpressionList<?>) in.getRightExpression();
                if (values.isEmpty()) {
                    throw unsupported();
                }
                for (Expression value : values) {
                    SqlSupport.documentId(unwrap(value));
                }
                hasIdList[0] = true;
            }
        }
    }

    private static void collectIgnored(Expression expression, String qualifier, Set<String> ignored)
            throws SQLException {
        expression = unwrap(expression);
        if (expression instanceof AndExpression || expression instanceof OrExpression) {
            BinaryExpression binary = (BinaryExpression) expression;
            collectIgnored(binary.getLeftExpression(), qualifier, ignored);
            collectIgnored(binary.getRightExpression(), qualifier, ignored);
            return;
        }
        if (expression instanceof EqualsTo) {
            EqualsTo equality = (EqualsTo) expression;
            Expression column = unwrap(equality.getLeftExpression());
            Expression value = unwrap(equality.getRightExpression());
            if (!(column instanceof Column) && value instanceof Column) {
                column = value;
            }
            if (column instanceof Column && "_id".equals(SqlSupport.field((Column) column, qualifier))) {
                return;
            }
        }
        if (expression != null) {
            ignored.add(expression.toString());
        }
    }

    private static Expression unwrap(Expression expression) {
        while (expression instanceof Parenthesis) {
            expression = ((Parenthesis) expression).getExpression();
        }
        return expression;
    }

    private static SQLException unsupported() {
        return new EsSqlException("Invalid _id equality or IN condition in DELETE WHERE");
    }
}
