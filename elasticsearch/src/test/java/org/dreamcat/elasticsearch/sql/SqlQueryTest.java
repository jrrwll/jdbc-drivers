package org.dreamcat.elasticsearch.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.dreamcat.common.json.JsonUtil;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

class SqlQueryTest {

    @Test
    void translatesNestedConditionsAndOptionalScoreMode() throws Exception {
        String sql = "SELECT r._id FROM records r WHERE NESTED(r.c_nested, "
                + "r.c_nested.a > 1 AND r.c_nested.b = 'Alice'";
        SqlQuery query = SqlQuery.parse(sql + ") ORDER BY SCORE() DESC");
        Map<String, Object> body = query.searchBody((field, type) -> field + "." + type);
        assertEquals("{\"nested\":{\"path\":\"c_nested\",\"query\":{\"bool\":{\"must\":["
                        + "{\"range\":{\"c_nested.a\":{\"gt\":1}}},{\"term\":{\"c_nested.b.keyword\":\"Alice\"}}]}}}}",
                JsonUtil.toJson(body.get("query")));
        for (String mode : Arrays.asList("avg", "max", "min", "sum", "none")) {
            String dsl = whereJson(sql + ", '" + mode + "')");
            assertTrue(dsl.endsWith(",\"score_mode\":\"" + mode + "\"}}"), dsl);
        }
        for (String mode : Arrays.asList("max", "'median'", "1")) {
            assertThrows(SQLSyntaxErrorException.class, () -> whereJson(sql + ", " + mode + ")"));
        }
    }

    @Test
    void translatesEqlLookupsInSqlWhereClauses() throws Exception {
        String select = "SELECT p.my_field FROM records p WHERE p.my_field ";
        String values = "(\"Value-1\", \"VALUE2\", \"VAL3\")";
        String terms = "{\"terms\":{\"my_field\":[\"Value-1\",\"VALUE2\",\"VAL3\"]}}";
        String insensitiveTerms = "{\"bool\":{\"should\":["
                + "{\"term\":{\"my_field\":{\"value\":\"Value-1\",\"case_insensitive\":true}}},"
                + "{\"term\":{\"my_field\":{\"value\":\"VALUE2\",\"case_insensitive\":true}}},"
                + "{\"term\":{\"my_field\":{\"value\":\"VAL3\",\"case_insensitive\":true}}}],"
                + "\"minimum_should_match\":1}}";
        String negation = "{\"bool\":{\"must\":[{\"exists\":{\"field\":\"my_field\"}}],\"must_not\":[";
        assertEquals(terms, whereJson(select + "IN " + values));
        assertEquals(negation + terms + "]}}", whereJson(select + "NOT IN " + values));
        assertEquals(insensitiveTerms, whereJson(select + "In /* modifier */ ~ " + values));
        assertEquals(negation + insensitiveTerms + "]}}", whereJson(select + "NOT IN~ " + values));
        assertEquals("{\"wildcard\":{\"my_field\":{\"value\":\"Val?\",\"case_insensitive\":true}}}",
                whereJson(select + ": (\"Val?\")"));

        String glob = whereJson(select + "LIKE (\"Value-*\", \"VALUE2\", \"VAL?\")");
        assertTrue(glob.contains("\"my_field\":\"Value-*\""), glob);
        assertTrue(glob.contains("\"my_field\":\"VAL?\""), glob);
        String insensitiveGlob = whereJson(select + "LIKE~ (\"value-*\", \"value2\", \"val?\")");
        assertTrue(insensitiveGlob.contains("\"value\":\"val?\",\"case_insensitive\":true"), insensitiveGlob);

        String regex = whereJson(select + "REGEX (\"[vV]alue-[0-9]\", \"VALUE[^2].?\", \"VAL3\")");
        assertTrue(regex.contains("\"regexp\":{\"my_field\":\"VALUE[^2].?\"}"), regex);
        String insensitiveRegex = whereJson(select + "REGEX~ (\"value-[0-9]\", \"value[^2].?\", \"val3\")");
        assertTrue(insensitiveRegex.contains("\"value\":\"value-[0-9]\",\"case_insensitive\":true"), insensitiveRegex);
        assertEquals("{\"regexp\":{\"my_field\":\"a\\\\.b\"}}", whereJson(select + "REGEX 'a\\.b'"));
    }

    @Test
    void preservesSqlTokensAroundExtendedPredicates() throws Exception {
        SqlQuery query = SqlQuery.parse("SELECT p.my_field FROM records p WHERE "
                + "(p.\"my_field\" REGEX~ ('O''Reilly.?', \"x)y\") OR regex = 'LIKE~ (ignored)') "
                + "AND p.my_field LIKE 'old_%' ORDER BY p.my_field LIMIT 10");
        Map<String, Object> body = query.searchBody((field, kind) -> field + "." + kind);
        String dsl = JsonUtil.toJson(body.get("query"));
        assertTrue(dsl.contains("\"regexp\":{\"my_field.keyword\":{\"value\":\"O'Reilly.?\""), dsl);
        assertTrue(dsl.contains("\"value\":\"x)y\""), dsl);
        assertTrue(dsl.contains("\"term\":{\"regex.keyword\":\"LIKE~ (ignored)\"}"), dsl);
        assertTrue(dsl.contains("\"wildcard\":{\"my_field.text\":\"old?*\"}"), dsl);
        assertEquals(10, body.get("size"));
        assertThrows(SQLSyntaxErrorException.class, () -> whereJson("SELECT * FROM records WHERE name IN~ ()"));
        assertThrows(SQLSyntaxErrorException.class, () -> whereJson("SELECT * FROM records WHERE name REGEX~ (42)"));
    }

    private static String whereJson(String sql) throws SQLException {
        return JsonUtil.toJson(SqlQuery.parse(sql).body.get("query"));
    }

    @Test
    void acceptsOnlyLiteralProbesWithoutFrom() throws Exception {
        assertTrue(SqlQuery.parse("select 1").isConnectionProbe());
        SqlQuery probe = SqlQuery.parse("select 2 as ping, 'ok' as status limit 1");
        assertTrue(probe.isConnectionProbe());
        assertEquals(Arrays.asList("ping", "status"), probe.columns);
        assertEquals(2L, probe.probeRow.get("ping"));
        assertEquals("ok", probe.probeRow.get("status"));
        assertThrows(SQLException.class, () -> SqlQuery.parse("select c"));
        assertThrows(SQLException.class, () -> SqlQuery.parse("select 1 where 1 = 1"));
        assertThrows(SQLException.class, () -> SqlQuery.parse("select 1 limit 0"));
    }

    @Test
    void translatesSampleQuery() throws Exception {
        SqlQuery query = SqlQuery.parse("select c1, c2, c3 from index_name where "
                + "(c1 = 1 and c5 not like 'prefix%') or "
                + "(c2 in ('x', 'y') and c3 between '2026-01-01' and '2026-02-01' and c4 >= 100) "
                + "order by ctime desc, id asc limit 50 offset 20");
        assertEquals("index_name", query.index);
        assertEquals(Arrays.asList("c1", "c2", "c3"), query.columns);
        assertEquals(50, query.body.get("size"));
        assertEquals(20, query.body.get("from"));
        assertEquals(Arrays.asList(Collections.singletonMap("ctime", "desc"), Collections.singletonMap("id", "asc")),
                query.body.get("sort"));

        String dsl = org.dreamcat.common.json.JsonUtil.toJson(query.body.get("query"));
        assertTrue(dsl.contains("\"minimum_should_match\":1"), dsl);
        assertTrue(dsl.contains("\"wildcard\":{\"c5\":\"prefix*\"}"), dsl);
        assertTrue(dsl.contains("\"terms\":{\"c2\":[\"x\",\"y\"]}"), dsl);
        assertTrue(dsl.contains("\"gte\":\"2026-01-01\""), dsl);
        assertTrue(dsl.contains("\"lte\":\"2026-02-01\""), dsl);
    }

    @Test
    void appliesDefaultLimitAndDottedPaths() throws Exception {
        SqlQuery query = SqlQuery.parse("select user.name from records where user.name like 'A_%'");
        assertEquals(500, query.body.get("size"));
        assertEquals(Collections.singletonList("user.name"), query.columns);
        assertTrue(org.dreamcat.common.json.JsonUtil.toJson(query.body).contains("\"user.name\":\"A?*\""));
        assertEquals(0, SqlQuery.parse("select * from records limit 0").body.get("size"));
        assertThrows(SQLException.class, () -> SqlQuery.parse("select * from records limit 2.5"));
        assertThrows(SQLException.class, () -> SqlQuery.parse("select * from records limit -1"));
        assertTrue(org.dreamcat.common.json.JsonUtil.toJson(
                        SqlQuery.parse("select c from records where active = true").body)
                .contains("\"active\":true"));
        assertEquals(-5L, ((Map<?, ?>) ((Map<?, ?>) SqlQuery.parse("select c from records where c = -5")
                .body.get("query")).get("term")).get("c"));
        assertTrue(org.dreamcat.common.json.JsonUtil.toJson(
                        SqlQuery.parse("select c from records where c like 'a*?%'").body)
                .contains("\"a\\\\*\\\\?*\""));
    }

    @Test
    void translatesTopAndScoreSort() throws Exception {
        SqlQuery query = SqlQuery.parse("SELECT TOP 2 first_name, last_name, emp_no FROM emp "
                + "ORDER BY sCoRe() DESC, emp_no ASC");
        assertEquals(2, query.body.get("size"));
        assertEquals(Arrays.asList("first_name", "last_name", "emp_no"), query.columns);
        assertEquals(Arrays.asList(Collections.singletonMap("_score", "desc"),
                Collections.singletonMap("emp_no", "asc")), query.body.get("sort"));

        SqlQuery wildcard = SqlQuery.parse("SELECT TOP 0 * FROM emp ORDER BY SCORE()");
        assertTrue(wildcard.allColumns);
        assertEquals(0, wildcard.body.get("size"));
        assertEquals(Collections.singletonList(Collections.singletonMap("_score", "asc")), wildcard.body.get("sort"));
    }

    @Test
    void rejectsIncompatibleTopClausesAndScoreArguments() {
        SQLException conflict = assertThrows(SQLException.class,
                () -> SqlQuery.parse("SELECT TOP 2 * FROM emp LIMIT 1"));
        assertTrue(conflict.getMessage().contains("TOP and LIMIT"));
        for (String count : Arrays.asList("-1", "2.5", "2147483648", "18446744073709551616", "2 PERCENT",
                "2 WITH TIES")) {
            assertThrows(SQLException.class, () -> SqlQuery.parse("SELECT TOP " + count + " * FROM emp"), count);
        }
        assertThrows(SQLException.class, () -> SqlQuery.parse(
                "SELECT TOP 2 * FROM emp WITH SCROLL export KEEP ALIVE '1m' BATCH SIZE 2"));
        assertThrows(SQLException.class, () -> SqlQuery.parse("SELECT * FROM emp ORDER BY SCORE(emp_no)"));
        assertThrows(SQLException.class, () -> SqlQuery.parse("SELECT * FROM emp ORDER BY SCORE(*)"));
    }

    @Test
    void supportsIdeaCatalogQualifiedAliasedSelect() throws Exception {
        SqlQuery query = SqlQuery.parse("SELECT t.* FROM \"es-rd-test\".talent_practice_info t", "es-rd-test");
        assertEquals("talent_practice_info", query.index);
        assertTrue(query.allColumns);
        assertEquals(Boolean.TRUE, query.body.get("_source"));
        SqlQuery columns = SqlQuery.parse("select t._id, t.user.name from \"es-rd-test\".talent_practice_info t "
                + "where t.user.name like 'A%' order by t.user.name desc", "es-rd-test");
        assertEquals(Arrays.asList("_id", "user.name"), columns.columns);
        assertEquals(Collections.singletonList("user.name"), columns.body.get("_source"));
        assertTrue(org.dreamcat.common.json.JsonUtil.toJson(columns.body).contains("\"user.name\":\"A*\""));
        assertEquals(Collections.singletonList(Collections.singletonMap("user.name", "desc")),
                columns.body.get("sort"));
        assertThrows(SQLException.class,
                () -> SqlQuery.parse("select t.* from \"other-cluster\".talent_practice_info t", "es-rd-test"));
        assertThrows(SQLException.class, () -> SqlQuery.parse("select x.* from talent_practice_info t", "es-rd-test"));
    }

    @Test
    void validatesMatchArgumentsAndPreservesOrdinaryText() throws Exception {
        SqlQuery query = SqlQuery.parse("select name from records where match(name, 'x') or name = 'MATCH(y, z)'");
        String dsl = org.dreamcat.common.json.JsonUtil.toJson(query.body.get("query"));
        assertTrue(dsl.contains("\"match\":{\"name\":\"x\"}"), dsl);
        assertTrue(dsl.contains("\"term\":{\"name\":\"MATCH(y, z)\"}"), dsl);
        assertThrows(SQLException.class, () -> SqlQuery.parse("select name from records where match(name)"));
        assertThrows(SQLException.class, () -> SqlQuery.parse("select name from records where match(name, 3)"));
        assertThrows(SQLException.class, () -> SqlQuery.parse("select name from records where match('name', 'x')"));
    }

    @Test
    void translatesCaseThresholdToMinimumShouldMatch() throws Exception {
        SqlQuery query = SqlQuery.parse("select * from records where ("
                + "CASE WHEN c_text1.keyword = 'v1' THEN 1 ELSE 0 END + "
                + "CASE WHEN c_keyword2 = 'v2' THEN 1 ELSE 0 END + "
                + "CASE WHEN c_text3.keyword = 'v3' THEN 1 ELSE 0 END) >= 2");
        Map<String, Object> expected = new LinkedHashMap<>();
        expected.put("minimum_should_match", 2);
        expected.put("should", Arrays.asList(
                SqlSupport.map("term", SqlSupport.map("c_text1.keyword", "v1")),
                SqlSupport.map("term", SqlSupport.map("c_keyword2", "v2")),
                SqlSupport.map("term", SqlSupport.map("c_text3.keyword", "v3"))));
        assertEquals(SqlSupport.map("bool", expected), query.body.get("query"));
    }

    @Test
    void combinesCaseThresholdWithExistingPredicatesAndFieldResolution() throws Exception {
        SqlQuery query = SqlQuery.parse("select count(*) from records t where t.active = true and ("
                + "CASE WHEN t.name = 'alice' THEN 1 ELSE 0 END + "
                + "CASE WHEN t.score > 5 AND t.deleted IS NULL THEN 1 ELSE 0 END) >= 1");
        Map<String, Object> body = query.searchBody((field, type) -> "name".equals(field) ? "name.keyword" : field);
        Map<?, ?> outer = (Map<?, ?>) ((Map<?, ?>) body.get("query")).get("bool");
        List<?> must = (List<?>) outer.get("must");
        assertEquals(SqlSupport.map("term", SqlSupport.map("active", true)), must.get(0));
        Map<?, ?> threshold = (Map<?, ?>) ((Map<?, ?>) must.get(1)).get("bool");
        assertEquals(1, threshold.get("minimum_should_match"));
        Map<String, Object> range = SqlSupport.map("range", SqlSupport.map("score", SqlSupport.map("gt", 5L)));
        Map<String, Object> missing = SqlSupport.map("bool", SqlSupport.map("must_not",
                Collections.singletonList(SqlSupport.map("exists", SqlSupport.map("field", "deleted")))));
        assertEquals(Arrays.asList(SqlSupport.map("term", SqlSupport.map("name.keyword", "alice")),
                        SqlSupport.map("bool", SqlSupport.map("must", Arrays.asList(range, missing)))),
                threshold.get("should"));
    }

    @Test
    void rejectsCaseThresholdOutsideTheSupportedRange() {
        String sql = "select * from records where (CASE WHEN active = true THEN 1 ELSE 0 END) >= ";
        for (String threshold : new String[]{"0", "-2", "1", "2"}) {
            SQLSyntaxErrorException error = assertThrows(SQLSyntaxErrorException.class,
                    () -> SqlQuery.parse(sql + threshold), threshold);
            assertTrue(error.getMessage().contains("1 <= n < x"), error.getMessage());
            assertTrue(error.getMessage().contains("x is the number of CASE items (1)"), error.getMessage());
        }
    }

    @Test
    void explainsSupportedSyntaxForInvalidCaseThresholds() {
        String[] conditions = {
                "(CASE WHEN a = 1 THEN 2 ELSE 0 END) >= 1",
                "(CASE WHEN a = 1 THEN 1 ELSE 1 END) >= 1",
                "(CASE WHEN a = 1 THEN 1.0 ELSE 0 END) >= 1",
                "(CASE WHEN a = 1 THEN 1 END) >= 1",
                "(CASE WHEN a = 1 THEN 1 WHEN b = 2 THEN 1 ELSE 0 END) >= 1",
                "(CASE a WHEN 1 THEN 1 ELSE 0 END) >= 1",
                "(CASE WHEN a = 1 THEN 1 ELSE 0 END + 2) >= 1",
                "(CASE WHEN a = 1 THEN 1 ELSE 0 END) >= 1.5",
                "(CASE WHEN a = 1 THEN 1 ELSE 0 END) > 1"
        };
        for (String condition : conditions) {
            SQLSyntaxErrorException error = assertThrows(SQLSyntaxErrorException.class,
                    () -> SqlQuery.parse("select * from records where " + condition), condition);
            assertEquals("42000", error.getSQLState());
            assertTrue(error.getMessage().contains("CASE WHEN <condition> THEN 1 ELSE 0 END"), error.getMessage());
            assertTrue(error.getMessage().contains(") >= <integer n>"), error.getMessage());
        }
    }

    @Test
    void rejectsUnsupportedSql() {
        String[] examples = {
                "select count(score) from records",
                "select count(distinct 1) from records",
                "select score, count(*) from records",
                "select a from records join other on records.id = other.id",
                "select distinct a from records",
                "select a from records group by a",
                "select a from records union select a from other",
                "select a from records where a in (select a from other)",
                "select a + 1 from records",
                "with q as (select a from records) select a from q",
                "select a from records for update",
                "select a from records; delete from records",
                "delete from records"
        };
        for (String sql : examples) {
            assertThrows(SQLException.class, () -> SqlQuery.parse(sql), sql);
        }
    }
}
