package org.dreamcat.elasticsearch.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
