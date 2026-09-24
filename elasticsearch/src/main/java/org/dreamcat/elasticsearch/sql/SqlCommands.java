package org.dreamcat.elasticsearch.sql;

import net.sf.jsqlparser.schema.Table;
import net.sf.jsqlparser.statement.DescribeStatement;
import net.sf.jsqlparser.statement.ShowColumnsStatement;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.delete.Delete;
import net.sf.jsqlparser.statement.insert.Insert;
import net.sf.jsqlparser.statement.select.Select;
import net.sf.jsqlparser.statement.update.Update;
import org.dreamcat.elasticsearch.exception.EsSqlException;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/** Parses a SQL text once and dispatches it to the matching statement translator. */
public final class SqlCommands {

    private SqlCommands() {
    }

    public static SqlCommand parse(String sql, String catalog) throws SQLException {
        List<SqlTokens> tokens = SqlTokens.scan(sql);
        if (!tokens.isEmpty() && tokens.get(0).is("BEGIN")) {
            return parseBatch(sql, catalog, tokens);
        }
        SqlPagination pagination = SqlPagination.parse(sql);
        if (pagination.command != null) {
            return pagination.command;
        }
        String normalizedSql = SqlDateTimes.normalize(SqlPredicates.normalize(pagination.sql));
        List<SqlTokens> statementTokens = SqlTokens.scan(normalizedSql);
        if (!statementTokens.isEmpty()
                && (statementTokens.get(0).is("INSERT") || statementTokens.get(0).is("REPLACE"))) {
            return SqlInsert.parse(normalizedSql, catalog);
        }
        Statement statement = SqlSupport.parse(normalizedSql);
        if (statement instanceof Select) {
            return SqlQuery.from((Select) statement, catalog, pagination);
        }
        if (statement instanceof DescribeStatement) {
            return new SqlDescribe(SqlSupport.writeIndex(((DescribeStatement) statement).getTable(), catalog));
        }
        if (statement instanceof ShowColumnsStatement) {
            Table table = new Table(((ShowColumnsStatement) statement).getTableName());
            return new SqlDescribe(SqlSupport.writeIndex(table, catalog));
        }
        if (statement instanceof Update) {
            return SqlUpdate.from((Update) statement, catalog);
        }
        if (statement instanceof Delete) {
            return SqlDelete.from((Delete) statement, catalog);
        }
        throw new EsSqlException("Only SELECT, DESCRIBE, SHOW COLUMNS, UPDATE, INSERT and DELETE statements are supported");
    }

    private static SqlBatch parseBatch(String sql, String catalog, List<SqlTokens> tokens) throws SQLException {
        int end = tokens.size() - 1;
        if (tokens.get(end).is(";")) end--;
        if (end < 1 || !tokens.get(end).is("END")) {
            throw new EsSqlException("BEGIN block must end with END");
        }
        List<SqlCommand> commands = new ArrayList<>();
        int statementStart = tokens.get(0).end;
        for (int i = 1; i <= end; i++) {
            if (tokens.get(i).is("BEGIN")) {
                throw new EsSqlException("Nested BEGIN blocks are not supported");
            }
            if (!tokens.get(i).is(";")) continue;
            addBatchCommand(sql, statementStart, tokens.get(i).start, catalog, commands);
            if (i + 1 <= end) statementStart = tokens.get(i).end;
        }
        addBatchCommand(sql, statementStart, tokens.get(end).start, catalog, commands);
        if (commands.isEmpty()) {
            throw new EsSqlException("BEGIN block must contain at least one statement");
        }
        return new SqlBatch(commands);
    }

    private static void addBatchCommand(String sql, int start, int end, String catalog, List<SqlCommand> commands)
            throws SQLException {
        String text = sql.substring(start, end).trim();
        if (text.isEmpty()) {
            return;
        }
        SqlCommand command = parse(text, catalog);
        if (!(command instanceof SqlInsert) && !(command instanceof SqlUpdate) && !(command instanceof SqlDelete)) {
            throw new EsSqlException("BEGIN blocks support only INSERT, UPDATE and DELETE statements");
        }
        commands.add(command);
    }
}
