# Plan 05：存量 CANDIDATE `disciplineProfile` 回填与受保护清理治理

## 需求描述

- **可观察结果**：
  1. 新增 `EnrichmentScope.DISCIPLINE_PROFILE_BACKFILL` 批量补全范围：专门扫描 `orcid_info_candidate` 中所有深度发现专家（含 `EMAIL-*` 主键，具备 `identityVerification.status` 且缺失 `disciplineProfile.primaryFieldId`），复用既有 OpenAlex 限流/预算控制和三层 `updateExpertAcademicFields` 写入 `disciplineProfile` 并触发 `revalidateDiscovery`。
  2. `ExpertRevalidationService.revalidateDiscovery(docId)` 补齐 `CONTACT_PROTECTED` 保护（与 `DiscoveryVerificationCommitService` 保持同一保护契约）：凡已在 `expert_contact`（按 `docId`、`orcid`、`email` 或 `expert_email_alias` 命中）建联外发的专家，即使按新版 `rnd-v4` 判为越界，也**绝不撤下其候选副本或覆写其历史联系人状态**（与 `APPLICATION`、`MANUAL_APPROVED`、`LEGACY_APPROVED` 并列为四重硬保护）。
  3. 配套一份可执行运维手册 `docs/runbooks/discovery-discipline-stock-cleanup.md`，给出「只读 dry-run 预览确认人数 → 执行 `DISCIPLINE_PROFILE_BACKFILL` 回填并清理非目标候选 → 抽检复核」的标准操作步骤。
- **严禁改变的行为**：
  1. 既有四种 `EnrichmentScope`（`DEFAULT`、`INSTITUTION_TYPE_BACKFILL`、`LAST_PUBLICATION_YEAR_BACKFILL`、`DISCOVERY_PENDING`）的过滤条件与语义完全不变。
  2. 清理动作**绝不删除** RAW 索引文档、APPLICATION 索引文档、`expert_contact`、`mail_record` 或任何邮件/审核历史；仅对未建联且非人工批准的越界候选执行既有的 `reconcileDiscoveryCandidate` 撤候选 + `expert_discovery_admission` 刷新为 `NEEDS_REVIEW`。
  3. 光学（`3107`）、凝聚态（`3104`）、仪器（`3105`）、声学（`3102`）及应用物理保留类候选不受清理影响。
- **不在本计划范围（Out of Scope）**：
  - 不对全库 10 万+ RAW（未进 CANDIDATE）执行全量 OpenAlex 补全（避免消耗过多 OpenAlex 额度；仅针对已进 CANDIDATE 的发现专家，实盘约 6,500–8,100 人，仅需约 140 次 OpenAlex LIST 请求）。
  - 不新增数据库表或 Flyway 迁移。

## 关键不变量

### Invariant I-1: `DISCIPLINE_PROFILE_BACKFILL` 精确命中发现候选且不排 `EMAIL-*`
- Rule: `buildDisciplineProfileBackfillFilters()` 查询 `ExpertIndexLevel.CANDIDATE` 时，条件为：
  - `must`: `exists(field = "identityVerification.status")`
  - `must_not`: `exists(field = "disciplineProfile.primaryFieldId")`
  - 严禁加入 `must_not prefix orcidId "EMAIL-"`（因为新发现专家主键均为 `EMAIL-*`，身份由 `enrichProfiles` 通过 `trustedOpenAlexAuthorId`/`trustedOrcid` 从 `identityVerification` 读取）。
  - 对无 OpenAlex ID 的发现候选，`enrichProfiles` 自然返回 `ProfileEnrichmentOutcome.NoId`，不发起外部请求。
- Applies to: `ExpertDiscoveryService.kt`
- Violation consequence: 若照抄 `DEFAULT` 过滤的 `must_not prefix EMAIL-`，将漏掉几乎全部近 30 天深度发现候选（8,113 人）。
- 来源: K-enrichment-excludes-email-id-experts（现网验证）

### Invariant I-2: 存量重验降级的四重硬保护
- Rule: `ExpertRevalidationService.revalidateDiscovery(docId)` 在判定是否撤下 CANDIDATE 副本时，必须同时遵守四重保护：
  1. `APPLICATION` 已存在（`applied == true`）→ 保持 `preserveApplication = true`，不撤候选、返回 `AlreadyPresent`；
  2. `expert_discovery_admission` 有效人工决定（`MANUAL_APPROVED` / `HOLD` / `REJECTED`）或 `LEGACY_APPROVED` → 原样尊重，不以自动规则覆盖或撤候选；
  3. **已建联保护（新增）**：若注入了 `expertContactRepository`（生产恒注入）且该专家已存在于 `expert_contact`（按 `docId`、`trustedOrcid`、归一化 `email` 或 `expert_email_alias` 命中），视为 `contactProtected = true`：绝不调用 `removeFromCandidateIndex` / 不撤候选副本，返回 `PromotionOutcome.AlreadyPresent`（与 `DiscoveryVerificationCommitService.contacted(...)` 保护口径一致）；
  4. 未命中上述保护且新版 `currentPolicy.blockingReasons` 非空 → 刷新 `expert_discovery_admission` 为 `NEEDS_REVIEW`，撤下 `CANDIDATE` 副本，保留 `RAW` 并写入最新 `expertClassification` 与 `filterRejectReason`。
- Applies to: `ExpertRevalidationService.kt`
- Violation consequence: 误撤已发过开发信或已进入跟进流程的专家，导致运营端联系人与候选库状态分裂。
- 来源: K-discovery-admission-read-write-parity, K-discovery-scope-query-and-admission

### Invariant I-3: 存量治理必须先只读 Dry-Run 再执行
- Rule: 运维手册强制要求在执行 `POST /api/expert-discovery/enrich?scope=DISCIPLINE_PROFILE_BACKFILL` 前，先运行只读统计/预览确认待补全与预计撤候选人数，并对 `APPLIED_OR_BASIC_PHYSICS` 保留类做抽样核对，确认零误杀后再触发线上回填。
- Applies to: `docs/runbooks/discovery-discipline-stock-cleanup.md`
- Violation consequence: 未预览直接触发线上批量降级，发生阈值配置错误时难以追溯。
- 来源: original

## 现状审计

### 1. 学术补全入口（`ExpertDiscoveryController.kt` + `ExpertDiscoveryService.kt`）
- `ExpertDiscoveryController.enrichExperts`（`ExpertDiscoveryController.kt:313-368`）：已接收 `@RequestParam(required = false) scope: EnrichmentScope? = null` 并传入 `discoveryService.enrichExistingExperts(enrichmentScope)`，**无需改动 Controller**，只需扩展 `EnrichmentScope` 枚举。
- `ExpertDiscoveryService.enrichExistingExperts`（`ExpertDiscoveryService.kt:3111-3180`）：按 `scope` 构造 `filters` 滚动 `ExpertIndexLevel.CANDIDATE`，分批调用 `enrichProfiles(retryChunk, RequestKind.HISTORY_ENRICHMENT)`。
- `ExpertDiscoveryService.enrichIdentityGroups`（`ExpertDiscoveryService.kt:3846-3864`）：写完三层 `updateExpertAcademicFields` 后，对 `DiscoveryIdentity.isDiscovery(profile)` 自动调用 `revalidationService.revalidateDiscovery(docId)`。

### 2. 重验降级路径（`ExpertRevalidationService.kt`）
- `ExpertRevalidationService.revalidateDiscovery`（`ExpertRevalidationService.kt:340-435`）：
  - L341–345 检查 `APPLICATION` 是否存在；
  - L354–361 检查 `admission.manual`（含 `MANUAL_APPROVED` / `HOLD` / `REJECTED`）；
  - L370–398 托管核验分支在 `managedReasons.isNotEmpty()` 时写 `recordAutomaticConclusion` 并调用 `reconcileDiscoveryCandidate(..., preserveApplication = applied)` 撤候选；
  - **缺失点**：当前未检查 `expert_contact` / `expert_email_alias` 是否已建联（Phase 1b grep 确认无 `contact` 引用）。需补充可选依赖 `expertContactRepository: ExpertContactRepository? = null` 与 `expertEmailAliasRepository: ExpertEmailAliasRepository? = null`（带默认值兼容所有既有测试构造器）。

## 实现方案

### Task 1: 新增 `EnrichmentScope.DISCIPLINE_PROFILE_BACKFILL`（遵循 I-1）
- 修改 `src/main/kotlin/com/weibo/talentintroduction/discovery/service/ExpertDiscoveryService.kt`：
  - `enum class EnrichmentScope` 追加 `DISCIPLINE_PROFILE_BACKFILL`；
  - 新增 `buildDisciplineProfileBackfillFilters()`：`must: exists(identityVerification.status)`、`must_not: exists(disciplineProfile.primaryFieldId)`；
  - 在 `enrichExistingExperts` 的 `when (scope)` 中接入 `EnrichmentScope.DISCIPLINE_PROFILE_BACKFILL -> buildDisciplineProfileBackfillFilters()`。

### Task 2: `ExpertRevalidationService.revalidateDiscovery` 增加 `CONTACT_PROTECTED` 保护（遵循 I-2）
- 修改 `src/main/kotlin/com/weibo/talentintroduction/expert/service/ExpertRevalidationService.kt`：
  - 构造函数末尾新增带默认值的可选依赖：
    - `private val expertContactRepository: ExpertContactRepository? = null`
    - `private val expertEmailAliasRepository: ExpertEmailAliasRepository? = null`
  - 新增辅助方法 `isContactProtected(docId: String, profile: ExpertProfile): Boolean`，按与 `DiscoveryVerificationCommitService.contacted(...)` 一致的口径检查 `expertContactRepository.existsByOrcidId(docId)`、真实 `orcid`、`normalizedEmail` 及 `expertEmailAliasRepository.findContactByEmailOrAlias(email)`；
  - 在 `revalidateDiscovery` 中将 `val preserveCandidate = applied || isContactProtected(docId, profile)` 传入 `reconcileDiscoveryCandidate(..., preserveApplication = preserveCandidate)`，且当 `preserveCandidate` 为 true 时不返回 `Rejected`（返回 `AlreadyPresent`），且在托管路径不覆盖已有已建联专家的准入保护状态。

### Task 3: 编写存量清理运维手册（遵循 I-3）
- 新增 `docs/runbooks/discovery-discipline-stock-cleanup.md`：
  - 步骤 1：用只读脚本/ES 查询确认当前 `CANDIDATE` 缺失 `disciplineProfile.primaryFieldId` 数量与预计撤候选分学科计数；
  - 步骤 2：调用 `POST /api/expert-discovery/enrich?scope=DISCIPLINE_PROFILE_BACKFILL` 完成存量发现候选补全与受保护重验；
  - 步骤 3：对于仅靠核验职称（无 OpenAlex ID 的约 1,100 名 arXiv 候选）触发一次 `POST /api/experts/revalidate-candidates`（或核验重验），确认已建联/人工批准/光学凝聚态应用物理均被保护；
  - 步骤 4：回查 ES `CANDIDATE` 与 MySQL `expert_discovery_admission` 统计并核对抽样明细。

### Task 4: 单元测试覆盖
- 修改 `src/test/kotlin/com/weibo/talentintroduction/discovery/service/ExpertDiscoveryServiceTest.kt`：
  - 验证 `EnrichmentScope.DISCIPLINE_PROFILE_BACKFILL` 构造的过滤条件包含 `exists: identityVerification.status`、`must_not exists: disciplineProfile.primaryFieldId` 且**不包含** `EMAIL-` 前缀排除。
- 修改 `src/test/kotlin/com/weibo/talentintroduction/expert/service/ExpertRevalidationServiceTest.kt`：
  - 验证托管发现候选按 `rnd-v4` 判 `OUT_OF_SCOPE`（如高能物理 `3106` / 数学 `26`）且未建联时：撤下 `CANDIDATE`、保留 `RAW`、`admission` 更新为 `NEEDS_REVIEW`；
  - 验证同条件但已存在 `expert_contact`（按 `docId` 或 `email` 或别名命中）时：**不撤候选**，返回 `AlreadyPresent`；
  - 验证光学 `3107` / 凝聚态 `3104` 候选保持 `AlreadyPresent` 不被撤下。

## 变更文件清单

| # | 文件路径 | 变更类型 |
|---|---|---|
| 1 | `src/main/kotlin/com/weibo/talentintroduction/discovery/service/ExpertDiscoveryService.kt` | 修改 |
| 2 | `src/main/kotlin/com/weibo/talentintroduction/expert/service/ExpertRevalidationService.kt` | 修改 |
| 3 | `src/test/kotlin/com/weibo/talentintroduction/discovery/service/ExpertDiscoveryServiceTest.kt` | 修改 |
| 4 | `src/test/kotlin/com/weibo/talentintroduction/expert/service/ExpertRevalidationServiceTest.kt` | 修改 |
| 5 | `docs/runbooks/discovery-discipline-stock-cleanup.md` | 新增 |

（共 5 个文件，≤ 10；2 个子系统 `discovery` + `expert`；0 新增存储字段。）

## 验收标准

- I-1: `ExpertDiscoveryServiceTest` 断言 `DISCIPLINE_PROFILE_BACKFILL` 过滤器精确匹配 `exists: identityVerification.status` 与 `must_not exists: disciplineProfile.primaryFieldId`，无 `EMAIL-` 排除，且既有 `DEFAULT` / `INSTITUTION_TYPE_BACKFILL` / `LAST_PUBLICATION_YEAR_BACKFILL` 断言全部不回归。
- I-2: `ExpertRevalidationServiceTest` 覆盖未建联越界撤候选、已建联 `CONTACT_PROTECTED` 保候选、`APPLICATION` 保候选、`MANUAL_APPROVED` 保候选、光学/凝聚态保留 5 类场景。
- I-3: `docs/runbooks/discovery-discipline-stock-cleanup.md` 包含完整 dry-run 命令、执行命令、保护校验 SQL/ES 查询与回滚说明。
- 回归命令：`JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-11.jdk/Contents/Home mvn test -Dtest=ExpertDiscoveryServiceTest,ExpertRevalidationServiceTest,ExpertDiscoveryControllerTest,ExpertDiscoveryControllerMvcTest` 全绿。

## 人工验收清单

### A-1: 存量发现候选一键回填 `disciplineProfile` 并清理未建联越界专家
- 前置条件: Plan 01–05 全部部署完成；先按运维手册执行只读预览记录清理前 `CANDIDATE` 总数与预计降级数。
- 操作步骤:
  1. 调用 `POST /api/expert-discovery/enrich?scope=DISCIPLINE_PROFILE_BACKFILL`。
  2. 等待任务执行完成（查看任务进度与日志）。
  3. 复查 ES `orcid_info_candidate` 中 `disciplineProfile.primaryFieldId` 覆盖率以及 `3103/3106/3108/3109/26/27/33/16` 占比。
- 预期结果: 约 6,500+ 有 OpenAlex ID/ORCID 的存量发现候选全部补齐 `disciplineProfile`；未建联的数学、临床医学、高能/天文/统计/辐射物理及社科/商科/纯化学候选被撤出 `orcid_info_candidate` 且 `expert_discovery_admission.decision` 刷新为 `NEEDS_REVIEW`；`orcid_info`（RAW）记录完整保留。
- 覆盖: 需求描述第 1、3 条、I-1、I-2、I-3

### A-2: 四重硬保护验证（已建联 / APPLICATION / 人工批准 / 光学凝聚态应用物理零误删）
- 前置条件: A-1 执行完成。
- 操作步骤:
  1. 抽检 10 名已发过开发信（在 `expert_contact` 中存在）的发现专家；
  2. 抽检 10 名 `disciplineProfile.primarySubfieldId` 为 `3107`（光学）或 `3104`（凝聚态）的候选专家；
  3. 抽检所有 `MANUAL_APPROVED` 与 `APPLICATION` 专家数量。
- 预期结果: 已建联专家、光学/凝聚态/应用物理专家、`MANUAL_APPROVED` 及 `APPLICATION` 专家全部保留，数量无异常下降，联系人与邮件记录零丢失。
- 覆盖: 严禁改变的行为第 2、3 条、I-2

### A-3: 既有补全 scope 回归无变化
- 前置条件: Plan 05 部署完成。
- 操作步骤:
  1. 调用 `GET /api/expert-discovery/enrich/stats`。
- 预期结果: HTTP 200 返回既有全部字段，数值口径与部署前一致。
- 覆盖: 严禁改变的行为第 1 条
