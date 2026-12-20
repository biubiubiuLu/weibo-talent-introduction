# Plan 01：深度发现源头学科精准过滤（OpenAlex 子领域排除 + arXiv 主分类拦截）

## 需求描述

- **可观察结果**：
  1. OpenAlex 在 `RND_TARGET` 学科范围下检索论文时，在请求 `filter` 中自动排除 `3103`（Astronomy and Astrophysics）、`3106`（Nuclear and High Energy Physics）、`3108`（Radiation）、`3109`（Statistical and Nonlinear Physics）四个子领域，保留 `3102/3104/3105/3107`（声学/凝聚态/仪器/光学与原子分子）及其他 5 个工程研发大类（`15/17/21/22/25`）。
  2. arXiv 解析 Atom XML 中的 `<arxiv:primary_category term="..."/>` 写入 `PaperMetadata.primaryCategory`；当运行在 `RND_TARGET` 学科范围且无手工关键词覆盖时，直接跳过主分类命中排除名单（`math.*`、`math-ph`、`quant-ph`、`hep-*`、`astro-ph*`、`gr-qc`、`nucl-*`、`nlin.*`、`q-bio.*`、`econ.*`、`q-fin.*`、`stat.ME/AP/TH`、`physics.med-ph/soc-ph/ed-ph/hist-ph/pop-ph/bio-ph/geo-ph/ao-ph/space-ph`）的交叉挂靠论文，不进入 PDF 下载和作者提取。
  3. 同步检查点（`discovery_source_cursor`）与连续流水线流（`discovery_collection_stream`）对查询语义发生变化的 `OPENALEX` / `ARXIV` 源自动隔离旧游标，不沿用旧查询条件的翻页位置。
- **严禁改变的行为**：
  1. `subjectScope == null` 或未知 scope 时，`OpenAlexDataSource` 与 `ArxivDataSource` 保持原样查询行为，不做任何过滤。
  2. 手工传入 `keywords` 检索时，arXiv 保持 `keywords` 优先，不因默认 `RND_TARGET` 类别拦截用户显式关键词检索；OpenAlex 保持 `keywords` + `openAlexFilterParts` 既有拼接顺序。
  3. arXiv 翻页游标 `nextCursor` 必须继续按原始条目数 `rawEntryCount` 推导（即使整页论文被年份或主分类过滤清空，仍能正常向后翻页，不得误判穷尽或死循环）。
  4. `CORE`、`CROSSREF`、`ORCID`、`EUROPE_PMC`、`PMC_OA` 的检查点 key 与查询行为完全不变。
- **不在本计划范围（Out of Scope）**：
  - 不修改 ES mapping 或新增 ES 字段（留给 Plan 02/03）。
  - 不修改 `ExpertClassificationService` 或 `DiscoveryAdmissionPolicy`（留给 Plan 04）。
  - 不改动前端 UI。

## 关键不变量

### Invariant I-1: 学科范围唯一声明源（`SubjectScopeCatalog`）
- Rule: OpenAlex 排除的物理 subfield ID 集合（`3103, 3106, 3108, 3109`）、保留的物理 subfield ID 集合（`3102, 3104, 3105, 3107`）、以及 arXiv 排除主分类判定逻辑只能在 `SubjectScopeCatalog` 中唯一声明；各 DataSource 禁止硬编码学科名单。
- Applies to: `SubjectScopeCatalog.kt`, `OpenAlexDataSource.kt`, `ArxivDataSource.kt`
- Violation consequence: 源头抓取与后续分类/补全口径分叉，导致抓回后又被拦截或漏拦。
- 来源: original（延续 `SubjectScopeCatalog.kt` I4-1 设计）

### Invariant I-2: OpenAlex wire filter 语法与多值排除实测一致
- Rule: `SubjectScopeCatalog.openAlexFilterParts(RND_TARGET)` 返回 `listOf("primary_topic.field.id:22|31|17|25|21|15", "primary_topic.subfield.id:!3103|!3106|!3108|!3109")`（已于 2026-12-20 线上 OpenAlex `/works` 实测有效：`count = 4,533,295` vs 原 `4,982,386`）。`scope == null` 或未知 scope 仍返回 `emptyList()`。
- Applies to: `SubjectScopeCatalog.kt`, `OpenAlexDataSource.kt`
- Violation consequence: OpenAlex 返回 400 或排除不生效。
- 来源: original

### Invariant I-3: arXiv 主分类过滤不破坏 `rawEntryCount` 翻页契约
- Rule: `ArxivDataSource.result(...)` 在单条目循环中解析 `<arxiv:primary_category term="..."/>` 写入 `PaperMetadata.primaryCategory`；仅当 `criteria.keywords.isEmpty()` 且 `SubjectScopeCatalog.isExcludedArxivPrimaryCategory(criteria.subjectScope, primaryCategory)` 为 true 时 `continue` 跳过该条目。缺失 `primaryCategory` 时 fail-open 保留（记为 `null`，不丢弃合法旧格式条目）。`nextOffset` 仍严格按 `position.offset + rawEntryCount` 计算，禁止按过滤后的 `papers.size` 计算。
- Applies to: `ArxivDataSource.kt`, `PaperMetadata.kt`
- Violation consequence: 过滤后页数小于 `pageSize` 会错误触发翻页停滞或遗漏后续时间窗论文。
- 来源: original

### Invariant I-4: 同步 `sourceKey` 与队列 `queueQueryHash` 双路径游标隔离
- Rule: 在 `DiscoveryCheckpointCodec.sourceCanonicalCriteria(sourceName, criteria)` 中，仅当 `criteria.subjectScope == SubjectScopeCatalog.RND_TARGET` 时，对 `OPENALEX` 追加 `;oaSubfieldExcl=v1`、对 `ARXIV` 追加 `;arxivPrimaryFilter=v1`（仅在 `criteria.keywords.isEmpty()` 时，或统一随 `RND_TARGET` 隔离）；`ORCID` 保持既有 `;orcidQueryEncoding=uri-v1` 不变；其余来源与 `subjectScope != RND_TARGET` 保持与 `canonicalCriteria(criteria)` 逐字一致。因为 `ExpertDiscoveryService.queueQueryHash` 与 `DiscoveryCheckpointCodec.sourceKey` 均调用 `sourceCanonicalCriteria`，两路径自动同步隔离旧 cursor。
- Applies to: `DiscoveryCheckpointCodec.kt`, `ExpertDiscoveryService.kt`（只读复用）
- Violation consequence: 若只改查询不隔离 `sourceCanonicalCriteria`，旧 OpenAlex cursor 或 arXiv offset 会在新查询结果集上错位甚至报 400。
- 来源: K-discovery-scope-query-and-admission（2026-12-20 复核：当前 `ExpertDiscoveryService.queueQueryHash:2317` 已调用 `sourceCanonicalCriteria`）

## 现状审计

### 1. 发现查询与检查点存储（`discovery_source_cursor` / `discovery_collection_stream`）
- Schema/mapping:
  - `discovery_source_cursor.source_name` 为 `VARCHAR(50)`，`DiscoveryCheckpointCodec.sourceKey` 格式 `<SOURCE>:v2:<24位SHA256>`（最大长度受 `MAX_SOURCE_NAME_LENGTH = 50` 校验）。
  - `discovery_collection_stream.query_hash` 为 `CHAR(64)`（`ExpertDiscoveryService.queueQueryHash` 对 `sourceCanonicalCriteria` 做 SHA-256）。
- Write paths:
  1. `ExpertDiscoveryService.persistSourceCheckpoint`（`ExpertDiscoveryService.kt:199-237`）— 调用 `DiscoveryCheckpointCodec.sourceKey(sourceName, criteria)` 写入 `discovery_source_cursor`。
  2. `DiscoveryPipelineService.windowLoop`（`DiscoveryPipelineService.kt:712-720`）— 调用 `expertDiscoveryService.queueQueryHash(source, criteria)` 建流，并用 `queueLegacySeedCursor` 按 `sourceKey` 查找旧游标种子。
- Read paths:
  1. `ExpertDiscoveryService.loadSourceCheckpoint`（`ExpertDiscoveryService.kt:174-193`）— 按 `sourceKey` 读取同步游标。
  2. `ExpertDiscoveryService.queueLegacySeedCursor`（`ExpertDiscoveryService.kt:2335-2357`）— 按 `sourceKey` 读取旧同步检查点作队列首次种子。
- Interaction points:
  - 修改 `DiscoveryCheckpointCodec.sourceCanonicalCriteria` 会同时影响 `sourceKey`、`queueQueryHash` 与 `queueLegacySeedCursor`，进而影响现有单测 `DiscoveryCheckpointCodecTest.kt:92` 和 `ExpertDiscoveryServiceTest.kt:3156-3161`（两者显式断言了 `OPENALEX` 的 `sourceCanonicalCriteria` 与 `queueQueryHash` 等于裸 `canonicalCriteria`）。本计划必须同步更新这两处测试断言。

### 2. 论文源查询构造（`OpenAlexDataSource` / `ArxivDataSource`）
- `OpenAlexDataSource.buildFilter`（`OpenAlexDataSource.kt:248-261`）：直接 `parts += SubjectScopeCatalog.openAlexFilterParts(criteria.subjectScope)`，无须改 `OpenAlexDataSource.kt` 本体即可生效。
- `ArxivDataSource.result`（`ArxivDataSource.kt:184-242`）：使用 `DocumentBuilderFactory`（`isNamespaceAware = false`）解析 Atom XML，因此读取主分类标签名为 `entry.getElementsByTagName("arxiv:primary_category")`，取第 0 个节点的 `getAttribute("term")`；当前未解析该标签，也未存入 `PaperMetadata`。
- `PaperMetadata`（`PaperMetadata.kt:3-19`）：纯值对象，新增带默认值 `val primaryCategory: String? = null` 不破坏任何既有构造点。

## 实现方案

### Task 1: 扩展 `SubjectScopeCatalog` 物理子领域与 arXiv 主分类规则（遵循 I-1, I-2）
- 修改 `src/main/kotlin/com/weibo/talentintroduction/discovery/domain/SubjectScopeCatalog.kt`：
  - 新增常量：
    - `RND_TARGET_OPENALEX_EXCLUDED_SUBFIELD_IDS = listOf("3103", "3106", "3108", "3109")`
    - `RND_TARGET_OPENALEX_RETAINED_PHYSICS_SUBFIELD_IDS = listOf("3102", "3104", "3105", "3107")`
    - `RND_TARGET_OPENALEX_CORE_FIELD_IDS = listOf("15", "17", "21", "22", "25")`（非物理核心研发大类）
  - 新增只读查询方法供本计划及后续 Plan 03/04 共用：
    - `coreTargetOpenAlexFieldIds(): Set<String>`
    - `retainedPhysicsOpenAlexSubfieldIds(): Set<String>`
    - `excludedPhysicsOpenAlexSubfieldIds(): Set<String>`
    - `isExcludedArxivPrimaryCategory(scope: String?, primaryCategory: String?): Boolean`（仅在 `scope == RND_TARGET` 且 `primaryCategory` 非空时判断；命中前缀 `math.`, `hep-`, `astro-ph`, `nucl-`, `nlin.`, `q-bio.`, `econ.`, `q-fin.` 或精确值 `math`, `math-ph`, `quant-ph`, `gr-qc`, `stat.ME`, `stat.AP`, `stat.TH`, `physics.med-ph`, `physics.soc-ph`, `physics.ed-ph`, `physics.hist-ph`, `physics.pop-ph`, `physics.bio-ph`, `physics.geo-ph`, `physics.ao-ph`, `physics.space-ph` 返回 `true`）。
  - 更新 `openAlexFilterParts(scope)`：当 `scope == RND_TARGET` 时返回 `listOf("primary_topic.field.id:22|31|17|25|21|15", "primary_topic.subfield.id:!3103|!3106|!3108|!3109")`。

### Task 2: 隔离 OpenAlex / arXiv 新查询的检查点与队列流哈希（遵循 I-4）
- 修改 `src/main/kotlin/com/weibo/talentintroduction/discovery/service/DiscoveryCheckpointCodec.kt`：
  - 在 `sourceCanonicalCriteria(sourceName, criteria)` 中：
    - `ORCID` 保持原有 `;orcidQueryEncoding=uri-v1`；
    - `OPENALEX` 当 `criteria.subjectScope == SubjectScopeCatalog.RND_TARGET` 时追加 `;oaSubfieldExcl=v1`；
    - `ARXIV` 当 `criteria.subjectScope == SubjectScopeCatalog.RND_TARGET && criteria.keywords.isEmpty()` 时追加 `;arxivPrimaryFilter=v1`；
    - 其他来源与 `subjectScope != RND_TARGET` 保持原 `canonical` 不变。

### Task 3: `PaperMetadata` 新增 `primaryCategory` 且 `ArxivDataSource` 源头解析与拦截（遵循 I-1, I-3）
- 修改 `src/main/kotlin/com/weibo/talentintroduction/discovery/domain/PaperMetadata.kt`：
  - 末尾新增 `val primaryCategory: String? = null`（带默认值，向后兼容所有既有构造器）。
- 修改 `src/main/kotlin/com/weibo/talentintroduction/discovery/service/ArxivDataSource.kt`：
  - 在 `result(...)` 解析每个 `<entry>` 时读取 `entry.getElementsByTagName("arxiv:primary_category").item(0)` 的 `term` 属性（`trim().takeIf { it.isNotEmpty() }`）；
  - 当 `criteria.keywords.isEmpty() && SubjectScopeCatalog.isExcludedArxivPrimaryCategory(criteria.subjectScope, primaryCategory)` 为 true 时 `continue` 跳过，不加入 `papers`；
  - 将 `primaryCategory` 传入 `PaperMetadata(..., primaryCategory = primaryCategory)`；
  - 确认 `nextOffset = position.offset + rawEntryCount` 与时间窗推进逻辑不受过滤影响。

### Task 4: 更新与补充单元测试
- `SubjectScopeCatalogTest.kt`：验证 OpenAlex 新 filter 片段、物理保留/排除 subfield 集合互斥且完整覆盖、arXiv 主分类保留（`cs.LG`/`cond-mat.mtrl-sci`/`physics.optics`/`physics.app-ph`）与排除（`math.NA`/`quant-ph`/`hep-ph`/`astro-ph.CO`/`physics.med-ph`）用例。
- `DiscoveryCheckpointCodecTest.kt`：验证 `RND_TARGET` 下 `OPENALEX` 与 `ARXIV`（无关键词）新 key 与旧 `canonical` 隔离，`ARXIV` 有关键词时不受影响，`subjectScope=null` 及 `CORE`/`CROSSREF` 不受影响。
- `OpenAlexDataSourceTest.kt`：验证 `RND_TARGET` 请求真实 URL 包含 `primary_topic.subfield.id:!3103|!3106|!3108|!3109`，`subjectScope=null` 不包含。
- `ArxivDataSourceTest.kt`：验证解析 `<arxiv:primary_category>`、`RND_TARGET` 下跳过 `math.OC`/`quant-ph`/`physics.med-ph` 而保留 `cond-mat.mtrl-sci`/`physics.optics`/`physics.app-ph`、整页被过滤时 `nextCursor` 仍按 `rawEntryCount` 推进、以及带 `keywords` 时不拦截。
- `ExpertDiscoveryServiceTest.kt`：同步更新 L3156–3161 对 `OPENALEX` 在 `RND_TARGET` 下的 `sourceKey`/`queueQueryHash` 隔离断言。

## 变更文件清单

| # | 文件路径 | 变更类型 |
|---|---|---|
| 1 | `src/main/kotlin/com/weibo/talentintroduction/discovery/domain/SubjectScopeCatalog.kt` | 修改 |
| 2 | `src/main/kotlin/com/weibo/talentintroduction/discovery/service/DiscoveryCheckpointCodec.kt` | 修改 |
| 3 | `src/main/kotlin/com/weibo/talentintroduction/discovery/domain/PaperMetadata.kt` | 修改 |
| 4 | `src/main/kotlin/com/weibo/talentintroduction/discovery/service/ArxivDataSource.kt` | 修改 |
| 5 | `src/test/kotlin/com/weibo/talentintroduction/discovery/domain/SubjectScopeCatalogTest.kt` | 修改 |
| 6 | `src/test/kotlin/com/weibo/talentintroduction/discovery/service/DiscoveryCheckpointCodecTest.kt` | 修改 |
| 7 | `src/test/kotlin/com/weibo/talentintroduction/discovery/service/OpenAlexDataSourceTest.kt` | 修改 |
| 8 | `src/test/kotlin/com/weibo/talentintroduction/discovery/service/ArxivDataSourceTest.kt` | 修改 |
| 9 | `src/test/kotlin/com/weibo/talentintroduction/discovery/service/ExpertDiscoveryServiceTest.kt` | 修改 |

（共 9 个文件，≤ 10；仅触及 `discovery` 1 个子系统；0 新增存储字段。）

## 验收标准

- I-1: `rg -n "3103|3106|3108|3109|physics\.med-ph|quant-ph" src/main/kotlin/` 仅命中 `SubjectScopeCatalog.kt`。
- I-2: `OpenAlexDataSourceTest` 断言 `RND_TARGET` 请求 URL 精确包含 `primary_topic.field.id:22|31|17|25|21|15,primary_topic.subfield.id:!3103|!3106|!3108|!3109`，且 `subjectScope=null` 不含 `subfield.id`。
- I-3: `ArxivDataSourceTest` 断言 `math.OC`/`quant-ph`/`physics.med-ph` 条目被跳过，`physics.app-ph`/`physics.optics`/`cond-mat.mtrl-sci` 保留并携带 `primaryCategory`，且整页被过滤清空时 `nextCursor` 等于 `rawEntryCount`（非 null）。
- I-4: `DiscoveryCheckpointCodecTest` 与 `ExpertDiscoveryServiceTest` 断言 `OPENALEX` 与无关键词 `ARXIV` 在 `RND_TARGET` 下的 `sourceKey` 与 `queueQueryHash` 均与旧 canonical 不同，且长度 `<= 50`。
- 回归命令：`JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-11.jdk/Contents/Home mvn test -Dtest=SubjectScopeCatalogTest,DiscoveryCheckpointCodecTest,OpenAlexDataSourceTest,ArxivDataSourceTest,ExpertDiscoveryServiceTest,DiscoveryPipelineServiceTest` 全绿。

## 人工验收清单

### A-1: OpenAlex 源头排除高能/天文/统计/辐射物理论文
- 前置条件: 部署 Plan 01，开启 `OPENALEX` 与默认 `RND_TARGET` 深度发现。
- 操作步骤:
  1. 触发一次默认深度发现（无手工关键词）。
  2. 查看服务端日志或请求监控中发往 `api.openalex.org/works` 的请求 URL。
- 预期结果: 请求参数包含 `primary_topic.field.id:22|31|17|25|21|15,primary_topic.subfield.id:!3103|!3106|!3108|!3109`，HTTP 返回 200 且正常拉取论文。
- 覆盖: 需求描述第 1 条、I-2

### A-2: arXiv 源头拦截交叉挂靠数学/量子/医学物理论文且保留光学/凝聚态/应用物理
- 前置条件: 部署 Plan 01，开启 `ARXIV` 深度发现。
- 操作步骤:
  1. 触发一次默认深度发现（无手工关键词），拉取至少 1 页 `ARXIV` 论文。
  2. 抽检该批次 `discovery_paper_archive_record`（或 `discovery_paper_job.metadata_json`）中 `source_name='ARXIV'` 的记录。
- 预期结果: 每条记录 `metadata_json` 中 `primaryCategory` 非空，不含 `math.*`、`quant-ph`、`hep-*`、`astro-ph*`、`physics.med-ph`；可见 `cs.*`、`cond-mat.*`、`physics.optics`、`physics.app-ph` 论文正常入队。
- 覆盖: 需求描述第 2 条、I-3

### A-3: 手工关键词发现回归不受默认拦截影响
- 前置条件: 部署 Plan 01。
- 操作步骤:
  1. 调用 `POST /api/expert-discovery/run/by-keyword?keywords=quantum+computing&sources=ARXIV`。
- 预期结果: 正常返回并采集命中关键词的 arXiv 论文（即使主分类为 `quant-ph`），不报错、不把结果误清空。
- 覆盖: 严禁改变的行为第 2 条

### A-4: 队列与检查点游标隔离验证
- 前置条件: 库中存在部署前的 `discovery_source_cursor`（`OPENALEX` / `ARXIV`）与 `discovery_collection_stream` 记录。
- 操作步骤:
  1. 部署 Plan 01 后执行一轮采集。
  2. 查询 `discovery_source_cursor` 与 `discovery_collection_stream`。
- 预期结果: `OPENALEX` 与 `ARXIV` 生成了新的 `source_name`/`query_hash` 行（旧行原样保留作备份），未复用旧游标报 400 或卡死；`ORCID`/`CROSSREF`/`CORE` 游标 key 未变化。
- 覆盖: 需求描述第 3 条、严禁改变的行为第 4 条、I-4
