# Plan 03：OpenAlex 学科权重计算与 `disciplineProfile` 三层写入合并

## 需求描述

- **可观察结果**：
  1. `OpenAlexDataSource.parseAuthorBase` 在不增加任何额外 HTTP 请求的前提下，从已有 `/authors` 响应的 `topics`（含 `count`、`field.id`、`subfield.id`）计算出结构化 `ExpertDisciplineProfile`（`primaryFieldId`、`primarySubfieldId`、`targetFieldShare`、`medicineShare`、`researchSubfieldIds`），并修复单条 topic 缺 `field.id` 时整组 `researchFieldIds` 被置空的脆弱逻辑。
  2. 深度发现新入库 arXiv 论文作者时，`ExpertDiscoveryService.buildProfile/toIndexMap` 将 `PaperMetadata.primaryCategory` 写入 `disciplineProfile.arxivPrimaryCategory`；后续 OpenAlex 学术补全经 `updateExpertAcademicFields` 写三层 ES 时，将新计算出的 OpenAlex 字段与既有 `profile.disciplineProfile?.arxivPrimaryCategory` **合并写入**（绝不覆盖抹掉已有的 `arxivPrimaryCategory`）。
  3. 身份恢复与保留论文身份守卫（`DiscoveryIdentityRecoveryService`、`RetainedPaperIdentityService`）同步将 `disciplineProfile` 纳入旧学术字段检查列表。
- **严禁改变的行为**：
  1. OpenAlex 补全不增加额外 API 调用（仍仅消费 `/authors` 列表/详情既有响应体）。
  2. `ExpertClassificationService` 分类规则与 `VERSION` 在本计划内保持不变（Plan 04 再切换）。
  3. `updateExpertAcademicFields` 仍遵守 `K-enrichment-write-three-layers`：逐层 HEAD 检查后局部 `_update`，不创建缺失层，不推进根级 `updatedAt`，`null` 事实不擦除存量值。
  4. `toIndexMap` 与 `updateExpertAcademicFields` 仍经 `expertIndexWriterService.classificationNode(...)` 写分类，禁止直写 `ExpertClassification` 领域对象（`K-classification-localdatetime-wire-format`）。
- **不在本计划范围（Out of Scope）**：
  - 不更改 `ExpertClassificationService` 判定逻辑（Plan 04）。
  - 不对存量历史专家执行批量补全（Plan 05）。

## 关键不变量

### Invariant I-1: `targetFieldShare` 与 `medicineShare` 的确定性权重口径
- Rule: `OpenAlexDataSource.parseAuthorBase(node)` 遍历 `node.path("topics")` 中所有 `count > 0` 的 topic：
  - `totalCount` = 全部 `count > 0` topic 的 `count` 之和；若 `totalCount <= 0` 则 `disciplineProfile = null`。
  - 按归一化 `field.id` 聚合 `count` 之和，取最大者为 `primaryFieldId`（并列按数字 ID 升序确定性打破平局）；按归一化 `subfield.id` 聚合 `count` 之和，取最大者为 `primarySubfieldId`（并列按数字 ID 升序打破平局）。
  - 单个 topic 计入「有效目标研发」当且仅当：`fieldId in SubjectScopeCatalog.coreTargetOpenAlexFieldIds()`（`15/17/21/22/25`）**或** `subfieldId in SubjectScopeCatalog.retainedPhysicsOpenAlexSubfieldIds()`（`3102/3104/3105/3107`）。`targetFieldShare = round4(targetCount / totalCount)`。
  - 单个 topic 计入「临床医学域」当且仅当：`fieldId in setOf("27", "29", "35", "36")`。`medicineShare = round4(medicineCount / totalCount)`。
  - `researchSubfieldIds` = `topTopics`（前 5）中有效归一化 `subfield.id` 去重排序列表（不再因单条 topic 缺 ID 把整组置 null；`researchFieldIds` 同步改为过滤有效 ID 后去重排序，空集则为 `null`）。
- Applies to: `OpenAlexDataSource.kt`
- Violation consequence: 权重计算口径与 Plan 04 分类器或实盘排查统计不一致，导致光学/凝聚态/应用物理被误判为非目标研发。
- 来源: original

### Invariant I-2: `disciplineProfile` 跨来源合并写入不丢 `arxivPrimaryCategory`
- Rule:
  - 发现入库路径（`ExpertDiscoveryService.buildProfile` + `toIndexMap`）：当 `paper.primaryCategory` 非空时构造 `ExpertDisciplineProfile(arxivPrimaryCategory = paper.primaryCategory)` 并通过 `toEsMap()` 写入 ES；无 `primaryCategory` 时不写 `disciplineProfile` 键（绝不写空 map 或 null）。
  - 学术补全路径（`ExpertDiscoveryService.updateExpertAcademicFields`）：合并构造 `mergedDisciplineProfile`：OpenAlex 新字段非 null 时覆盖，同时保留 `arxivPrimaryCategory = enrichment.disciplineProfile?.arxivPrimaryCategory ?: profile.disciplineProfile?.arxivPrimaryCategory`；仅当 `mergedDisciplineProfile != null` 时写入 `doc["disciplineProfile"] = mergedDisciplineProfile.toEsMap()`。
- Applies to: `ExpertDiscoveryService.kt`
- Violation consequence: arXiv 专家经 OpenAlex 补全后丢失 `arxivPrimaryCategory`，或在无 OpenAlex 匹配时被写坏。
- 来源: K-enrichment-write-three-layers

### Invariant I-3: 身份恢复守卫同步感知 `disciplineProfile`
- Rule: `DiscoveryIdentityRecoveryService.academicFieldKeys` 与 `RetainedPaperIdentityService` 的 `LEGACY_ACADEMIC_FIELDS` 检查列表均追加 `"disciplineProfile"`（并在非空 Map 检查中把非空 Map 视为已存在学术字段）。
- Applies to: `DiscoveryIdentityRecoveryService.kt`, `RetainedPaperIdentityService.kt`
- Violation consequence: 带 `disciplineProfile` 的专家在身份修复路径漏判既有学术字段。
- 来源: original（Phase 1b grep 审计发现两处显式列举全部学术字段名）

## 现状审计

### 1. OpenAlex 作者补全解析（`OpenAlexDataSource.kt`）
- `OpenAlexDataSource.parseAuthorBase`（`OpenAlexDataSource.kt:771-803`）：
  - 当前取 `topTopics = topicsNode?.sortedByDescending { it.path("count").asInt(0) }?.take(5)`；
  - L775–781 用 `.takeIf { ids -> ids.all { it != null } }`，只要前 5 个 topic 里有 1 个缺失 `field.id`，整组 `researchFieldIds` 就变成 `null`；
  - `AuthorEnrichment`（L931–942）目前含 `hIndex`, `citationCount`, `worksCount`, `topics`, `recentWorkTitles`, `patentTitles`, `disciplineCategory`, `institutionType`, `lastPublicationYear`, `researchFieldIds`，需在末尾新增 `val disciplineProfile: ExpertDisciplineProfile? = null`（带默认值，兼容全部既有测试构造）。

### 2. ES 写入点（`ExpertDiscoveryService.kt`）
- Write path 1：`buildProfile`（L2839–2855）+ `toIndexMap`（L2867–2895）— 发现入库写 RAW 文档；当前未写 `disciplineProfile`。
- Write path 2：`updateExpertAcademicFields`（L3649–3697）— 三层（RAW / CANDIDATE / APPLICATION）学术字段唯一局部更新点；对发现档案走 painless script（校验 `identityVerification/email/givenNames/familyNames/externalIds` 不变后逐键覆写 `params.doc`），对非发现档案走普通 `{"doc": doc}`。
- Write path 3：`DiscoveryRecheckAcademicEvidenceService.collect`（`REUSE` 分支，L154–165）— 复用冻结 `ExpertProfile` 构造 `AuthorEnrichment`，若未显式传递 `disciplineProfile` 不会写库，仅在内存中保持默认 `null`；不阻塞本计划，且不改其接口。
- 学术字段白名单守卫（Phase 1b grep 确认）：
  - `DiscoveryIdentityRecoveryService.kt:57-60`
  - `RetainedPaperIdentityService.kt:153-155`

## 实现方案

### Task 1: `OpenAlexDataSource` 计算 `ExpertDisciplineProfile`（遵循 I-1）
- 修改 `src/main/kotlin/com/weibo/talentintroduction/discovery/service/OpenAlexDataSource.kt`：
  - `AuthorEnrichment` 末尾新增 `val disciplineProfile: ExpertDisciplineProfile? = null`。
  - 新增 `SUBFIELD_ID_PATTERN = Regex("(?:https://openalex\\.org/subfields/)?([0-9]+)")`。
  - 在 `parseAuthorBase(node)` 中按 I-1 计算 `primaryFieldId`、`primarySubfieldId`、`targetFieldShare`、`medicineShare`、`researchSubfieldIds` 并封装为 `ExpertDisciplineProfile`；修复 `researchFieldIds` 过滤有效 ID 后去重排序（不再因单项缺失把整组置 null）。

### Task 2: `ExpertDiscoveryService` 发现写入与补全三层合并（遵循 I-2）
- 修改 `src/main/kotlin/com/weibo/talentintroduction/discovery/service/ExpertDiscoveryService.kt`：
  - `buildProfile(paper, authorEmail, emailVerifiedLevel)`：当 `paper.primaryCategory?.trim()?.takeIf { it.isNotEmpty() }` 非空时设置 `disciplineProfile = ExpertDisciplineProfile(arxivPrimaryCategory = ...)`。
  - `toIndexMap(...)`：当 `profile.disciplineProfile?.toEsMap()?.takeIf { it.isNotEmpty() }` 非空时写入 `doc["disciplineProfile"] = ...`。
  - `updateExpertAcademicFields(profile, enrichment)`：合并 `enrichment.disciplineProfile` 与 `profile.disciplineProfile`（保留 `arxivPrimaryCategory`），写入 `doc["disciplineProfile"] = merged.toEsMap()` 并同步更新 `enrichedProfile = profile.copy(..., disciplineProfile = merged ?: profile.disciplineProfile)`。

### Task 3: 同步身份恢复守卫的学术字段清单（遵循 I-3）
- 修改 `src/main/kotlin/com/weibo/talentintroduction/discovery/service/DiscoveryIdentityRecoveryService.kt`（L57–60）追加 `"disciplineProfile"`。
- 修改 `src/main/kotlin/com/weibo/talentintroduction/discovery/service/RetainedPaperIdentityService.kt`（L153–155）追加 `"disciplineProfile"` 并在 `when (val value = source[it])` 中增加 `is Map<*, *> -> value.isNotEmpty()`。

### Task 4: 单元测试覆盖
- 修改 `OpenAlexDataSourceTest.kt`：
  - 数学为主（`26` 占 90% + `17` 占 10%）→ `primaryFieldId="26"`, `targetFieldShare=0.1`；
  - 光学/凝聚态物理（`3107` 占 70% + `3104` 占 30%）→ `primaryFieldId="31"`, `primarySubfieldId="3107"`, `targetFieldShare=1.0`；
  - 高能物理（`3106` 占 80% + `17` 占 20%）→ `primaryFieldId="31"`, `primarySubfieldId="3106"`, `targetFieldShare=0.2`；
  - 临床医学（`27` 占 60% + `17` 占 40%）→ `primaryFieldId="27"`, `medicineShare=0.6`, `targetFieldShare=0.4`；
  - 单个 topic 缺失 `field.id` 时其余有效 `field.id` 正常产出。
- 修改 `ExpertDiscoveryServiceTest.kt`：
  - 验证 arXiv 发现入库时 `toIndexMap` 写出 `disciplineProfile.arxivPrimaryCategory`；
  - 验证 `updateExpertAcademicFields` 写入三层 `disciplineProfile` 且保留既有 `arxivPrimaryCategory`；
  - 验证无 `primaryCategory` 的普通论文入库时不写空的 `disciplineProfile` 键。

## 变更文件清单

| # | 文件路径 | 变更类型 |
|---|---|---|
| 1 | `src/main/kotlin/com/weibo/talentintroduction/discovery/service/OpenAlexDataSource.kt` | 修改 |
| 2 | `src/main/kotlin/com/weibo/talentintroduction/discovery/service/ExpertDiscoveryService.kt` | 修改 |
| 3 | `src/main/kotlin/com/weibo/talentintroduction/discovery/service/DiscoveryIdentityRecoveryService.kt` | 修改 |
| 4 | `src/main/kotlin/com/weibo/talentintroduction/discovery/service/RetainedPaperIdentityService.kt` | 修改 |
| 5 | `src/test/kotlin/com/weibo/talentintroduction/discovery/service/OpenAlexDataSourceTest.kt` | 修改 |
| 6 | `src/test/kotlin/com/weibo/talentintroduction/discovery/service/ExpertDiscoveryServiceTest.kt` | 修改 |
| 7 | `src/test/kotlin/com/weibo/talentintroduction/discovery/service/DiscoveryIdentityRecoveryServiceTest.kt` | 修改 |

（共 7 个文件，≤ 10；1 个子系统 `discovery`；0 新建存储字段，复用 Plan 02 的 `disciplineProfile`。）

## 验收标准

- I-1: `OpenAlexDataSourceTest` 覆盖数学、光学/凝聚态、高能物理、临床医学、部分 topic 缺 `field.id` 五类用例，全部精确断言 `primaryFieldId`/`primarySubfieldId`/`targetFieldShare`/`medicineShare`/`researchSubfieldIds`。
- I-2: `ExpertDiscoveryServiceTest` 断言 arXiv 入库写出 `disciplineProfile.arxivPrimaryCategory`，OpenAlex 补全后 `doc["disciplineProfile"]` 同时包含 `primaryFieldId`/`targetFieldShare` 与保留下来的 `arxivPrimaryCategory`，且经过真实 JSON 序列化后可被 `ExpertDisciplineProfile.read(...)` 无损回读。
- I-3: `DiscoveryIdentityRecoveryServiceTest` 断言仅含 `disciplineProfile` 的文档也会触发既有的旧学术字段保护。
- 回归命令：`JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-11.jdk/Contents/Home mvn test -Dtest=OpenAlexDataSourceTest,ExpertDiscoveryServiceTest,DiscoveryIdentityRecoveryServiceTest,RetainedPaperIdentityServiceTest` 全绿。

## 人工验收清单

### A-1: 新发现 arXiv 专家入库携带 `disciplineProfile.arxivPrimaryCategory`
- 前置条件: Plan 02 + Plan 03 联合部署完成。
- 操作步骤:
  1. 触发一轮含 `ARXIV` 源的深度发现。
  2. 在 ES `orcid_info` 中按 `dataSource: "ARXIV"` 查最新入库的 5 条文档。
- 预期结果: 文档中存在 `disciplineProfile.arxivPrimaryCategory`（例如 `"cs.LG"`、`"cond-mat.mtrl-sci"`、`"physics.optics"`）。
- 覆盖: 需求描述第 2 条、I-2

### A-2: 学术补全写入三层 `disciplineProfile` 且不抹掉 `arxivPrimaryCategory`
- 前置条件: 存在一名同时带有 `arxivPrimaryCategory` 和可信 `openAlexAuthorId`/`orcid` 的新发现专家。
- 操作步骤:
  1. 等待自动补全 worker 完成该专家的补全任务（或触发补全）。
  2. 读取该专家在 `orcid_info` 与 `orcid_info_candidate`（若已晋升）的 `_source`。
- 预期结果: 两层文档的 `disciplineProfile` 均同时包含 `primaryFieldId`、`primarySubfieldId`、`targetFieldShare`、`medicineShare`、`researchSubfieldIds` 及原值未丢失的 `arxivPrimaryCategory`。
- 覆盖: 需求描述第 1、2 条、I-1、I-2、跨路径写入→读取验证
