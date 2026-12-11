# Elasticsearch JDBC Driver

> 构建脚本使用 Gradle 9，需要 JDK 17+ 运行 Gradle；项目源码按 Java 8 编译。

一个 Elasticsearch JDBC 驱动，通过 HTTP Search / Update API 查询单个 index，并按主键更新或删除文档，以及新增文档。主要支持的ES版本是 7.x。

支持的SQL示例：

```sql
select c1, c2, c3
from index_name
where (
    c1 = 1
        and
    c5 not like 'prefix%'
    )
   or (
    c2 in ('x', 'y')
        and
    c3 between '2026-01-01' and '2026-02-01'
        and
    c4 >= 100
    )
order by ctime desc, _id asc
limit 50 offset 20
```

`_id` 是 ES 的文档主键，当前只支持按 `_id` 更新的 `UPDATE`（表别名可选）：

```sql
update index_name t
set t.status = 'done', t.score = 100
where t._id = 'doc-1'
```

## 连接与读写

URL 支持 `jdbc:es://localhost:9200` 和 `jdbc:elasticsearch://localhost:9200`，两者行为相同。 也可以使用
`jdbc:es://localhost:9200?user=elastic&password=secret`。同时提供 URL 参数和 `Properties` 时，`Properties` 优先。未提供凭据时不发送
Basic Auth。当前 URL 使用 HTTP。

通过 Kibana 转发时，使用 `jdbc:kibana://host[:port]/<path>?&config=<base64_config>`，其中路径应填写实际代理入口。
将下列 JSON 按 UTF-8 编码为单行标准 Base64，填入 `config` 参数。

```json
{
  "dotenv_path": "/path/to/.env",
  "scheme": "https",
  "method": "POST",
  "query_params": {"path": "$path", "method": "$method"},
  "headers": {"cookie": "${env.kibana_cookie}"}
}
```

`scheme` 默认 `https`。`method` 指定向 Kibana 发送请求的 HTTP 方法。`query_params` 和 `headers` 的值中，
`$path` 和 `$method` 取自本次 ES 请求，`${env.cookie}` 取自 `.env` 中的 `cookie` 属性。
省略 `dotenv_path` 时驱动自动探查 `.env`。搜索 JSON 和批量写入 NDJSON 都按原文转发。

默认请求头为 `accept: text/plain, */*; q=0.01`、`kbn-xsrf: kibana`、`content-type: application/json`
及 `origin: <scheme>://<host>[:port]`。`headers` 可覆盖同名默认头，名称忽略大小写。

可重复添加 `index` URL 参数限制可见和可查询的 index，例如 `jdbc:es://localhost:9200?index=some%25index&index=some_index2`
。多个模式取并集；仅 `%` 匹配任意长度字符串，`_` 是普通字符。URL 中标准写法是 `%25`，驱动也接受未编码的裸 `%`（例如
`index=some%index`）。未配置 `index` 时不限制；不匹配的 index 不会出现在表、字段、主键及索引元数据中，直接查询会被拒绝。此限制由驱动实现，不是
Elasticsearch 服务端权限控制。设置 `index` 后，批量字段枚举只读取命中的 index mapping，不再请求全量 `/_mapping`。大集群在 IDEA 中刷新时建议设置足够窄的 `index` 模式；未设置或使用 `index=%25` 等价于允许全量 index，可能使 IDEA 的目录同步负载过高。

支持单 index 的 `SELECT`、列名或 `*`、`WHERE` 中的括号、`AND/OR`、比较、`LIKE/NOT LIKE`、`IN/NOT IN`、`BETWEEN`、`IS NULL`、多列
`ORDER BY`、`LIMIT/OFFSET`。未写 `LIMIT` 时请求 `size: 500`。`%`/`_` 分别转换为 ES wildcard 的 `*`/`?`。普通列从 `_source`
读取，点号路径支持嵌套字段，缺失字段返回 `null`；`_id` 从 hit 元数据读取。`SELECT *` 会返回 `_id` 作为第一列（供 IDEA 等客户端识别主键），再展开
`_source`。

`WHERE` 中的 `=`、`!=`、`<>`、`IN`、`NOT IN` 优先使用 mapping 中的 `keyword` 字段，`LIKE`、`NOT LIKE` 优先使用
`text` 字段。原字段类型匹配时直接使用，否则优先选择同名类型的多字段（如 `name.keyword`），再按名称选择其他同类型多字段。
显式指定多字段时保留该路径。没有合适的字段或没有 mapping 读取权限时沿用原字段。`LIKE` 在 `text` 字段上匹配分词后的索引词项。

`ORDER BY name` 会优先使用启用了 `doc_values` 的 `keyword` 字段或子字段。可以写 `SELECT name.keyword AS exact_name FROM users`
查看多字段的值，也可以按 `exact_name` 排序。多字段通过 Search `fields` 读取，需要 Elasticsearch 7.10 或更新版本以及启用 `_source`。
单值返回标量，多值返回列表，缺失返回 `NULL`。

每个物理连接按索引名或别名缓存最近使用的 64 份 mapping，成功读取后缓存 1 分钟。同一目标并发首次读取或刷新时合并请求，
精确索引的 `getColumns()` 与查询共用缓存。字段改写和 JDBC 列类型使用同一份 mapping。显式投影的列类型在空结果、`TOP 0`、
全 `NULL` 以及 Scroll 续页中保持一致。`SELECT *` 仍从结果发现列，已映射的列使用 mapping 类型。
ES 7.10 及以上通过 Search `fields` 以 ISO 格式读取日期。ES 7.0–7.9 从 `_source` 读取 ISO 日期或 epoch millis。
二进制列从 `_source` 解码。多值字段保留列表。mapping 请求遇到 `401` 或 `403` 时，查询按原字段执行并从结果推断类型，
可通过 `Statement.getWarnings()` 查看原因。

使用 `WHERE MATCH(message, 'connection timeout')` 做全文检索，或用 `WHERE MATCH_PHRASE(message, 'connection timeout')`
匹配分词后顺序和位置符合的短语（默认 `slop = 0`）。两者都优先选择 `text` 字段，支持绑定参数并与其他 `WHERE` 条件组合。
可用 `ORDER BY SCORE() DESC` 按相关性从高到低排序。省略方向时默认 `ASC`。`SELECT` 中可显式选择 `_score` 查看分数。

### EQL 风格的字符串条件

```sql
SELECT * FROM records WHERE my_field IN ("Value-1", "VALUE2", "VAL3");
SELECT * FROM records WHERE my_field NOT IN~ ('value-1', 'value2', 'val3');
SELECT * FROM records WHERE my_field : ('value-*', 'value2', 'val?');
SELECT * FROM records WHERE my_field LIKE ('Value-*', 'VAL?');
SELECT * FROM records WHERE my_field LIKE~ ('value-*', 'val?');
SELECT * FROM records WHERE my_field REGEX ('[vV]alue-[0-9]', 'VAL3');
SELECT * FROM records WHERE my_field REGEX~ 'value-[0-9]';
```

`IN~` / `NOT IN~` 对列表做忽略大小写的精确匹配。`:` 做忽略大小写的通配符匹配。列表中任意一项匹配即满足条件，否定条件排除缺失字段。
扩展语法优先使用 mapping 的 `keyword` 字段或子字段，支持单引号、双引号和 `PreparedStatement` 的 `?` 参数。
`LIKE` 列表、`LIKE~` 和 `:` 使用 `*`、`?`。普通 SQL `LIKE 'prefix%'` 使用 `%`、`_`。
`REGEX` / `REGEX~` 使用 Elasticsearch 的 Lucene 正则语法，匹配整个索引词项。`~` 和 `:` 依赖 ES 7.10+ 的
`case_insensitive`，字符类中的字母范围遵循 ES 行为，如 `[a-z]` 不会自动覆盖大写字母。

`SELECT TOP 2 first_name, last_name, emp_no FROM emp` 最多返回两行，也支持 `SELECT TOP 2 * FROM emp`。
`TOP` 接受非负整数，`TOP 0` 返回空结果集。`TOP` 与 `LIMIT`、`WITH SCROLL` 互斥。

### 嵌套对象查询

```sql
SELECT _id FROM records
WHERE NESTED(c_nested, c_nested.a > 1 AND c_nested.b = 'Alice');

SELECT _id FROM records
WHERE NESTED(c_nested, c_nested.a > 1 AND c_nested.b = 'Alice', 'max')
ORDER BY SCORE() DESC;
```

`c_nested` 必须在 mapping 中声明为 `nested`。条件使用完整字段路径，上例要求同一个嵌套对象同时满足两个条件，结果返回匹配的父文档。
第三个参数可省略，默认使用 `avg`。可传入字符串 `'avg'`、`'max'`、`'min'`、`'sum'` 或 `'none'` 控制嵌套对象评分如何计入父文档。

### `SEARCH_AFTER` 分页

```sql
SELECT * FROM records ORDER BY updated_at DESC, biz_id ASC LIMIT 100;
SELECT * FROM records ORDER BY updated_at DESC, biz_id ASC
SEARCH_AFTER (1796947200000, '001') LIMIT 100;
```

第一页使用普通 `SELECT`。在关闭结果集前，用 `resultSet.unwrap(EsPageInfo.class).getLastSortValues()` 取得最后一条返回记录的原始排序值。
`EsPageInfo` 位于 `org.dreamcat.elasticsearch.jdbc`。空列表表示没有可用的分页边界。排序字段可以不出现在投影里。
下一页可以写 `SEARCH_AFTER (?, ?)`，用 `PreparedStatement.setObject()` 按顺序绑定这些值。排序元组支持数字、字符串、布尔值和 `NULL`。
每页使用相同的索引、过滤条件和排序，最后一个排序字段应能唯一打破并列。此方式不创建快照，两页间的写入可能造成重复或漏行。
索引 mapping 或别名指向发生变化时，缓存刷新可能改变字段改写结果。各页可显式指定相同的精确字段以固定字段路径。
`SEARCH_AFTER` 必须跟在 `ORDER BY` 后、`LIMIT` 前，与 `OFFSET`、`WITH SCROLL`、`COUNT` 互斥。

### 命名 Scroll

```sql
SELECT _id, updated_at, biz_id FROM records
WITH SCROLL records_export KEEP ALIVE '1m' BATCH SIZE 100;

FETCH SCROLL records_export;
FETCH SCROLL records_export KEEP ALIVE '2m';
CLOSE SCROLL records_export;
```

开启时立即返回首批。未指定 `ORDER BY` 时按 `_doc` 扫描。需要按文档 ID 排序时，使用启用 `doc_values` 的副本字段。
`BATCH SIZE` 决定每批大小，`KEEP ALIVE` 是两次请求之间服务端保留游标的时长。`FETCH` 省略 `KEEP ALIVE` 时沿用最近一次设置。
`WITH SCROLL` 与 `LIMIT`、`OFFSET`、`SEARCH_AFTER`、`COUNT` 互斥。导出时显式列名可保持表头稳定，`SELECT *` 按批发现字段。

游标名使用 `[A-Za-z_][A-Za-z0-9_]*`，大小写不敏感，同一连接内不可重复开启。同一连接的不同 `Statement` 可以并行操作不同游标。
同一游标正在开启、续页或关闭时，其他 `FETCH` / `CLOSE SCROLL` 会收到 `SQLTransientException`。各线程应使用各自的 `Statement` 和 `ResultSet`。
关闭结果集只释放当前批。读到空批时驱动自动清理，提前停止时可执行 `CLOSE SCROLL`，它返回更新计数 `0`。关闭连接会等待在途 Scroll 操作并清理剩余游标。
若续页请求失败且服务端进度无法确定，该游标只能关闭后重新开启。服务端确认过期时驱动移除本地游标，名称可以重用。
开启时 `Statement.setMaxRows()` 可以缩小实际批大小，续页时小于该批大小的设置会报错。

### 其他查询语法

`WHERE` 支持按命中条件的数量筛选。例如，以下查询要求三个条件至少命中两个。

```sql
SELECT * FROM records
WHERE (
    CASE WHEN c_text1.keyword = 'v1' THEN 1 ELSE 0 END
  + CASE WHEN c_text2 = 'v2' THEN 1 ELSE 0 END
  + CASE WHEN c_keyword3.text like '%v3%' THEN 1 ELSE 0 END
) >= 2
```

每项必须是 `CASE WHEN <条件> THEN 1 ELSE 0 END`，多项用 `+` 相加，比较使用 `>=`，右侧为整数。驱动把各个
`WHEN` 条件放进 `bool.should` 并设置 `minimum_should_match`。设 `x` 为 `CASE` 项数，门槛必须满足 `1 <= n < x`；
不满足时驱动报语法错误。因此至少需要两项 `CASE`。

`SELECT COUNT(*) FROM records` 和 `SELECT COUNT(1) AS total FROM records WHERE score >= 100` 调用 ES `_count` API，
返回单行非空 `BIGINT`。`WHERE` 支持与普通查询相同的条件和参数绑定。`LIMIT/OFFSET` 作用于聚合结果。

显式查询 `_source`（例如 `SELECT _id, _source FROM records`）会返回完整文档的 JSON 字符串，JDBC 类型为 `LONGVARCHAR`，
类型名为 `json`。当 Elasticsearch 未返回 `_source` 时，该列为 `NULL`。

支持单 index 的按主键 `UPDATE`：`UPDATE index [AS] alias SET col = <literal>, ... WHERE _id = <literal>`。`SET` 目标可带表别名前缀，
值只支持字面量；`WHERE` 必须包含且仅包含一个主键 `_id` 的等值条件（可带别名前缀），其余列上的等值条件会被接受但忽略（IDEA 会带上全部旧值做
并发校验），`SET _id`、非等值条件、重复 `_id` 条件都会被明确拒绝。执行时调用 ES
`_update` API 的 `doc` 局部更新：受影响行数在 `updated`/`noop` 时为 1，文档不存在时为 0；不传 `refresh`，遵循 ES 近实时可见性。

`PreparedStatement` 支持 `SELECT` 与按主键 `UPDATE` 的 `?` 参数绑定（把参数值渲染为字面量后走同一套校验），并支持 `addBatch`/`executeBatch`；
`SET` 值可为 `NULL`。ES 没有多文档事务，`setAutoCommit(false)`、`commit`、`rollback` 作为 no-op 接受，以兼容 IDEA 等客户端的提交流程，
每条更新仍由 ES 单文档 `_update` 原子执行。

不支持子查询、JOIN、其他聚合、`GROUP BY`、`HAVING`、`DISTINCT`、UNION、除按主键 `UPDATE` 外的写操作（如 `INSERT`、`DELETE`、按条件更新）。不支持的 JDBC 方法抛
`SQLFeatureNotSupportedException`。结果集只读、仅向前遍历，一次 Search 请求读取一页；ES 的 `index.max_result_window` 限制仍适用。

IDEA 生成的 catalog 限定名与表别名也可用，例如 `SELECT t.* FROM "es-dev-test".some_index t`。catalog 必须是当前 ES
cluster；表别名前缀会从查询字段中去掉。为兼容 IDE 的连接保活探测，无 `FROM` 的纯常量 `SELECT`（可带列别名或 `LIMIT 1`
）在驱动本地返回一行，不向 Elasticsearch 发请求。其他无 `FROM` 查询仍不支持。

## JDBC 元数据

`Connection.getMetaData()` 支持以下方法：

- `getCatalogs()`：ES cluster 名称作为 catalog。
- `getSchemas()`：ES 无 schema，返回空结果集。
- `getTables(...)`：由 `/_cat/indices` 返回 index。
- `getColumns(...)` 由 `/_mapping` 返回字段，含嵌套字段、多字段以及 `_id` 和 `_source` 伪列。
- `getPrimaryKeys(...)`：返回 `_id`。
- `getIndexInfo(...)`：返回 mapping 中未设置 `index: false` 的字段。

## 在 IntelliJ IDEA Database 中使用

执行 `./gradlew elasticsearch-jdbc-driver:shadowJar`，在 IDEA Database 创建自定义 JDBC Driver：

- Driver Files 添加 `elasticsearch/build/libs/elasticsearch-jdbc-driver-0.1-SNAPSHOT-all.jar`
- Driver Class 填 `org.dreamcat.elasticsearch.Driver`
- URL 模板填 `jdbc:es://{host::localhost}?[:{port::9200}][\?<&,user={user},password={password},{:identifier}={:param}>]` 和 `jdbc:kibana://{host::localhost}?[:{port::9200}]/{database::}[\?<&,user={user},password={password},{:identifier}={:param}>]`
