package org.dreamcat.elasticsearch.client;

import org.dreamcat.elasticsearch.sql.SqlQuery;

import org.dreamcat.elasticsearch.exception.EsServerException;

import java.sql.SQLException;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

public final class EsFieldResolver implements SqlQuery.FieldResolver {

    private final EsMappingCache cache;
    private final String index;
    private final String indexExpression;
    private Map<String, Object> mappings;
    private Map<?, ?> properties;
    private String warning;

    EsFieldResolver(EsMappingCache cache, String index, String indexExpression) {
        this.cache = cache;
        this.index = index;
        this.indexExpression = indexExpression;
    }

    @Override
    public String resolve(String field, String type) throws SQLException {
        return resolve(field, type, definition -> type.equals(definition.get("type"))
                && !Boolean.FALSE.equals(definition.get("index")), false);
    }

    @Override
    public String resolveSort(String field) throws SQLException {
        return resolve(field, "keyword", definition -> "keyword".equals(definition.get("type"))
                && !Boolean.FALSE.equals(definition.get("doc_values")), true);
    }

    Set<String> mappedIndices() throws SQLException {
        return mappings().keySet();
    }

    boolean usesFields(String field) throws SQLException {
        Map<?, ?> properties = properties();
        return "alias".equals(fieldDefinition(properties, field).get("type")) || isMultiField(properties, field);
    }

    SearchResult.ColumnType columnType(String field) throws SQLException {
        String type = mappingType(resolvedDefinition(properties(), field));
        return type == null ? null : SearchResult.ColumnType.fromMapping(type);
    }

    String warning() {
        return warning;
    }

    void loadSnapshot() throws SQLException {
        mappings();
    }

    Set<String> sourceDateFields() throws SQLException {
        Set<String> fields = new LinkedHashSet<>();
        addSourceDateFields(properties(), "", fields);
        return fields;
    }

    private static void addSourceDateFields(Map<?, ?> properties, String prefix, Set<String> fields) {
        for (Map.Entry<?, ?> entry : properties.entrySet()) {
            String field = prefix + entry.getKey();
            Map<?, ?> definition = asMap(entry.getValue());
            String type = mappingType(definition);
            if ("date".equals(type) || "date_nanos".equals(type)) {
                fields.add(field);
            } else if ("object".equals(type)) {
                addSourceDateFields(asMap(definition.get("properties")), field + ".", fields);
            }
        }
    }

    private String resolve(String field, String preferredName, Predicate<Map<?, ?>> accepts, boolean sort)
            throws SQLException {
        if ("_id".equals(field) || "_index".equals(field) || "_source".equals(field)
                || "_score".equals(field) || "_doc".equals(field)) {
            return field;
        }
        Map<?, ?> properties = properties();
        String target = aliasTarget(properties, field);
        Map<?, ?> definition = fieldDefinition(properties, target);
        Object fieldType = definition.get("type");
        if (sort && !"text".equals(fieldType) && !"keyword".equals(fieldType)) {
            return field;
        }
        String candidate = resolveField(target, definition, preferredName, accepts);
        return candidate.equals(target) ? field : candidate;
    }

    private Map<?, ?> properties() throws SQLException {
        if (properties == null) {
            Object lastMapping = null;
            // The cache preserves the order of the _mapping response.
            for (Object mapping : mappings().values()) {
                lastMapping = mapping;
            }
            properties = properties(lastMapping);
        }
        return properties;
    }

    private Map<String, Object> mappings() throws SQLException {
        if (mappings == null) {
            mappings = loadMappings();
        }
        return mappings;
    }

    private Map<String, Object> loadMappings() throws SQLException {
        try {
            return cache.get(indexExpression, index);
        } catch (EsServerException exception) {
            if (exception.getStatusCode() == 401 || exception.getStatusCode() == 403) {
                warning = "Cannot read Elasticsearch mapping for " + index + " (HTTP " + exception.getStatusCode()
                        + "); queries use original fields and infer column types from results";
                return Collections.emptyMap();
            }
            throw exception;
        }
    }

    public static Map<?, ?> properties(Object mapping) {
        return asMap(asMap(asMap(mapping).get("mappings")).get("properties"));
    }

    private static boolean isMultiField(Map<?, ?> properties, String field) {
        int dot = field.lastIndexOf('.');
        if (dot < 0) {
            return false;
        }
        Map<?, ?> parent = fieldDefinition(properties, field.substring(0, dot));
        return asMap(parent.get("fields")).containsKey(field.substring(dot + 1));
    }

    public static Map<?, ?> resolvedDefinition(Map<?, ?> properties, String field) throws SQLException {
        return fieldDefinition(properties, aliasTarget(properties, field));
    }

    public static String mappingType(Map<?, ?> definition) {
        Object type = definition.get("type");
        return type instanceof String ? (String) type : definition.containsKey("properties") ? "object" : null;
    }

    private static String aliasTarget(Map<?, ?> properties, String field) throws SQLException {
        Set<String> visited = null;
        String target = field;
        Map<?, ?> definition = fieldDefinition(properties, target);
        while ("alias".equals(definition.get("type")) && definition.get("path") instanceof String) {
            if (visited == null) {
                visited = new HashSet<>();
            }
            if (!visited.add(target)) {
                throw new SQLException("Cyclic mapping alias for field " + field);
            }
            target = (String) definition.get("path");
            definition = fieldDefinition(properties, target);
        }
        return target;
    }

    private static Map<?, ?> fieldDefinition(Map<?, ?> properties, String path) {
        if (properties.isEmpty()) {
            return Collections.emptyMap();
        }
        Map<?, ?> definition = asMap(properties.get(path));
        int dot = path.indexOf('.');
        if (!definition.isEmpty() || dot < 0) {
            return definition;
        }
        Map<?, ?> parent = asMap(properties.get(path.substring(0, dot)));
        String child = path.substring(dot + 1);
        definition = fieldDefinition(asMap(parent.get("properties")), child);
        return definition.isEmpty() ? fieldDefinition(asMap(parent.get("fields")), child) : definition;
    }

    private static String resolveField(String field, Map<?, ?> definition, String preferredName,
            Predicate<Map<?, ?>> accepts) {
        if (accepts.test(definition)) {
            return field;
        }
        Map<?, ?> subfields = asMap(definition.get("fields"));
        if (accepts.test(asMap(subfields.get(preferredName)))) {
            return field + "." + preferredName;
        }
        String selected = null;
        for (Map.Entry<?, ?> subfield : subfields.entrySet()) {
            if (!(subfield.getKey() instanceof String) || !accepts.test(asMap(subfield.getValue()))) {
                continue;
            }
            String name = (String) subfield.getKey();
            if (selected == null || name.compareTo(selected) < 0) {
                selected = name;
            }
        }
        return selected == null ? field : field + "." + selected;
    }

    private static Map<?, ?> asMap(Object value) {
        return value instanceof Map ? (Map<?, ?>) value : Collections.emptyMap();
    }
}
