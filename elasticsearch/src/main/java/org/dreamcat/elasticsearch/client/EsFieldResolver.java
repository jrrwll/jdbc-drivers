package org.dreamcat.elasticsearch.client;

import org.dreamcat.elasticsearch.sql.SqlQuery;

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
    private Map<String, Object> mappings;
    private String warning;

    EsFieldResolver(EsMappingCache cache, String index) {
        this.cache = cache;
        this.index = index;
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

    boolean usesFields(String field) throws SQLException {
        for (Object mapping : mappings().values()) {
            Map<?, ?> properties = properties(mapping);
            if ("alias".equals(fieldDefinition(properties, field).get("type")) || isMultiField(properties, field)) {
                return true;
            }
        }
        return false;
    }

    SearchResult.ColumnType columnType(String field) throws SQLException {
        String type = null;
        for (Object mapping : mappings().values()) {
            Map<?, ?> properties = properties(mapping);
            String definitionType = mappingType(resolvedDefinition(properties, field));
            if (definitionType == null) {
                continue;
            }
            if (type != null && !type.equals(definitionType)) {
                throw typeConflict(field, type, definitionType);
            }
            type = definitionType;
        }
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
        for (Object mapping : mappings().values()) {
            addSourceDateFields(properties(mapping), "", fields);
        }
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
        String resolved = null;
        String resolvedType = null;
        for (Object mapping : mappings().values()) {
            Map<?, ?> properties = properties(mapping);
            String target = aliasTarget(properties, field);
            Map<?, ?> definition = fieldDefinition(properties, target);
            if (definition.isEmpty()) {
                continue;
            }
            Object fieldType = definition.get("type");
            String candidate = sort && !"text".equals(fieldType) && !"keyword".equals(fieldType)
                    ? target : resolveField(target, definition, preferredName, accepts);
            String candidateType = mappingType(fieldDefinition(properties, candidate));
            String resolvedPath = candidate.equals(target) ? field : candidate;
            if (resolved != null && !resolved.equals(resolvedPath)) {
                throw conflict(field, preferredName);
            }
            if (resolvedType != null && candidateType != null && !resolvedType.equals(candidateType)) {
                throw typeConflict(field, resolvedType, candidateType);
            }
            if (candidateType != null) {
                resolvedType = candidateType;
            }
            resolved = resolvedPath;
        }
        return resolved == null ? field : resolved;
    }

    private SQLException conflict(String field, String type) {
        return new SQLException("Conflicting " + type + " mappings for field " + field + " in " + index);
    }

    private SQLException typeConflict(String field, String firstType, String secondType) {
        return new SQLException("Conflicting mapping types for field " + field + " in " + index
                + ": " + firstType + " and " + secondType);
    }

    private Map<String, Object> mappings() throws SQLException {
        if (mappings == null) {
            mappings = loadMappings();
        }
        return mappings;
    }

    private Map<String, Object> loadMappings() throws SQLException {
        try {
            return cache.get(index);
        } catch (SQLException exception) {
            if (exception.getErrorCode() == 401 || exception.getErrorCode() == 403) {
                warning = "Cannot read Elasticsearch mapping for " + index + " (HTTP " + exception.getErrorCode()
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
