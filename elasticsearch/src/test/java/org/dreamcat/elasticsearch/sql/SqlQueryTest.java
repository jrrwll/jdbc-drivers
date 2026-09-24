package org.dreamcat.elasticsearch.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.sf.jsqlparser.statement.select.Select;
import org.dreamcat.common.json.JsonUtil;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
import java.time.Duration;
import java.time.Instant;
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
        String insensitiveGlob = "{\"wildcard\":{\"my_field\":{\"value\":\"val?\",\"case_insensitive\":true}}}";
        assertEquals(insensitiveGlob, whereJson(select + "LIKE~ 'val?'"));
        assertEquals(negation + insensitiveGlob + "]}}", whereJson(select + "NOT LIKE~ 'val?'"));

        assertEquals("{\"regexp\":{\"my_field\":\"a\\\\.b\"}}", whereJson(select + "RLIKE 'a\\.b'"));
    }

    @Test
    void translatesCaseInsensitiveRegexpPredicates() throws Exception {
        String select = "SELECT * FROM records WHERE name ";
        String regexp = "{\"regexp\":{\"name\":{\"value\":\"a\\\\.b\",\"case_insensitive\":true}}}";
        assertEquals(regexp, whereJson(select + "RLIKE~ 'a\\.b'"));
        assertEquals("{\"bool\":{\"must\":[{\"exists\":{\"field\":\"name\"}}],\"must_not\":[" + regexp + "]}}",
                whereJson(select + "NOT rlike /* modifier */ ~ 'a\\.b'"));
        assertThrows(SQLException.class, () -> whereJson(select + "RLIKE~ 'a.*' ESCAPE '/'"));
    }

    @Test
    void leavesInvalidPredicateSyntaxToTheSqlParser() {
        String select = "SELECT * FROM records WHERE name ";
        for (String predicate : Arrays.asList("LIKE ('dune-*', 'child?')", "NOT LIKE ('a*', 'b?')",
                ": ('dune-*', 'child?')",
                "RLIKE~ ('a.*', 'b.')", "NOT RLIKE~ ('a.*', 'b.')", "IN~ ()", "LIKE~ 42", "REGEX 'a.*'",
                "REGEX~ ('a.*', 'b.*')", "REGEXP 'a.*'")) {
            String sql = select + predicate;
            assertEquals(sql, SqlPredicates.normalize(sql));
            SQLException queryError = assertThrows(SQLException.class, () -> SqlQuery.parse(sql), sql);
            SQLException parserError = assertThrows(SQLException.class,
                    () -> SqlQuery.from((Select) SqlSupport.parse(sql), null, SqlPagination.parse(sql)), sql);
            assertEquals(parserError.getMessage(), queryError.getMessage(), sql);
            assertEquals(parserError.getSQLState(), queryError.getSQLState(), sql);
        }
        assertThrows(SQLException.class, () -> SqlQuery.parse(select + "LIKE~ \"a*\" RLIKE~ 'b.*'"));
    }

    @Test
    void preservesSqlTokensAroundExtendedPredicates() throws Exception {
        SqlQuery query = SqlQuery.parse("SELECT p.my_field FROM records p WHERE "
                + "(p.\"my_field\" LIKE~ 'O''Reilly.?' OR regex = 'LIKE~ (ignored)') "
                + "AND p.my_field LIKE 'old_%' ORDER BY p.my_field LIMIT 10");
        Map<String, Object> body = query.searchBody((field, kind) -> field + "." + kind);
        String dsl = JsonUtil.toJson(body.get("query"));
        assertTrue(dsl.contains("\"wildcard\":{\"my_field.keyword\":{\"value\":\"O'Reilly.?\""), dsl);
        assertTrue(dsl.contains("\"term\":{\"regex.keyword\":\"LIKE~ (ignored)\"}"), dsl);
        assertTrue(dsl.contains("\"wildcard\":{\"my_field.keyword\":\"old?*\"}"), dsl);
        assertEquals(10, body.get("size"));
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
    void omitsDefaultLimitAndPreservesDottedPaths() throws Exception {
        SqlQuery query = SqlQuery.parse("select user.name from records where user.name like 'A_%'");
        assertFalse(query.body.containsKey("size"));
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
        SqlQuery query = SqlQuery.parse("SELECT t.* FROM \"es-rd-test\".emp t", "es-rd-test");
        assertEquals("emp", query.index);
        assertTrue(query.allColumns);
        assertEquals(Boolean.TRUE, query.body.get("_source"));
        SqlQuery columns = SqlQuery.parse("select t._id, t.user.name from \"es-rd-test\".emp t "
                + "where t.user.name like 'A%' order by t.user.name desc", "es-rd-test");
        assertEquals(Arrays.asList("_id", "user.name"), columns.columns);
        assertEquals(Collections.singletonList("user.name"), columns.body.get("_source"));
        assertTrue(org.dreamcat.common.json.JsonUtil.toJson(columns.body).contains("\"user.name\":\"A*\""));
        assertEquals(Collections.singletonList(Collections.singletonMap("user.name", "desc")),
                columns.body.get("sort"));
        assertThrows(SQLException.class,
                () -> SqlQuery.parse("select t.* from \"other-cluster\".emp t", "es-rd-test"));
        assertThrows(SQLException.class, () -> SqlQuery.parse("select x.* from emp t", "es-rd-test"));
    }

    @Test
    void translatesMatchOptionsMultiMatchAndScoreProjection() throws Exception {
        SqlQuery match = SqlQuery.parse("SELECT author, name, SCORE() FROM library "
                + "WHERE MATCH(name, 'to the star', 'operator=OR;fuzziness=AUTO:1,5;minimum_should_match=1') "
                + "ORDER BY SCORE() DESC LIMIT 2");
        assertEquals(Arrays.asList("author", "name", "_score"), match.columns);
        assertEquals("SCORE()", match.columnLabels.get(2));
        assertEquals(true, match.body.get("track_scores"));
        assertEquals(JsonUtil.fromJsonObject("{\"match\":{\"name\":{\"query\":\"to the star\",\"operator\":\"OR\","
                + "\"fuzziness\":\"AUTO:1,5\",\"minimum_should_match\":\"1\"}}}"), match.body.get("query"));

        SqlQuery multi = SqlQuery.parse("SELECT SCORE() AS relevance FROM library l "
                + "WHERE MATCH('l.author^2,l.name^5', 'frank dune') ORDER BY relevance DESC");
        assertEquals(Collections.singletonList("relevance"), multi.columnLabels);
        assertEquals(JsonUtil.fromJsonObject("{\"multi_match\":{\"query\":\"frank dune\","
                + "\"fields\":[\"author^2\",\"name^5\"]}}"), multi.body.get("query"));
        assertEquals("[{\"_score\":\"desc\"}]", JsonUtil.toJson(multi.body.get("sort")));
    }

    @Test
    void validatesEveryMatchOptionAgainstItsQueryType() throws Exception {
        String single = "SELECT * FROM library WHERE MATCH(name, 'x', '";
        String multi = "SELECT * FROM library WHERE MATCH('author,name', 'x', '";
        assertTrue(whereJson(multi + "operator=OR;type=phrase')").contains("\"type\":\"phrase\""));
        assertMatchOptionError(single, "operator=OR;typo=1", "unsupported option: typo");
        assertMatchOptionError(single, "operator=OR;type=phrase", "unsupported option: type");
        assertMatchOptionError(multi, "operator=OR;unknown=1", "unsupported option: unknown");
        assertMatchOptionError(multi, "operator=OR;fields=name", "unsupported option: fields");
        assertMatchOptionError(single, "operator=OR; Operator=AND", "repeated option: operator");
        assertMatchOptionError(single, "operator=OR;;fuzziness=AUTO", "expected name=value option");
    }

    private static void assertMatchOptionError(String select, String options, String expected) {
        SQLSyntaxErrorException error = assertThrows(SQLSyntaxErrorException.class,
                () -> SqlQuery.parse(select + options + "')"));
        assertEquals("42000", error.getSQLState());
        assertTrue(error.getMessage().contains(expected), error.getMessage());
    }

    @Test
    void translatesNullOrderingAndSqlPatterns() throws Exception {
        SqlQuery query = SqlQuery.parse("SELECT name FROM library WHERE name LIKE 'Dune/%' ESCAPE '/' "
                + "AND name NOT RLIKE 'Child.* Dune' ORDER BY name ASC NULLS FIRST, author DESC NULLS LAST");
        Map<String, Object> resolved = query.searchBody((field, type) -> field + "." + type);
        assertEquals(JsonUtil.fromJsonObject("{\"bool\":{\"must\":[{\"wildcard\":{\"name.keyword\":\"Dune%\"}},"
                + "{\"bool\":{\"must\":[{\"exists\":{\"field\":\"name.keyword\"}}],"
                + "\"must_not\":[{\"regexp\":{\"name.keyword\":\"Child.* Dune\"}}]}}]}}"), resolved.get("query"));
        assertEquals("[{\"name\":{\"order\":\"asc\",\"missing\":\"_first\"}},"
                + "{\"author\":{\"order\":\"desc\",\"missing\":\"_last\"}}]", JsonUtil.toJson(resolved.get("sort")));
        assertThrows(SQLException.class,
                () -> SqlQuery.parse("SELECT * FROM library WHERE name LIKE 'Dune/' ESCAPE '/'"));
    }

    @Test
    void evaluatesNowAndCompoundIntervalsAgainstOneClockValue() throws Exception {
        SqlQuery query = SqlQuery.parse("SELECT ts FROM logs WHERE ts BETWEEN "
                + "NOW() - INTERVAL 7 DAYS AND NOW() + INTERVAL '1 2:03:04.123456789' DAY TO SECOND");
        Map<?, ?> range = (Map<?, ?>) ((Map<?, ?>) ((Map<?, ?>) query.body.get("query")).get("range")).get("ts");
        Instant start = Instant.parse((String) range.get("gte"));
        Instant end = Instant.parse((String) range.get("lte"));
        assertEquals(Duration.ofDays(8).plusHours(2).plusMinutes(3).plusSeconds(4).plusNanos(123456789),
                Duration.between(start, end));
        assertEquals("strict_date_optional_time_nanos", range.get("format"));
        assertEquals(query.body.get("query"), query.searchBody((field, type) -> field).get("query"));
        SqlQuery probes = SqlQuery.parse("SELECT NOW() AS today, NOW() - INTERVAL '1-2' YEAR TO MONTH AS prior");
        Instant today = ((java.sql.Timestamp) probes.probeRow.get("today")).toInstant();
        assertEquals(today.atZone(java.time.ZoneOffset.UTC).minusMonths(14).toInstant(),
                ((java.sql.Timestamp) probes.probeRow.get("prior")).toInstant());
        assertThrows(SQLException.class,
                () -> SqlQuery.parse("SELECT * FROM logs WHERE ts > NOW() - INTERVAL 1 WEEK"));
    }

    @Test
    void validatesMatchArgumentsAndPreservesOrdinaryText() throws Exception {
        SqlQuery query = SqlQuery.parse("select name from records where match(name, 'x') or name = 'MATCH(y, z)'");
        String dsl = org.dreamcat.common.json.JsonUtil.toJson(query.body.get("query"));
        assertTrue(dsl.contains("\"match\":{\"name\":\"x\"}"), dsl);
        assertTrue(dsl.contains("\"term\":{\"name\":\"MATCH(y, z)\"}"), dsl);
        assertThrows(SQLException.class, () -> SqlQuery.parse("select name from records where match(name)"));
        assertThrows(SQLException.class, () -> SqlQuery.parse("select name from records where match(name, 3)"));
        assertThrows(SQLException.class, () -> SqlQuery.parse("select name from records where match('', 'x')"));
    }

    @Test
    void translatesNegatedMatchAndPhrasePrefix() throws Exception {
        SqlQuery match = SqlQuery.parse("SELECT * FROM records r WHERE nOt mAtCh /* search */ (r.title, 'timeout')");
        assertEquals(JsonUtil.fromJsonObject("{\"bool\":{\"must_not\":[{\"match\":{\"title\":\"timeout\"}}]}}"),
                match.body.get("query"));

        SqlQuery prefix = SqlQuery.parse("SELECT * FROM records WHERE NOT (MATCH_PHRASE_PREFIX(title, 'time', 2))");
        assertEquals(JsonUtil.fromJsonObject("{\"bool\":{\"must_not\":["
                + "{\"match_phrase_prefix\":{\"title\":{\"query\":\"time\",\"slop\":2}}}]}}"), prefix.body.get("query"));
    }

    @Test
    void translatesPhrasePrefixWithoutSlop() throws Exception {
        SqlQuery query = SqlQuery.parse("SELECT * FROM records WHERE MATCH_PHRASE_PREFIX(title, 'connection time')");
        assertEquals(SqlSupport.map("match_phrase_prefix", SqlSupport.map("title", "connection time")),
                query.body.get("query"));
    }

    @Test
    void validatesPhraseSlop() throws Exception {
        SqlQuery query = SqlQuery.parse("SELECT * FROM records WHERE MATCH_PHRASE(title, 'connection timeout', 0)");
        assertEquals(JsonUtil.fromJsonObject("{\"match_phrase\":{\"title\":{\"query\":\"connection timeout\",\"slop\":0}}}"),
                query.body.get("query"));
        for (String function : Arrays.asList("MATCH_PHRASE", "MATCH_PHRASE_PREFIX")) {
            for (String slop : Arrays.asList("-1", "1.5", "'2'", "NULL", "2147483648", "18446744073709551616")) {
                String sql = "SELECT * FROM records WHERE " + function + "(title, 'connection time', " + slop + ")";
                assertThrows(SQLSyntaxErrorException.class, () -> SqlQuery.parse(sql), sql);
            }
        }
        assertThrows(SQLException.class,
                () -> SqlQuery.parse("SELECT * FROM records WHERE MATCH(title, 'connection', 1)"));
    }

    @Test
    void combinesNegatedTermsSetWithAndAndOr() throws Exception {
        SqlQuery query = SqlQuery.parse("SELECT * FROM records r WHERE r.score = 1 "
                + "AND NOT TERMS_SET(r.tagIds, r.score, '1', '2') OR r.score = 2");
        Map<String, Object> expected = JsonUtil.fromJsonObject("{\"bool\":{\"should\":["
                + "{\"bool\":{\"must\":[{\"term\":{\"score\":1}},{\"bool\":{\"must_not\":["
                + "{\"terms_set\":{\"tagIds\":{\"terms\":[\"1\",\"2\"],\"minimum_should_match_field\":\"score\"}}}"
                + "]}}]}},{\"term\":{\"score\":2}}],\"minimum_should_match\":1}}");
        assertEquals(expected, JsonUtil.fromJsonObject(JsonUtil.toJson(query.body.get("query"))));
    }

    @Test
    void rejectsInvalidTermsSetArguments() {
        for (String predicate : Arrays.asList("TERMS_SET(tagIds, 1)", "TERMS_SET('tagIds', 1, '1')",
                "TERMS_SET(tagIds, 0, '1')", "TERMS_SET(tagIds, -1, '1')", "TERMS_SET(tagIds, 1.5, '1')",
                "TERMS_SET(tagIds, 'score', '1')", "TERMS_SET(tagIds, 1, NULL)",
                "TERMS_SET(tagIds, 999999999999999999999999, '1')", "NOT TERMS_SET(tagIds, 2, '1', '1')")) {
            assertThrows(SQLException.class, () -> SqlQuery.parse("SELECT * FROM records WHERE " + predicate),
                    predicate);
        }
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
