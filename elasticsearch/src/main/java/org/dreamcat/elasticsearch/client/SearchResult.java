package org.dreamcat.elasticsearch.client;

import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

public final class SearchResult {

    public final List<String> columns;
    public final List<String> columnLabels;
    public final List<Map<String, Object>> rows;
    public final Map<String, ColumnType> columnTypes;

    public SearchResult(List<String> columns, List<Map<String, Object>> rows) {
        this(columns, rows, Collections.emptyMap());
    }

    public SearchResult(List<String> columns, List<Map<String, Object>> rows, Map<String, ColumnType> columnTypes) {
        this(columns, columns, rows, columnTypes);
    }

    public SearchResult(List<String> columns, List<String> columnLabels, List<Map<String, Object>> rows,
            Map<String, ColumnType> columnTypes) {
        this.columns = new ArrayList<>(columns);
        this.columnLabels = new ArrayList<>(columnLabels);
        this.rows = rows;
        this.columnTypes = columnTypes;
    }

    public enum ColumnType {
        COUNT(Types.BIGINT, "BIGINT", Long.class, false),
        SCORE(Types.DOUBLE, "DOUBLE", Double.class, true),
        SOURCE(Types.LONGVARCHAR, "json", String.class, true);

        public final int jdbcType;
        public final String typeName;
        public final Class<?> javaType;
        public final boolean nullable;

        ColumnType(int jdbcType, String typeName, Class<?> javaType, boolean nullable) {
            this.jdbcType = jdbcType;
            this.typeName = typeName;
            this.javaType = javaType;
            this.nullable = nullable;
        }
    }
}
