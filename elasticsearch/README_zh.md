# Elasticsearch JDBC 驱动

[English](README.md)

通过 HTTP API 对 Elasticsearch 索引执行 SQL。驱动使用自身的 SQL 方言，不调用 Elasticsearch `/_sql` API。本驱动主要在 Elasticsearch 7.x 上测试，其他版本的兼容性尚未充分验证。

## 连接

- URL：`jdbc:es://localhost:9200`（也可用 `jdbc:elasticsearch://localhost:9200`）；可选参数为 `user`、`password`，以及可重复配置的 `index` 过滤模式，例如 `index=logs-%25`。
- Kibana 代理：`jdbc:kibana://host[:port]/<proxy-path>?config=<base64_config>`。填写部署中实际使用的代理入口路径，包含所需的前缀。

### Kibana 代理配置

`config` 定义驱动如何通过 Kibana 转发 Elasticsearch 请求。例如，`kibana-config.json` 可以这样写：

```json
{
  "scheme": "https",
  "method": "POST",
  "query_params": { "path": "${path}", "method": "${method}" },
  "headers": { "Cookie": "${env.kibana_cookie}" },
  "dotenv_path": "/path/to/.env"
}
```

| 字段 | 含义 |
| --- | --- |
| `scheme` | 连接 Kibana 使用的协议：`http` 或 `https`（默认）。 |
| `method` | 必填。调用 Kibana 使用的 HTTP 方法，Console 代理通常用 `POST`。 |
| `query_params` | 发给 Kibana 的 URL 查询参数，默认为空。`${path}` 是 Elasticsearch 请求路径（含原查询参数），`${method}` 是 Elasticsearch 原始请求的 HTTP 方法，可以和顶层 `method` 不同。 |
| `headers` | 额外的请求头，如 `Cookie`。可覆盖驱动默认的 `Accept`、`Content-Type`、`Origin` 和 `kbn-xsrf`。 |
| `dotenv_path` | 可选的本地 `.env` 文件路径。例如，文件里的 `kibana_cookie=<cookie>` 可通过 `${env.kibana_cookie}` 在请求头或查询参数的值中引用。省略时，驱动会尝试自动查找 `.env`。 |

将 UTF-8 JSON 编码为不换行的标准 Base64（`base64 < kibana-config.json | tr -d '\r\n'`），再填入 JDBC URL 的 `config` 参数。Base64 不是加密，建议把凭据放在本地 `.env` 文件里，不要直接写进 JSON。

## SQL 语法

### 查询

#### SELECT 列表与索引选择

```sql
SELECT r._id, r.title AS headline, r._source, SCORE() AS relevance
FROM records r
WHERE r.status = 'open';
```

请求发送到 `POST /records/_search`。SELECT 列表指定要返回的列；`*` 依次返回 `_id`、完整文档 JSON `_source` 和展开后的文档字段。`SCORE()` 和 `_score` 返回命中评分。`FROM` 可使用带双引号的索引模式或逗号分隔的索引，例如 `FROM "logs-*"`、`FROM "log-1,log-2"`；搜索接口直接以该表达式作为目标。

也支持不带 `FROM` 的常量查询，例如 `SELECT 1`、`SELECT NOW()`；这类表达式由驱动计算，不访问 Elasticsearch。

#### 计数

```sql
SELECT COUNT(*) FROM records WHERE status = 'open';
```

`COUNT(*)` 或 `COUNT(1)` 必须是 SELECT 列表中的唯一项。驱动使用 Elasticsearch count 请求并携带过滤查询，例如：

```json
POST /records/_count
{"query":{"term":{"status.keyword":"open"}}}
```

#### 排序与空值顺序

```sql
SELECT title FROM records ORDER BY updated_at DESC NULLS LAST, title ASC NULLS FIRST;
```

```json
{"sort":[{"updated_at":{"order":"desc","missing":"_last"}},{"title":{"order":"asc","missing":"_first"}}]}
```

`ORDER BY` 支持字段、`SCORE()` 和多级排序。字段排序可指定 `NULLS FIRST/LAST`。

#### 限行与偏移

```sql
SELECT title FROM records ORDER BY updated_at DESC LIMIT 20 OFFSET 10;
```

```json
{"from":10,"size":20,"sort":[{"updated_at":"desc"}]}
```

`SELECT TOP n` 可替代 `LIMIT`，两者不能同时使用。不写 `TOP` 或 `LIMIT` 时，驱动会自动使用 Elasticsearch Scroll，每批读取 1000 行，直到取完所有命中，不再施加 500 行上限。`Statement.setMaxRows()` 仍可限制结果行数。若希望逐页读取而不是一次性汇总全部结果，可使用下方的显式 Scroll 语法。

#### `SEARCH_AFTER` 翻页

```sql
SELECT _id, updated_at, biz_id FROM records
ORDER BY updated_at DESC, biz_id ASC SEARCH_AFTER ('2025-01-01', 42) LIMIT 100;
```

```json
{"sort":[{"updated_at":"desc"},{"biz_id":"asc"}],"search_after":["2025-01-01",42],"size":100}
```

后续页面按排序顺序绑定上一页结果的 `unwrap(EsPageInfo.class).getLastSortValues()`。过滤条件和排序必须保持不变，最后一个排序键应唯一。该方式不提供快照，不能与 `OFFSET`、`COUNT` 或 Scroll 同用。

#### Scroll

```sql
SELECT _id, title FROM records WHERE status = 'open'
WITH SCROLL export KEEP ALIVE '1m' BATCH SIZE 100;
FETCH SCROLL export KEEP ALIVE '2m';
CLOSE SCROLL export;
```

开启语句发送带 `size: 100` 和 scroll keep-alive 的搜索请求。在同一连接中继续读取或关闭。Scroll 不能与 `TOP`、`LIMIT`、`OFFSET`、`SEARCH_AFTER` 或 `COUNT` 同用。

#### Mapping 元数据

```sql
DESC records;
DESCRIBE records;
SHOW COLUMNS FROM records;
```

这些语句根据索引 mapping 返回列名和 JDBC 类型，不会发送搜索请求。

#### 日期表达式

```sql
SELECT ts FROM logs WHERE ts >= NOW() - INTERVAL 7 DAY;
```

每条语句中的 `NOW()` 只计算一次，使用 UTC，并在 range 查询中替换为绝对日期。间隔支持 `YEAR`、`MONTH`、`DAY`、`HOUR`、`MINUTE`、`SECOND` 及其复数形式，也支持 `YEAR TO MONTH` 和 `DAY` 到 `SECOND` 范围内的组合单位。

### 筛选

下面的组合示例覆盖常用筛选。WHERE 条件组合为 `bool.must`；驱动会结合 mapping 解析字段，精确匹配时可能选择 `.keyword` 子字段。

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

#### 比较与布尔运算

```sql
WHERE status = 'open' AND priority >= 3 OR owner <> 'robot'
```

支持 `=`、`<>`/`!=`、`<`、`<=`、`>`、`>=`。等值翻译为 `term`，大小比较翻译为 `range`；`AND` 对应 `bool.must`，`OR` 对应 `bool.should` 并设置 `minimum_should_match: 1`。括号用于指定组合顺序。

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

`NOT BETWEEN` 对该 range 查询取反。

#### `IN` 与 `NOT IN`

```sql
WHERE status IN ('open', 'pending')
```

```json
{"terms":{"status.keyword":["open","pending"]}}
```

`NOT IN` 使用 `bool.must_not`，并要求字段存在，因此不会把缺少该字段的文档当作命中。

#### `IS NULL` 与 `IS NOT NULL`

```sql
WHERE deleted_at IS NULL
```

```json
{"bool":{"must_not":[{"exists":{"field":"deleted_at"}}]}}
```

`IS NOT NULL` 翻译为 `{"exists":{"field":"deleted_at"}}`。

#### `LIKE` 与 `ESCAPE`

```sql
WHERE name LIKE 'Dune/%' ESCAPE '/'
```

```json
{"wildcard":{"name.keyword":{"value":"Dune*"}}}
```

SQL `%` 和 `_` 会转换为 wildcard 模式符；`ESCAPE` 用来转义后续字符。驱动优先选择 `keyword` 字段或子字段。

#### `RLIKE`

```sql
WHERE name RLIKE 'Child.* Dune'
```

```json
{"regexp":{"name.keyword":"Child.* Dune"}}
```

`NOT RLIKE` 使用 `bool.must_not` 包裹 regexp，同时保留字段缺失的文档。正则使用 Lucene regexp 语法。`NOT LIKE` 同样对 wildcard 查询取反，并保留字段缺失的文档。

#### 忽略大小写模式和模式列表

```sql
WHERE name LIKE~ 'dune-*' OR name RLIKE~ 'child.*'
```

```json
{"bool":{"should":[
  {"wildcard":{"name.keyword":{"value":"dune-*","case_insensitive":true}}},
  {"regexp":{"name.keyword":{"value":"child.*","case_insensitive":true}}}
],"minimum_should_match":1}}
```

`LIKE~` 和 `RLIKE~` 接受单个模式，要求 ES 7.10+。`IN~ (...)` 是忽略大小写的精确匹配。这些写法优先使用 `keyword` 字段。各自的 `NOT` 形式使用 `bool.must_not`，并保留字段缺失的文档。`LIKE (...)` 多模式列表和 `field : (...)` wildcard 语法均不支持。

```sql
WHERE status IN~ ('OPEN', 'Pending')
```

```json
{"bool":{"should":[{"term":{"status.keyword":{"value":"OPEN","case_insensitive":true}}},{"term":{"status.keyword":{"value":"Pending","case_insensitive":true}}}],"minimum_should_match":1}}
```

#### 全文 `MATCH`

```sql
WHERE MATCH(name, 'to the star', 'operator=OR;fuzziness=AUTO:1,5;minimum_should_match=1')
```

```json
{"match":{"name":{"query":"to the star","operator":"OR","fuzziness":"AUTO:1,5","minimum_should_match":"1"}}}
```

多字段搜索可以传入带引号的字段列表，例如 `MATCH('author^2,name^5', 'frank dune')`，会生成带 `fields` 的 `multi_match`。选项键会校验；不支持或重复的键会报错。

#### 短语与短语前缀匹配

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

`slop` 可省略，默认是 0；未指定时 `MATCH_PHRASE(name, 'text')` 使用字符串简写（`{"match_phrase":{"name":"text"}}`），与仅含 `query` 的对象形式等价。`NOT MATCH_PHRASE` 和 `NOT MATCH_PHRASE_PREFIX` 使用 `bool.must_not`；短语前缀匹配会把分析后的最后一个词项作为前缀。

#### `TERMS_SET`

```sql
WHERE TERMS_SET(jobIds, jobCount, '1', '2')
```

```json
{"terms_set":{"jobIds":{"terms":["1","2"],"minimum_should_match_field":"jobCount"}}}
```

固定阈值示例 `TERMS_SET(skills, 2, 'java', 'sql', 'python')` 会翻译为多个精确 `term` 条件组成的 `bool.should`，并设置 `minimum_should_match: 2`。`NOT TERMS_SET` 排除命中文档，同时保留匹配字段或阈值字段缺失的文档。

#### Nested 对象

```sql
WHERE NESTED(comments, comments.author = 'Ada' AND comments.likes >= 3, 'max')
```

```json
{"nested":{"path":"comments","query":{"bool":{"must":[{"term":{"comments.author.keyword":"Ada"}},{"range":{"comments.likes":{"gte":3}}}]}},"score_mode":"max"}}
```

路径必须映射为 `nested`；同一个 `NESTED` 中的条件针对同一个嵌套对象。评分模式默认为 `avg`，也支持 `max`、`min`、`sum`、`none`。

#### 按命中条件数筛选

```sql
WHERE (CASE WHEN skills IN ('java') THEN 1 ELSE 0 END
     + CASE WHEN skills IN ('sql') THEN 1 ELSE 0 END
     + CASE WHEN skills IN ('python') THEN 1 ELSE 0 END) >= 2
```

翻译为三个条件组成的 `bool.should`，并设置 `minimum_should_match: 2`：

```json
{"bool":{"should":[{"term":{"skills.keyword":"java"}},{"term":{"skills.keyword":"sql"}},{"term":{"skills.keyword":"python"}}],"minimum_should_match":2}}
```

### 写入

#### INSERT

```sql
INSERT INTO records (_id, title, status) VALUES ('doc-1', 'Connection timeout', 'open');
```

指定 `_id` 时使用 `POST /records/_create/doc-1`；未指定时使用 `POST /records/_doc`。多行 VALUES 会逐行调用单文档 create 请求。普通 `INSERT` 只新增，已有 `_id` 会报冲突。

#### REPLACE INTO

```sql
REPLACE INTO records (_id, title, status)
VALUES ('doc-1', 'Connection timeout', 'open');
```

`REPLACE INTO` 要求提供 `_id`，映射为 `PUT /records/_doc/doc-1`。文档不存在时创建，存在时整篇替换；新值中没有的旧字段会被删除。

#### ON DUPLICATE KEY UPDATE

```sql
INSERT INTO records (_id, title, retry_count, room, skills)
VALUES ('doc-1', 'Connection timeout', 3, 'Tom''s Room', CAST('["java", "sql"]' AS JSON))
ON DUPLICATE KEY UPDATE
    title = VALUES(title),
    retry_count = VALUES(retry_count);
```

冲突判断只使用 Elasticsearch `_id`。文档存在时，请求为 `POST /records/_update/doc-1`，`doc` 只包含 UPDATE 子句列出的字段；文档不存在时，`upsert` 包含整行 VALUES 文档。也支持 MySQL 8.0.19+ 风格的 VALUES 行别名：

```sql
INSERT INTO records (_id, title, retry_count)
VALUES ('doc-1', 'Connection timeout', 3)
AS new_row
ON DUPLICATE KEY UPDATE title = new_row.title, retry_count = new_row.retry_count;
```

`VALUES(column)` 和 `new_row.column` 只能引用 INSERT 列表中的列。`'Tom''s Room'` 是包含单引号的字符串；也兼容反斜杠转义写法。普通 `'["java", "sql"]'` 仍是字符串，`'[...]'::JSON` 或 `CAST('...' AS JSON)` 才会在文档中生成 JSON 数组或对象，例如：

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

UPDATE 必须包含 `_id = value`。额外的 `AND field = value` 条件会被忽略并产生 JDBC warning，不能用来保护写入。

#### DELETE

```sql
DELETE FROM records WHERE _id = 'doc-1';
DELETE FROM records WHERE _id IN ('doc-1', 'doc-2');
DELETE FROM records WHERE status = 'expired';
```

单个 `_id = value` 使用 `DELETE /records/_doc/{_id}`。其他 DELETE 条件（包括 `_id IN (...)`）使用 `POST /records/_delete_by_query`，请求体为 `{"query": ...}`。若 WHERE 同时有单个 ID 等值和其他条件，优先按 ID 删除；被忽略的条件会产生 JDBC warning。

#### BEGIN ... END

`BEGIN ... END` 按顺序执行 INSERT、UPDATE 和单 ID DELETE，并通过 `_bulk` 提交这些文档操作。需要 `_delete_by_query` 的 DELETE 会在先前 bulk 操作提交后单独执行。批次不具备事务原子性；更新计数为影响文档数总和，有任一操作失败就抛出 `BatchUpdateException`，不会降级为 warning。Elasticsearch 的 `noop` 更新影响行数为 `0`，实际创建或更新影响行数为 `1`。

**JDBC 批处理：** `Statement` 和 `PreparedStatement` 的 `executeBatch()` / `executeLargeBatch()` 遇到第一个失败条目即停止。`getUpdateCounts()` / `getLargeUpdateCounts()` 返回此前已成功的条目计数，失败原因可通过 `getCause()` 或 `getNextException()` 获取。`BEGIN ... END` 的计数按 ES action 排列（多行 INSERT 每行一个，按查询删除每条 SQL 一个）：如果 `_bulk` 返回逐项结果，失败 action 标记为 `Statement.EXECUTE_FAILED`，包括同一次请求中排在失败 action 之后的成功计数。驱动只报告可确认的结果；整次请求失去响应时，未出现在计数中不代表一定没有执行。

**事务说明：** JDBC `setAutoCommit`、`commit`、`rollback` 保持接口兼容的 no-op 行为，驱动不提供事务或回滚能力；`BEGIN ... END` 也不具备事务原子性。

### 异常处理

驱动异常均可通过 `SQLException` 捕获。`org.dreamcat.elasticsearch.exception` 包提供以下公开类型：

| 类型 | 用途 |
| --- | --- |
| `EsServerException` | ES 或代理返回 HTTP 错误，或 ES 在正常 HTTP 响应里报告执行失败（如 Bulk item 拒绝、搜索分片失败）。用 `getStatusCode()`、`getErrorType()`、`getReason()` 区分，不解析异常文案。 |
| `EsTransportException` | DNS、连接、超时、TLS 或 I/O 故障；用 `getFailureKind()` 区分，底层异常保留在 `getCause()`。 |
| `EsProtocolException` | 返回的 JSON 或结果结构无法按预期读取。 |
| `EsSqlException` | 本地 SQL、绑定参数、JDBC URL 或索引访问规则校验失败。 |

以上异常通过 `EsJdbcException` 提供请求方法、逻辑 ES 路径（不含查询参数）、可识别的索引与文档 ID；未知字段返回 `null`。`getResponseBody()` 最多保留 500 个字符，可能包含业务数据，勿直接写入生产日志。

**通用说明：** 预编译语句支持 `?`。每个连接缓存 mapping 一分钟；精确匹配和模式查询优先选择 `keyword` 字段或子字段。本 SQL 方言不支持 JOIN、子查询、`GROUP BY`、`HAVING`、`DISTINCT` 和 `UNION`。

## 组合示例

### 全文与嵌套查询

```sql
SELECT TOP 20 r._id, r.title AS headline, _score AS relevance
FROM records r
WHERE MATCH(r.title, 'connection timeout')
  AND r.status IN~ ('open', 'pending')
  AND (r.service LIKE~ 'api-*' OR r.service LIKE~ 'web-?' OR r.service RLIKE~ 'worker-[0-9]+')
  AND NESTED(r.events, r.events.duration_ms > 1000 AND r.events.actor = 'Alice', 'max')
ORDER BY SCORE() DESC, r.updated_at DESC;
```

`slop` 是可选的非负整数，默认值为 `0`，可用 JDBC `?` 绑定。`MATCH_PHRASE_PREFIX` 将分词后的最后一个词项当作前缀。三个全文查询函数前都可以加 `NOT`，通过 `bool.must_not` 排除命中文档，保留缺少该字段的文档。

### 多字段全文查询和跨索引检索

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

`MATCH` 的第一个参数是列名时生成 `match`，是带引号的字段列表时生成 `multi_match`。可选第三个参数使用 `name=value` 格式，多个选项用分号隔开，例如 `'operator=OR;fuzziness=AUTO:1,5;minimum_should_match=1'`。未知或重复的选项键会触发 SQL 语法错误。`type`、`tie_breaker` 和 `slop` 仅适用于 `multi_match`。

驱动以 UTC 在每条语句中统一计算一次 `NOW()`，可在比较、`BETWEEN` 或无 `FROM` 的 `SELECT` 中使用。`INTERVAL` 支持 `YEAR`、`MONTH`、`DAY`、`HOUR`、`MINUTE`、`SECOND` 及复数形式，也支持 `YEAR TO MONTH` 和 `DAY` 到 `SECOND` 之间的组合单位。

跨索引查询以 SQL 引号内填写的目标表达式作为 mapping 缓存键。驱动按 `_mapping` 响应顺序，使用最后一个索引的 mapping 解析字段和 JDBC 列类型。配置了 JDBC URL 索引过滤时，通配符查询会校验返回的全部索引。跨索引排序要求目标索引的排序字段 mapping 兼容。

### 集合匹配

```sql
SELECT * FROM candidates c WHERE TERMS_SET(c.skills, 2, 'java', 'sql', 'python');
SELECT * FROM candidates c WHERE TERMS_SET(c.skills, c.required_matches, 'java', 'sql', 'python');
SELECT * FROM jobs WHERE NOT TERMS_SET(jobIds, jobCount, '1', '2');
```

`TERMS_SET` 精确匹配字段值。至少提供一个候选值，且候选值不能为 `NULL`。重复候选值只计一次。固定阈值的范围为 1 到去重后的候选值数量，翻译为 `bool.should` 与 `minimum_should_match`。字段阈值使用原生 `terms_set` 的 `minimum_should_match_field`，该字段应保存单个整数。`NOT TERMS_SET` 翻译为 `bool.must_not`，保留匹配字段或阈值字段缺值的文档。固定阈值和每个候选值都可以使用独立的 JDBC `?` 参数。

### 用 `SEARCH_AFTER` 取下一页

```sql
SELECT _id, updated_at, biz_id FROM records
WHERE status = 'open'
ORDER BY updated_at DESC, biz_id ASC
SEARCH_AFTER (?, ?) LIMIT 100;
```

首页省略 `SEARCH_AFTER`。下一页按顺序绑定上一页结果集的 `unwrap(EsPageInfo.class).getLastSortValues()`（`EsPageInfo` 在 `org.dreamcat.elasticsearch.jdbc` 包下）。各页保持相同的过滤条件和排序，最后一个排序字段用唯一键打破并列。此方式不创建快照，不能与 `OFFSET`、`COUNT` 或 Scroll 混用。

### 用命名 Scroll 导出

```sql
SELECT _id, title FROM records WHERE status = 'open'
WITH SCROLL records_export KEEP ALIVE '1m' BATCH SIZE 100;
FETCH SCROLL records_export KEEP ALIVE '2m';
CLOSE SCROLL records_export;
```

开启时返回首批；在同一连接中继续读取或关闭。`FETCH` 省略 `KEEP ALIVE` 时沿用最近一次设置。Scroll 不能与 `TOP`、`LIMIT`、`OFFSET`、`SEARCH_AFTER` 或 `COUNT` 混用。

### 文档写入

```sql
INSERT INTO records (_id, title, status)
VALUES ('doc-1', 'Connection timeout', 'open'), ('doc-2', 'Retry failed', 'open');
UPDATE records SET status = 'closed' WHERE _id = 'doc-1';
DELETE FROM records WHERE _id IN ('doc-1', 'doc-2');
DELETE FROM records WHERE status = 'expired';
```

## JDBC 客户端集成方式

### JetBrains IDE（如 IntelliJ IDEA）

1. 使用 JDK 17+ 运行 `./gradlew :elasticsearch-jdbc-driver:shadowJar` 打包驱动。
2. 在 **Data Sources and Drivers → Drivers** 中添加自定义驱动，在 **Driver Files** 中添加 `elasticsearch/build/libs/` 下的 `*-all.jar`，将 **Class** 设为 `org.dreamcat.elasticsearch.Driver`。
3. 在 **Drivers → General → URL templates** 中添加以下两项。

   | 名称 | 模板 |
   | --- | --- |
   | Elasticsearch | `jdbc:es://{host}[:{port}][\?<&,{:identifier}={:param}>]` |
   | Kibana 代理 | `jdbc:kibana://{host}[:{port}][/{database}][\?<&,{:identifier}={:param}>]` |

4. 使用该驱动新建数据源，在 **Connection type** 中选择对应的模板并填写 **Host** 和 **Port**。直连 Elasticsearch 时，生成的 URL 例如 `jdbc:es://localhost:9200`。通过 Kibana 连接时，在 **Database** 中填写代理路径，省略开头的 `/`，再在生成的 **URL** 后加上 `?config=<base64_config>`。例如，填入 `my-proxy` 并加上 `config` 后，完整 URL 为 `jdbc:kibana://kibana.example.com:5601/my-proxy?config=<base64_config>`。也可选择 **URL only** 后直接填写完整 JDBC URL。最后点击 **Test Connection** 验证连接。
