package org.dreamcat.elasticsearch.client;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;

public final class SearchResult {

    public final List<String> columns;
    public final List<String> columnLabels;
    public final List<Map<String, Object>> rows;
    public final Map<String, ColumnType> columnTypes;
    public final String warning;
    private final List<List<Object>> sortValues;

    public SearchResult(List<String> columns, List<Map<String, Object>> rows) {
        this(columns, rows, Collections.emptyMap());
    }

    public SearchResult(List<String> columns, List<Map<String, Object>> rows, Map<String, ColumnType> columnTypes) {
        this(columns, columns, rows, columnTypes);
    }

    public SearchResult(List<String> columns, List<String> columnLabels, List<Map<String, Object>> rows,
            Map<String, ColumnType> columnTypes) {
        this(columns, columnLabels, rows, columnTypes, Collections.emptyList());
    }

    SearchResult(List<String> columns, List<String> columnLabels, List<Map<String, Object>> rows,
            Map<String, ColumnType> columnTypes, List<List<Object>> sortValues) {
        this(columns, columnLabels, rows, columnTypes, sortValues, null);
    }

    SearchResult(List<String> columns, List<String> columnLabels, List<Map<String, Object>> rows,
            Map<String, ColumnType> columnTypes, List<List<Object>> sortValues, String warning) {
        this.columns = new ArrayList<>(columns);
        this.columnLabels = new ArrayList<>(columnLabels);
        this.rows = rows;
        this.columnTypes = columnTypes;
        this.sortValues = sortValues;
        this.warning = warning;
    }

    public List<Object> lastSortValues() {
        return sortValues.isEmpty() ? Collections.emptyList() : sortValues.get(sortValues.size() - 1);
    }

    public SearchResult limitRows(int limit) {
        return new SearchResult(columns, columnLabels, new ArrayList<>(rows.subList(0, limit)), columnTypes,
                sortValues.isEmpty() ? sortValues : new ArrayList<>(sortValues.subList(0, limit)), warning);
    }

    SearchResult withWarning(String message) {
        return message == null ? this : new SearchResult(columns, columnLabels, rows, columnTypes, sortValues, message);
    }

    public enum ColumnType {
        COUNT(Types.BIGINT, "BIGINT", Long.class, false, 19, true),
        SCORE(Types.DOUBLE, "DOUBLE", Double.class, true, 15, true),
        SOURCE(Types.LONGVARCHAR, "json", String.class, true, 0, false),
        BOOLEAN(Types.BOOLEAN, "boolean", Boolean.class, true, 1, false),
        BYTE(Types.TINYINT, "byte", Byte.class, true, 3, true),
        SHORT(Types.SMALLINT, "short", Short.class, true, 5, true),
        INTEGER(Types.INTEGER, "integer", Integer.class, true, 10, true),
        LONG(Types.BIGINT, "long", Long.class, true, 19, true),
        UNSIGNED_LONG(Types.BIGINT, "unsigned_long", BigInteger.class, true, 20, false),
        DOUBLE(Types.DOUBLE, "double", Double.class, true, 15, true),
        FLOAT(Types.REAL, "float", Float.class, true, 7, true),
        HALF_FLOAT(Types.FLOAT, "half_float", Double.class, true, 3, true),
        SCALED_FLOAT(Types.FLOAT, "scaled_float", Double.class, true, 15, true),
        KEYWORD(Types.VARCHAR, "keyword", String.class, true, 32766, false),
        TEXT(Types.VARCHAR, "text", String.class, true, Integer.MAX_VALUE, false),
        BINARY(Types.VARBINARY, "binary", byte[].class, true, Integer.MAX_VALUE, false),
        DATETIME(Types.TIMESTAMP, "datetime", Timestamp.class, true, 34, true),
        IP(Types.VARCHAR, "ip", String.class, true, 39, false),
        VERSION(Types.VARCHAR, "version", String.class, true, 32766, false),
        OBJECT(Types.STRUCT, "object", Map.class, true, 0, false),
        NESTED(Types.STRUCT, "nested", List.class, true, 0, false),
        UNSUPPORTED(Types.OTHER, "unsupported", Object.class, true, 0, false);

        public final int jdbcType;
        public final String typeName;
        public final Class<?> javaType;
        public final boolean nullable;
        public final int precision;
        public final boolean signed;

        ColumnType(int jdbcType, String typeName, Class<?> javaType, boolean nullable, int precision, boolean signed) {
            this.jdbcType = jdbcType;
            this.typeName = typeName;
            this.javaType = javaType;
            this.nullable = nullable;
            this.precision = precision;
            this.signed = signed;
        }

        public static ColumnType fromMapping(String type) {
            switch (type) {
                case "boolean":
                    return BOOLEAN;
                case "byte":
                    return BYTE;
                case "short":
                    return SHORT;
                case "integer":
                    return INTEGER;
                case "long":
                    return LONG;
                case "unsigned_long":
                    return UNSIGNED_LONG;
                case "double":
                    return DOUBLE;
                case "float":
                    return FLOAT;
                case "half_float":
                    return HALF_FLOAT;
                case "scaled_float":
                    return SCALED_FLOAT;
                case "keyword":
                case "constant_keyword":
                case "wildcard":
                    return KEYWORD;
                case "text":
                    return TEXT;
                case "binary":
                    return BINARY;
                case "date":
                case "date_nanos":
                    return DATETIME;
                case "ip":
                    return IP;
                case "version":
                    return VERSION;
                case "object":
                    return OBJECT;
                case "nested":
                    return NESTED;
                default:
                    return UNSUPPORTED;
            }
        }

        Object convert(Object value, String field) throws SQLException {
            if (value == null || this == OBJECT || this == NESTED || this == UNSUPPORTED
                    || this != UNSIGNED_LONG && javaType.isInstance(value)) {
                return value;
            }
            if (value instanceof List) {
                List<Object> converted = new ArrayList<>();
                for (Object element : (List<?>) value) {
                    converted.add(convert(element, field));
                }
                return converted;
            }
            try {
                return convertScalar(value);
            } catch (RuntimeException error) {
                throw new SQLException("Cannot convert Elasticsearch field " + field + " to " + typeName, "22000",
                        error);
            }
        }

        private Object convertScalar(Object value) {
            String text = String.valueOf(value);
            switch (this) {
                case BYTE:
                    return new BigDecimal(text).byteValueExact();
                case SHORT:
                    return new BigDecimal(text).shortValueExact();
                case INTEGER:
                    return new BigDecimal(text).intValueExact();
                case LONG:
                    return new BigDecimal(text).longValueExact();
                case UNSIGNED_LONG:
                    BigInteger unsigned = new BigDecimal(text).toBigIntegerExact();
                    if (unsigned.signum() < 0 || unsigned.bitLength() > 64) {
                        throw new ArithmeticException("Out of range for unsigned_long");
                    }
                    return unsigned;
                case FLOAT:
                    return Float.valueOf(text);
                case DOUBLE:
                case HALF_FLOAT:
                case SCALED_FLOAT:
                    return Double.valueOf(text);
                case BOOLEAN:
                    if ("false".equals(text) || text.isEmpty()) {
                        return false;
                    }
                    if ("true".equals(text)) {
                        return true;
                    }
                    throw new IllegalArgumentException("Invalid boolean");
                case KEYWORD:
                case TEXT:
                case IP:
                case VERSION:
                    return text;
                case BINARY:
                    return value instanceof byte[] ? value : Base64.getDecoder().decode(text);
                case DATETIME:
                    return timestamp(value, text);
                default:
                    return value;
            }
        }

        private static Timestamp timestamp(Object value, String text) {
            if (value instanceof Number || text.matches("-?[0-9]+")) {
                return Timestamp.from(Instant.ofEpochMilli(new BigDecimal(text).longValueExact()));
            }
            if (text.length() == 10) {
                return Timestamp.from(LocalDate.parse(text).atStartOfDay().toInstant(ZoneOffset.UTC));
            }
            return Timestamp.from(OffsetDateTime.parse(text).toInstant());
        }
    }
}
