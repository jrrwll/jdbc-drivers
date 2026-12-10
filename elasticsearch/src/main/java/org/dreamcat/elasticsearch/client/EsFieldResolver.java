package org.dreamcat.elasticsearch.client;

import org.dreamcat.elasticsearch.sql.SqlQuery;

import java.sql.SQLException;
import java.util.Collections;
import java.util.Map;
import java.util.function.Predicate;

final class EsFieldResolver implements SqlQuery.FieldResolver {

    private final EsHttpClient http;
    private final String index;
    private Map<String, Object> mappings;

    EsFieldResolver(EsHttpClient http, String index) {
        this.http = http;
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

    boolean isMultiField(String field) throws SQLException {
        if (field.indexOf('.') < 0) {
            return false;
        }
        for (Object mapping : mappings().values()) {
            if (isMultiField(properties(mapping), field)) {
                return true;
            }
        }
        return false;
    }

    private String resolve(String field, String preferredName, Predicate<Map<?, ?>> accepts, boolean sort)
            throws SQLException {
        if ("_id".equals(field) || "_index".equals(field) || "_source".equals(field)
                || "_score".equals(field) || "_doc".equals(field)) {
            return field;
        }
        String resolved = null;
        for (Object mapping : mappings().values()) {
            Map<?, ?> properties = properties(mapping);
            Map<?, ?> definition = fieldDefinition(properties, field);
            if (definition.isEmpty() && !isMultiField(properties, field)) {
                continue;
            }
            Object fieldType = definition.get("type");
            String candidate = sort && !"text".equals(fieldType) && !"keyword".equals(fieldType)
                    ? field : resolveField(field, definition, preferredName, accepts);
            if (resolved != null && !resolved.equals(candidate)) {
                throw conflict(field, preferredName);
            }
            resolved = candidate;
        }
        return resolved == null ? field : resolved;
    }

    private SQLException conflict(String field, String type) {
        return new SQLException("Conflicting " + type + " mappings for field " + field + " in " + index);
    }

    private Map<String, Object> mappings() throws SQLException {
        if (mappings == null) {
            mappings = loadMappings();
        }
        return mappings;
    }

    private Map<String, Object> loadMappings() throws SQLException {
        try {
            return EsSearchClient.responseObject(http.get("/" + index + "/_mapping"));
        } catch (SQLException exception) {
            if (exception.getErrorCode() == 401 || exception.getErrorCode() == 403) {
                return Collections.emptyMap();
            }
            throw exception;
        }
    }

    private static Map<?, ?> properties(Object mapping) {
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

    private static Map<?, ?> fieldDefinition(Map<?, ?> properties, String path) {
        while (!properties.isEmpty()) {
            Object definition = properties.get(path);
            if (definition instanceof Map) {
                return (Map<?, ?>) definition;
            }
            int dot = path.indexOf('.');
            if (dot < 0) {
                break;
            }
            properties = asMap(asMap(properties.get(path.substring(0, dot))).get("properties"));
            path = path.substring(dot + 1);
        }
        return Collections.emptyMap();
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
