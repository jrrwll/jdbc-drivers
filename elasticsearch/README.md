# Elasticsearch JDBC Driver

[简体中文](README_zh.md)

Run SQL against Elasticsearch indices through the HTTP APIs. The driver uses its own SQL dialect, not the Elasticsearch `/_sql` API. The driver has been tested primarily against Elasticsearch 7.x. Compatibility with other versions has not been fully verified.

## Connect

- URL: `jdbc:es://localhost:9200` (also `jdbc:elasticsearch://localhost:9200`); optional parameters: `user`, `password`, and repeatable `index` filters such as `index=logs-%25`.
- Kibana proxy: `jdbc:kibana://host[:port]/<proxy-path>?config=<base64_config>`. Use the actual proxy endpoint path, including any deployment-specific prefix.

### Kibana Proxy Configuration

`config` describes how the driver sends Elasticsearch requests through Kibana. For example, put the following in `kibana-config.json`:

```json
{
  "scheme": "https",
  "method": "POST",
  "query_params": { "path": "${path}", "method": "${method}" },
  "headers": { "Cookie": "${env.kibana_cookie}" },
  "dotenv_path": "/path/to/.env"
}
```

| Field | Meaning |
| --- | --- |
| `scheme` | Protocol for connecting to Kibana: `http` or `https` (default). |
| `method` | Required. HTTP method used to call Kibana, typically `POST` for the Console proxy. |
| `query_params` | Query parameters sent to Kibana (empty by default). `${path}` is the Elasticsearch request path, including any query string; `${method}` is the original Elasticsearch HTTP method, which can differ from the top-level `method`. |
| `headers` | Additional headers, such as `Cookie`. They can override the driver's defaults: `Accept`, `Content-Type`, `Origin`, and `kbn-xsrf`. |
| `dotenv_path` | Optional path to a local `.env` file. For example, an entry `kibana_cookie=<cookie>` supplies `${env.kibana_cookie}` in header or query parameter values. If omitted, the driver tries to find a `.env` file automatically. |

Encode the UTF-8 JSON as standard Base64 on one line (`base64 < kibana-config.json | tr -d '\r\n'`) and use it as the JDBC URL's `config` value. Base64 is not encryption; keep credentials in the local `.env` file rather than in the JSON.

## SQL Syntax

### Query

#### SELECT list and index selection

```sql
SELECT r._id, r.title AS headline, r._source, SCORE() AS relevance
FROM records r
WHERE r.status = 'open';
```

The request is sent to `POST /records/_search`. The SELECT list specifies returned columns; `*` returns `_id`, `_source` (the full document as JSON), then document fields. `SCORE()` and `_score` expose the hit score. A quoted index expression supports patterns and comma-separated indices, for example `FROM "logs-*"` and `FROM "log-1,log-2"`; the search endpoint uses that expression as its target.

`SELECT` without `FROM` is also supported for constant expressions such as `SELECT 1` and `SELECT NOW()`; these are evaluated by the driver and do not call Elasticsearch.

#### Count

```sql
SELECT COUNT(*) FROM records WHERE status = 'open';
```

`COUNT(*)` or `COUNT(1)` must be the only item in the SELECT list. It uses Elasticsearch's count request with the filter query, for example:

```json
POST /records/_count
{"query":{"term":{"status.keyword":"open"}}}
```

#### Sort and null ordering

```sql
SELECT title FROM records ORDER BY updated_at DESC NULLS LAST, title ASC NULLS FIRST;
```

```json
{"sort":[{"updated_at":{"order":"desc","missing":"_last"}},{"title":{"order":"asc","missing":"_first"}}]}
```

`ORDER BY` accepts fields and `SCORE()`, with multiple sort keys. `NULLS FIRST/LAST` applies to field sorts.

#### Limit and offset

```sql
SELECT title FROM records ORDER BY updated_at DESC LIMIT 20 OFFSET 10;
```

```json
{"from":10,"size":20,"sort":[{"updated_at":"desc"}]}
```

`SELECT TOP n` is an alternative to `LIMIT`; do not use both. Without `TOP` or `LIMIT`, the driver automatically uses Elasticsearch Scroll in batches of 1000 and reads all matching rows; there is no driver-imposed 500-row cap. `Statement.setMaxRows()` can still cap the result. Use the explicit Scroll syntax below when you want to consume pages incrementally instead of materializing the full result.

#### Search after

```sql
SELECT _id, updated_at, biz_id FROM records
ORDER BY updated_at DESC, biz_id ASC SEARCH_AFTER ('2025-01-01', 42) LIMIT 100;
```

```json
{"sort":[{"updated_at":"desc"},{"biz_id":"asc"}],"search_after":["2025-01-01",42],"size":100}
```

For the next page, bind the previous result's `unwrap(EsPageInfo.class).getLastSortValues()` in sort order. Keep filters and sort keys unchanged, and end with a unique key. This is not a snapshot and cannot be combined with `OFFSET`, `COUNT`, or Scroll.

#### Scroll

```sql
SELECT _id, title FROM records WHERE status = 'open'
WITH SCROLL export KEEP ALIVE '1m' BATCH SIZE 100;
FETCH SCROLL export KEEP ALIVE '2m';
CLOSE SCROLL export;
```

The opening statement sends a search request with `size: 100` and a scroll keep-alive. Fetch and close on the same connection. Scroll cannot be combined with `TOP`, `LIMIT`, `OFFSET`, `SEARCH_AFTER`, or `COUNT`.

#### Metadata

```sql
DESC records;
DESCRIBE records;
SHOW COLUMNS FROM records;
```

These return column names and JDBC types from the index mapping; they do not issue a search query.

#### Date expressions

```sql
SELECT ts FROM logs WHERE ts >= NOW() - INTERVAL 7 DAY;
```

`NOW()` is evaluated once per statement in UTC and translated to an absolute date value inside the range query. Intervals support singular and plural `YEAR`, `MONTH`, `DAY`, `HOUR`, `MINUTE`, and `SECOND`, plus `YEAR TO MONTH` and compound qualifiers from `DAY` through `SECOND`.

### Filter

The following combines common predicates. The WHERE clause becomes a `bool.must` query; mapping-aware field resolution may select a `.keyword` subfield for exact matching.

```sql
SELECT _id, title FROM jobs j
WHERE j.status IN ('open', 'pending')
  AND j.created_at BETWEEN '2025-01-01' AND '2025-12-31'
  AND j.title LIKE 'Platform%'
  AND MATCH_PHRASE(j.title, 'distributed systems', 1)
  AND (j.level >= 3 OR j.featured = true)
  AND NESTED(j.tags, j.tags.name = 'backend');
```

```json
{"bool":{"must":[
  {"terms":{"status.keyword":["open","pending"]}},
  {"range":{"created_at":{"gte":"2025-01-01","lte":"2025-12-31"}}},
  {"wildcard":{"title.keyword":"Platform*"}},
  {"match_phrase":{"title":{"query":"distributed systems","slop":1}}},
  {"bool":{"should":[{"range":{"level":{"gte":3}}},{"term":{"featured":true}}],"minimum_should_match":1}},
  {"nested":{"path":"tags","query":{"term":{"tags.name.keyword":"backend"}}}}
]}}
```

#### Comparison and boolean operators

```sql
WHERE status = 'open' AND priority >= 3 OR owner <> 'robot'
```

`=`, `<>`/`!=`, `<`, `<=`, `>`, and `>=` are supported. Equality becomes `term`; inequalities become `range`; `AND` becomes `bool.must`, and `OR` becomes `bool.should` with `minimum_should_match: 1`. Parentheses set grouping.

```json
{"bool":{"should":[
  {"bool":{"must":[{"term":{"status.keyword":"open"}},{"range":{"priority":{"gte":3}}}]}},
  {"bool":{"must_not":[{"term":{"owner.keyword":"robot"}}]}}
],"minimum_should_match":1}}
```

#### `BETWEEN`

```sql
WHERE age BETWEEN 18 AND 65
```

```json
{"range":{"age":{"gte":18,"lte":65}}}
```

`NOT BETWEEN` negates the range query.

#### `IN` and `NOT IN`

```sql
WHERE status IN ('open', 'pending')
```

```json
{"terms":{"status.keyword":["open","pending"]}}
```

`NOT IN` uses `bool.must_not` and requires the field to exist, so missing-field documents are not excluded by the negation.

#### `IS NULL` and `IS NOT NULL`

```sql
WHERE deleted_at IS NULL
```

```json
{"bool":{"must_not":[{"exists":{"field":"deleted_at"}}]}}
```

`IS NOT NULL` becomes `{"exists":{"field":"deleted_at"}}`.

#### `LIKE` and `ESCAPE`

```sql
WHERE name LIKE 'Dune/%' ESCAPE '/'
```

```json
{"wildcard":{"name.keyword":{"value":"Dune*"}}}
```

SQL `%` and `_` are translated to wildcard pattern operators; `ESCAPE` quotes the following character. The driver prefers a `keyword` field or subfield.

#### `RLIKE`

```sql
WHERE name RLIKE 'Child.* Dune'
```

```json
{"regexp":{"name.keyword":"Child.* Dune"}}
```

`NOT RLIKE` wraps the regexp in `bool.must_not` and keeps documents where the field is missing. Patterns use Lucene regexp syntax. `NOT LIKE` similarly negates its wildcard query while retaining missing-field documents.

#### Case-insensitive patterns and pattern lists

```sql
WHERE name LIKE~ 'dune-*' OR name RLIKE~ 'child.*'
```

```json
{"bool":{"should":[
  {"wildcard":{"name.keyword":{"value":"dune-*","case_insensitive":true}}},
  {"regexp":{"name.keyword":{"value":"child.*","case_insensitive":true}}}
],"minimum_should_match":1}}
```

`LIKE~` and `RLIKE~` take one pattern and require ES 7.10+. `IN~ (...)` is case-insensitive exact matching. These forms prefer `keyword` fields. Negated forms use `bool.must_not` and preserve documents where the field is missing. `LIKE (...)` pattern lists and the `field : (...)` wildcard syntax are unsupported.

```sql
WHERE status IN~ ('OPEN', 'Pending')
```

```json
{"bool":{"should":[{"term":{"status.keyword":{"value":"OPEN","case_insensitive":true}}},{"term":{"status.keyword":{"value":"Pending","case_insensitive":true}}}],"minimum_should_match":1}}
```

#### Full-text `MATCH`

```sql
WHERE MATCH(name, 'to the star', 'operator=OR;fuzziness=AUTO:1,5;minimum_should_match=1')
```

```json
{"match":{"name":{"query":"to the star","operator":"OR","fuzziness":"AUTO:1,5","minimum_should_match":"1"}}}
```

For multi-field search, pass a quoted field list such as `MATCH('author^2,name^5', 'frank dune')`; this becomes `multi_match` with `fields`. Supported option keys are validated; unknown or repeated keys are errors.

#### Phrase and phrase-prefix matching

```sql
WHERE MATCH_PHRASE(name, 'to the star', 2)
  AND MATCH_PHRASE_PREFIX(name, 'dune child', 1)
```

```json
{"bool":{"must":[
  {"match_phrase":{"name":{"query":"to the star","slop":2}}},
  {"match_phrase_prefix":{"name":{"query":"dune child","slop":1}}}
]}}
```

The slop is optional and defaults to zero; without slop, `MATCH_PHRASE(name, 'text')` is emitted in string shorthand form (`{"match_phrase":{"name":"text"}}`), equivalent to the object form with only `query`. `NOT MATCH_PHRASE` and `NOT MATCH_PHRASE_PREFIX` use `bool.must_not`; phrase-prefix treats the last analyzed term as a prefix.

#### `TERMS_SET`

```sql
WHERE TERMS_SET(jobIds, jobCount, '1', '2')
```

```json
{"terms_set":{"jobIds":{"terms":["1","2"],"minimum_should_match_field":"jobCount"}}}
```

With a fixed threshold, `TERMS_SET(skills, 2, 'java', 'sql', 'python')` becomes `bool.should` over exact `term` queries with `minimum_should_match: 2`. `NOT TERMS_SET` excludes matches and retains documents missing the field or threshold field.

#### Nested objects

```sql
WHERE NESTED(comments, comments.author = 'Ada' AND comments.likes >= 3, 'max')
```

```json
{"nested":{"path":"comments","query":{"bool":{"must":[{"term":{"comments.author.keyword":"Ada"}},{"range":{"comments.likes":{"gte":3}}}]}},"score_mode":"max"}}
```

The path must map as `nested`; conditions inside one `NESTED` apply to the same nested object. Score mode defaults to `avg`; supported values are `avg`, `max`, `min`, `sum`, and `none`.

#### Count matching conditions

```sql
WHERE (CASE WHEN skills IN ('java') THEN 1 ELSE 0 END
     + CASE WHEN skills IN ('sql') THEN 1 ELSE 0 END
     + CASE WHEN skills IN ('python') THEN 1 ELSE 0 END) >= 2
```

This becomes a `bool.should` query over the three conditions with `minimum_should_match: 2`:

```json
{"bool":{"should":[{"term":{"skills.keyword":"java"}},{"term":{"skills.keyword":"sql"}},{"term":{"skills.keyword":"python"}}],"minimum_should_match":2}}
```

### Writes

#### INSERT

```sql
INSERT INTO records (_id, title, status) VALUES ('doc-1', 'Connection timeout', 'open');
```

With `_id`, INSERT uses `POST /records/_create/doc-1`; without `_id`, it uses `POST /records/_doc`. Multiple VALUES rows are sent as separate document create requests. Plain `INSERT` is create-only; an existing `_id` causes a conflict.

#### REPLACE INTO

```sql
REPLACE INTO records (_id, title, status)
VALUES ('doc-1', 'Connection timeout', 'open');
```

`REPLACE INTO` requires `_id` and maps to `PUT /records/_doc/doc-1`. It creates a missing document and replaces an existing document in full; old fields omitted from the new document are removed.

#### ON DUPLICATE KEY UPDATE

```sql
INSERT INTO records (_id, title, retry_count, room, skills)
VALUES ('doc-1', 'Connection timeout', 3, 'Tom''s Room', CAST('["java", "sql"]' AS JSON))
ON DUPLICATE KEY UPDATE
    title = VALUES(title),
    retry_count = VALUES(retry_count);
```

Conflict detection uses Elasticsearch `_id` only. For an existing document, the driver sends `POST /records/_update/doc-1` with `doc` containing only columns named in the UPDATE clause. For a missing document, `upsert` contains the complete VALUES row. The MySQL 8.0.19+ row-alias form is also supported:

```sql
INSERT INTO records (_id, title, retry_count)
VALUES ('doc-1', 'Connection timeout', 3)
AS new_row
ON DUPLICATE KEY UPDATE title = new_row.title, retry_count = new_row.retry_count;
```

`VALUES(column)` and `new_row.column` can reference only columns in the INSERT list. `'Tom''s Room'` is a string containing an apostrophe; backslash escaped strings are also accepted. Plain `'["java", "sql"]'` remains a string, while `'[...]'::JSON` or `CAST('...' AS JSON)` produces a JSON array or object in the document, for example:

```json
{"doc":{"skills":["java","sql"]}}
```

#### UPDATE

```sql
UPDATE records SET status = 'closed' WHERE _id = 'doc-1';
```

```json
POST /records/_update/doc-1
{"doc":{"status":"closed"}}
```

UPDATE requires `_id = value`. Additional `AND field = value` predicates are ignored with a JDBC warning; they do not protect the write.

#### DELETE

```sql
DELETE FROM records WHERE _id = 'doc-1';
DELETE FROM records WHERE _id IN ('doc-1', 'doc-2');
DELETE FROM records WHERE status = 'expired';
```

One `_id = value` uses `DELETE /records/_doc/{_id}`. Other predicates, including `_id IN (...)`, use `POST /records/_delete_by_query` with `{"query": ...}`. A single ID equality takes precedence over other WHERE predicates and raises a JDBC warning when they are ignored.

#### BEGIN ... END

`BEGIN ... END` runs INSERT, UPDATE, and single-ID DELETE actions in order through `_bulk`; a DELETE that requires `_delete_by_query` is sent separately after flushing earlier bulk actions. The block is not atomic. The update count is the total affected-document count, and any failure throws `BatchUpdateException` instead of a JDBC warning. An Elasticsearch `noop` update affects `0` rows; an actual create or update affects `1` row.

**JDBC batches:** `Statement` and `PreparedStatement` stop at the first failed entry in `executeBatch()` / `executeLargeBatch()`. `getUpdateCounts()` or `getLargeUpdateCounts()` contains the successful entries before it; `getCause()` and `getNextException()` expose the failure. For `BEGIN ... END`, counts are ordered by ES action (one per INSERT row or delete-by-query statement). When `_bulk` returns individual results, `Statement.EXECUTE_FAILED` marks failed actions and later successes in the same response retain their counts. A missing count after a lost response is not proof that Elasticsearch did not apply the write.

**Transactions:** `setAutoCommit`, `commit`, and `rollback` retain interface-compatible no-op behavior. The driver does not provide transaction or rollback support, and `BEGIN ... END` is not atomic.

### Error handling

All driver exceptions can be caught as `SQLException`. The public types in `org.dreamcat.elasticsearch.exception` include:

| Type | When it is thrown |
| --- | --- |
| `EsServerException` | ES or its proxy returned an HTTP error, or ES reported an execution failure in a successful HTTP response (e.g. a rejected Bulk item or a failed search shard). Use `getStatusCode()`, `getErrorType()`, and `getReason()` instead of parsing the exception message. |
| `EsTransportException` | DNS, connection, timeout, TLS or I/O failure. Use `getFailureKind()` and `getCause()` for details. |
| `EsProtocolException` | The response JSON or result structure could not be read as expected. |
| `EsSqlException` | Local SQL, bound parameters, JDBC URL, or index access validation failed. |

These exceptions extend `EsJdbcException`, which exposes the request method, the logical ES path without query parameters, and the index and document ID when known. Unknown fields are `null`. `getResponseBody()` retains up to 500 characters and may contain sensitive data; do not log it by default. 

**General notes:** Prepared statements support `?`. Mapping metadata is cached per connection for one minute; exact-match and pattern predicates prefer `keyword` fields or subfields. The dialect does not support joins, subqueries, `GROUP BY`, `HAVING`, `DISTINCT`, or `UNION`.

## Examples

### Full-text and nested search

```sql
SELECT TOP 20 r._id, r.title AS headline, _score AS relevance
FROM records r
WHERE MATCH(r.title, 'connection timeout')
  AND r.status IN~ ('open', 'pending')
  AND (r.service LIKE~ 'api-*' OR r.service LIKE~ 'web-?' OR r.service RLIKE~ 'worker-[0-9]+')
  AND NESTED(r.events, r.events.duration_ms > 1000 AND r.events.actor = 'Alice', 'max')
ORDER BY SCORE() DESC, r.updated_at DESC;
```

`slop` is an optional non-negative integer, defaulting to `0`. It can be bound with a JDBC `?`. `MATCH_PHRASE_PREFIX` treats the last analyzed term as a prefix. Prefix any of these three functions with `NOT` to exclude matching documents via `bool.must_not`. Documents with a missing field are retained.

### Multi-field full-text search and index patterns

```sql
SELECT author, name, SCORE() AS relevance
FROM library
WHERE MATCH('author^2,name^5', 'frank dune')
ORDER BY relevance DESC;

SELECT message, ts
FROM "logs-*"
WHERE ts >= NOW() - INTERVAL 7 DAY
  AND service NOT RLIKE 'test-.*'
ORDER BY ts DESC NULLS LAST;
```

A column as the first `MATCH` argument produces `match`. A quoted field list produces `multi_match`. An optional third argument accepts semicolon-separated `name=value` options such as `'operator=OR;fuzziness=AUTO:1,5;minimum_should_match=1'`. Unknown or repeated keys raise a SQL syntax error. Options such as `type`, `tie_breaker`, and `slop` are available only for `multi_match`. SQL `LIKE` supports `ESCAPE`, and `RLIKE` uses Lucene regular expressions. Both prefer a `keyword` field or subfield.

The driver evaluates `NOW()` once per statement in UTC. Comparisons, `BETWEEN`, and `SELECT` without `FROM` accept it. `INTERVAL` supports singular and plural `YEAR`, `MONTH`, `DAY`, `HOUR`, `MINUTE`, and `SECOND`, plus `YEAR TO MONTH` and compound qualifiers from `DAY` through `SECOND`.

The driver uses the index expression as written inside the SQL quotes as the mapping cache key. It uses the last index in the `_mapping` response to resolve fields and JDBC column types. A JDBC URL index filter checks all returned indices for wildcard searches. Cross-index sorts require compatible field mappings across the target indices.

### Set matching

```sql
SELECT * FROM candidates c WHERE TERMS_SET(c.skills, 2, 'java', 'sql', 'python');
SELECT * FROM candidates c WHERE TERMS_SET(c.skills, c.required_matches, 'java', 'sql', 'python');
SELECT * FROM jobs WHERE NOT TERMS_SET(jobIds, jobCount, '1', '2');
```

`TERMS_SET` matches exact field values. Supply one or more non-`NULL` candidate values. Duplicate candidates count once. A fixed threshold ranges from 1 to the number of distinct candidates and uses `bool.should` with `minimum_should_match`. A threshold field uses native `terms_set` with `minimum_should_match_field` and should hold a single integer per document. `NOT TERMS_SET` uses `bool.must_not` and retains documents missing a value for the matching field or the threshold field. JDBC supports an individual `?` for the fixed threshold and for each candidate.

### Next page with `SEARCH_AFTER`

```sql
SELECT _id, updated_at, biz_id FROM records
WHERE status = 'open'
ORDER BY updated_at DESC, biz_id ASC
SEARCH_AFTER (?, ?) LIMIT 100;
```

Omit `SEARCH_AFTER` on the first page. Bind the previous result's `unwrap(EsPageInfo.class).getLastSortValues()` in order (`EsPageInfo` is in `org.dreamcat.elasticsearch.jdbc`). Keep the filter and sort unchanged, and use a unique final sort key. There is no snapshot. Do not combine with `OFFSET`, `COUNT`, or Scroll.

### Export with a named Scroll

```sql
SELECT _id, title FROM records WHERE status = 'open'
WITH SCROLL records_export KEEP ALIVE '1m' BATCH SIZE 100;
FETCH SCROLL records_export KEEP ALIVE '2m';
CLOSE SCROLL records_export;
```

The opening query returns the first batch. Fetch and close on the same connection; `FETCH` can omit `KEEP ALIVE` to reuse the last duration. Scroll cannot be combined with `TOP`, `LIMIT`, `OFFSET`, `SEARCH_AFTER`, or `COUNT`.

### Write documents

```sql
INSERT INTO records (_id, title, status)
VALUES ('doc-1', 'Connection timeout', 'open'), ('doc-2', 'Retry failed', 'open');
UPDATE records SET status = 'closed' WHERE _id = 'doc-1';
DELETE FROM records WHERE _id IN ('doc-1', 'doc-2');
DELETE FROM records WHERE status = 'expired';
```

## JDBC Client Integration

### JetBrains IDEs (e.g., IntelliJ IDEA)

1. Build the driver with JDK 17+: `./gradlew :elasticsearch-jdbc-driver:shadowJar`.
2. In **Data Sources and Drivers → Drivers**, add a custom driver. Under **Driver Files**, add the `*-all.jar` from `elasticsearch/build/libs/` and set **Class** to `org.dreamcat.elasticsearch.Driver`.
3. Under **Drivers → General → URL templates**, add these two entries.

   | Name | Template |
   | --- | --- |
   | Elasticsearch | `jdbc:es://{host}[:{port}][\?<&,{:identifier}={:param}>]` |
   | Kibana proxy | `jdbc:kibana://{host}[:{port}][/{database}][\?<&,{:identifier}={:param}>]` |

4. Create a data source with this driver, select the matching **Connection type**, and fill in **Host** and **Port**. For Elasticsearch, the generated URL can be `jdbc:es://localhost:9200`. For Kibana, put the proxy path in **Database** without its leading `/` and add `?config=<base64_config>` to the generated **URL**. For example, `my-proxy` becomes `jdbc:kibana://kibana.example.com:5601/my-proxy?config=<base64_config>` after you add `config`. You can also use **URL only** to enter the complete JDBC URL directly. Click **Test Connection**.
