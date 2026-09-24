package org.dreamcat.elasticsearch.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.dreamcat.common.json.JsonUtil;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.Collections;

class SqlDeleteTest {

    @Test
    void usesSingleIdEqualityForDocumentDeleteAndOtherPredicatesForDeleteByQuery() throws Exception {
        assertEquals("42", parse("delete from records where _id = 42").id);
        assertEquals("a", parse("delete from records where 'a' = _id").id);
        assertTrue(parse("delete from records where _id in ('a')").id == null);
        assertTrue(parse("delete from records where _id in ('a', 'b')").id == null);
        assertTrue(parse("delete from records where _id = 'a' or _id = 'b'").id == null);
        assertTrue(parse("delete from records where _id = 'a' and _id = 'b'").id == null);
        assertEquals("{\"terms\":{\"_id\":[\"a\",\"b\"]}}",
                JsonUtil.toJson(parse("delete from records where _id in ('a', 'b')").query));
    }

    @Test
    void recordsIgnoredConjunctiveEqualitiesAndResolvesAliases() throws Exception {
        SqlDelete delete = (SqlDelete) SqlCommands.parse("delete from \"test-cluster\".\"records\" t "
                + "where t.\"_id\" = 'a' and (t.score = 1 and t.active = false)", "test-cluster");
        assertEquals("records", delete.index);
        assertEquals("a", delete.id);
        assertEquals(Arrays.asList("t.score = 1", "t.active = false"), delete.ignoredConditions);
        SqlDelete idList = parse("delete from records where _id in ('a', 'b') and score = 1");
        assertTrue(idList.id == null);
        assertEquals("{\"bool\":{\"must\":[{\"terms\":{\"_id\":[\"a\",\"b\"]}},"
                + "{\"term\":{\"score\":1}}]}}", JsonUtil.toJson(idList.query));
        assertTrue(parse("delete from records where records._id = 'a'").ignoredConditions.isEmpty());
    }

    @Test
    void idPredicatesTakePrecedenceAndWarnAboutIgnoredConditions() throws Exception {
        SqlDelete delete = parse("delete from records where _id = 'a' and score > 1 and status in ('old', 'new')");
        assertEquals("a", delete.id);
        assertTrue(delete.query == null);
        assertEquals(Arrays.asList("score > 1", "status IN ('old', 'new')"), delete.ignoredConditions);
        assertTrue(parse("delete from records where _id = 'a' or score = 1 or _id = 'b'").query != null);
        assertTrue(parse("delete from records where _id = 'a' and _id = 'b'").query != null);
        assertEquals("a", parse("delete from records where _id = 'a' and _id > 'z'").id);
        for (String condition : Arrays.asList("_id = null", "_id = other", "_id = ''", "_id in ('a', null)",
                "_id in ('a', other)", "_id in ()")) {
            assertThrows(SQLException.class, () -> parse("delete from records where " + condition), condition);
        }
    }

    @Test
    void compilesDeletesWithoutIdPredicatesToDeleteByQuery() throws Exception {
        SqlDelete byCondition = parse("delete from records r where r.score >= 10 and r.status = 'old'");
        assertTrue(byCondition.id == null);
        assertEquals("{\"bool\":{\"must\":["
                + "{\"range\":{\"score\":{\"gte\":10}}},"
                + "{\"term\":{\"status\":\"old\"}}]}}", JsonUtil.toJson(byCondition.query));
        SqlDelete all = parse("delete from records");
        assertEquals(Collections.singletonMap("match_all", Collections.emptyMap()), all.query);
    }

    @Test
    void rejectsMissingIdsAndUnsupportedStatements() {
        String[] examples = {
                "delete from records where _id = 'a' order by score",
                "delete from records where _id = 'a' limit 1",
                "delete from records where _id = 'a' returning _id",
                "delete t from records t where t._id = 'a'",
                "delete from records using other where records._id = 'a'",
                "delete from records t join other o on t._id = o._id where t._id = 'a'",
                "delete from \"other-cluster\".records where _id = 'a'",
                "delete from \"../records\" where _id = 'a'",
                "delete from records where _id = 'a'; delete from records"
        };
        for (String sql : examples) {
            assertThrows(SQLException.class, () -> parse(sql), sql);
        }
    }

    private static SqlDelete parse(String sql) throws SQLException {
        return (SqlDelete) SqlCommands.parse(sql, null);
    }
}
