# Plan 04：分类策略升级 `rnd-v4` 与核验职称只读准入门禁

## 需求描述

- **可观察结果**：
  1. `ExpertClassificationService` 升级为 `rnd-v4-20261220`，在读取 `profile.disciplineProfile` 时启用主领域占比与子领域精细门禁：
     - **保留**：OpenAlex 主研发大类 `15/17/21/22/25`，以及 `31` Physics 下保留的 4 个 subfield（`3102` 声学、`3104` 凝聚态、`3105` 仪器、`3107` 光学与原子分子）。
     - **排除（判 `OUT_OF_SCOPE`）**：
       - OpenAlex `primaryFieldId == "31"` 且 `primarySubfieldId` 属于 `{3103 天文, 3106 高能核物理, 3108 辐射, 3109 统计物理}` 且 `targetFieldShare < 0.35`（证据码 `RND_PHYSICS_SUBFIELD_EXCLUDED`）；
       - OpenAlex `primaryFieldId` 属于临床医学大类 `{27, 29, 35, 36}` 且 `targetFieldShare < 0.35`（证据码 `RND_MEDICAL_PRIMARY_FIELD`，不可被宽泛白名单豁免）；
       - OpenAlex `primaryFieldId` 属于数学（`26`）、纯化学（`16`）、生化分子生物（`13`）、环境（`23`）、社科/商科/经济/人文/心理/决策/地学/农生/神经/免疫/药学等一切非目标主领域且 `targetFieldShare < 0.35`（证据码 `RND_PRIMARY_FIELD_OUTSIDE_TARGET`）；
       - 无 OpenAlex `primaryFieldId` 时，若存在 `disciplineProfile.arxivPrimaryCategory` 且命中 `SubjectScopeCatalog.isExcludedArxivPrimaryCategory(RND_TARGET, ...)`（含 `math.*`、`quant-ph`、`hep-*`、`astro-ph*`、`physics.med-ph` 等），判 `OUT_OF_SCOPE`（证据码 `RND_ARXIV_CATEGORY_OUTSIDE_TARGET`）。
  2. 临床医学识别收紧：
     - 补全临床职业与医院/科室词形（`clinic`、`surgical`、`oncolog*`、`cardiovascular`、`orthop*`、`radiolog*`、`medical physics` 等）；
     - `profile.institutionType == "healthcare"` **不单独一票否决**，仅当同时满足 `medicineShare >= 0.20` 或命中医学域词且 `targetFieldShare < 0.50` 时联合判定为临床越界（避免误杀与大学医院合作发文的 CS/工程教授）；
     - 明确临床职业词（含只读传入的核验职称）与高占比临床医学主领域不得被 `medical imaging`、`implant`、`prosthetic`、`pharmacology`、`preclinical` 等宽泛白名单豁免。
  3. 托管核验门禁（`DiscoveryVerificationAdmissionGate.evaluateManaged`）在读取已通过的 `VerificationItem.evidenceJson` 时，只读提取 ORCID `employment`/`education` 的 `role` 及已匹配 `apolloPersonId` 候选人的 `title`/`headline`，传入 `ExpertClassificationService.classify(profile, supplementalRoles)` 复核；若命中 `SERVICE_ONLY` 或 `OUT_OF_SCOPE`，直接阻断准入（`RND_SERVICE_ONLY` / `RND_OUT_OF_SCOPE`）。
- **严禁改变的行为**：
  1. 老文档缺少 `disciplineProfile` 时，继续平滑回退到既有 `researchFieldIds` 判定逻辑（无 `disciplineProfile` 且无 `researchFieldIds` 仍返回 `UNKNOWN / RND_SCOPE_UNCONFIRMED`，保持 `DiscoveryAdmissionPolicy.SOFT_REASON_CODES` 语义不变）。
  2. 非发现档案（`DiscoveryIdentity.isDiscovery(profile) == false`）的分类、打分、发送池行为不因 OpenAlex 目标字段占比门禁而意外改变（目标字段占比门禁与 arXiv 主分类门禁仍仅作用于发现档案 `normalized.discovery == true`）。
  3. 核验职称仅作为只读输入传给分类器，**绝不写回 RAW 的 `employment` 字段**，**绝不改变 `DiscoveryVerificationAdmissionGate.snapshot` 的 `factFingerprint` 或 `identityHash`**。
  4. `ExpertClassificationVersionGateGuardTest` 守卫继续保持通过（不得在发送门禁引入硬编码版本号比较）。
  5. `DiscoveryAdmissionPolicy` 对 `LEGACY_APPROVED` 与人工批准（`MANUAL_APPROVED`）的豁免语义不变。
- **不在本计划范围（Out of Scope）**：
  - 不执行存量 CANDIDATE 批量补全与降级清理（Plan 05）。
  - 不改动前端 UI 展示标签文案。

## 关键不变量

### Invariant I-1: 分类器纯函数与确定性阈值
- Rule: `ExpertClassificationService.classify(profile: ExpertProfile, supplementalRoles: List<String> = emptyList())` 保持零副作用纯函数语义。`VERSION = "rnd-v4-20261220"`。
  - `TARGET_FIELD_SHARE_THRESHOLD = 0.35`（严格 `< 0.35` 才触发非目标主领域/排除物理子领域/临床主领域阻断；`>= 0.35` 视为跨学科工程有效保留）。
  - `HEALTHCARE_MEDICINE_SHARE_THRESHOLD = 0.20` 且 `STRONG_ENGINEERING_SHARE_THRESHOLD = 0.50`：`institutionType.equals("healthcare", ignoreCase = true)` 仅在 `(medicineShare >= 0.20 || medicalDomain) && targetFieldShare < 0.50` 时触发 `OUT_OF_SCOPE (E_HEALTHCARE_CLINICAL_INSTITUTION)`，绝不单凭 `healthcare` 一票否决强工程学者。
  - 保留既有单参重载 `fun classify(profile: ExpertProfile): ExpertClassification = classify(profile, emptyList())`，保持全部既有调用点二进制与源码兼容。
  - `sourceFingerprint` 纳入归一化后的 `disciplineProfile` 关键字段与 `supplementalRoles`，确保输入变更反映在指纹中。
- Applies to: `ExpertClassificationService.kt`
- Violation consequence: 同一专家在补全、重验、核验提交三处得出不同分类结论，或误杀光学/凝聚态/应用物理及医院合作的 CS 教授。
- 来源: original, K-backfill-selects-by-version-not-fingerprint（实际分类语义改变时递增 VERSION）

### Invariant I-2: 判定优先级严格固定
- Rule: `ExpertClassificationService.classify` 判定顺序固定如下：
  1. `clinical`（`CLINICAL_OCCUPATION_TERMS` 命中 `employment` / `keyword` / `supplementalRoles`）→ `SERVICE_ONLY (CLINICAL_ROLE)`（白名单不可豁免）；
  2. `normalized.discovery && primaryFieldId in CLINICAL_FIELD_IDS && targetFieldShare < 0.35` → `OUT_OF_SCOPE (RND_MEDICAL_PRIMARY_FIELD)`（白名单不可豁免）；
  3. `healthcareClinical`（`institutionType == "healthcare"` 且 `(medicineShare >= 0.20 || medicalDomain)` 且 `(targetFieldShare == null || targetFieldShare < 0.50)`）→ `OUT_OF_SCOPE (HEALTHCARE_CLINICAL_INSTITUTION)`；
  4. `medicalDomain && !whitelist` → `OUT_OF_SCOPE (MEDICAL_DOMAIN_NO_WHITELIST)`（延续既有逻辑，并补全词干）；
  5. `normalized.discovery` 下的学科范围门禁：
     - 5a. 若存在 `disciplineProfile.primaryFieldId`：
       - 若 `primaryFieldId == "31"` 且 `primarySubfieldId in SubjectScopeCatalog.excludedPhysicsOpenAlexSubfieldIds()` 且 `(targetFieldShare ?: 0.0) < 0.35` → `OUT_OF_SCOPE (RND_PHYSICS_SUBFIELD_EXCLUDED)`；
       - 否则若 `primaryFieldId != "31"` 且 `primaryFieldId !in SubjectScopeCatalog.coreTargetOpenAlexFieldIds()` 且 `(targetFieldShare ?: 0.0) < 0.35` → `OUT_OF_SCOPE (RND_PRIMARY_FIELD_OUTSIDE_TARGET)`；
     - 5b. 否则若存在 `disciplineProfile.arxivPrimaryCategory`：
       - 若 `SubjectScopeCatalog.isExcludedArxivPrimaryCategory(RND_TARGET, arxivPrimaryCategory)` → `OUT_OF_SCOPE (RND_ARXIV_CATEGORY_OUTSIDE_TARGET)`；
     - 5c. 否则回退既有逻辑：`fieldIds.isEmpty()` → `UNKNOWN (RND_SCOPE_UNCONFIRMED)`；`fieldIds.none(SubjectScopeCatalog::isTargetOpenAlexFieldId)` → `OUT_OF_SCOPE (RND_SCOPE_OUTSIDE_TARGET)`；
  6. 其余沿用既有 `productionScore` / `researchScore` / `serviceRole` / `UNKNOWN (INSUFFICIENT_EVIDENCE)` 分支不变。
- Applies to: `ExpertClassificationService.kt`
- Violation consequence: 临床医生或高能物理学者被白名单或旧 `fieldIds.none(...)` 漏放。
- 来源: original

### Invariant I-3: 核验职称只读提取且不污染 `factFingerprint` / 历史核验判定
- Rule: `DiscoveryVerificationAdmissionGate.evaluateManaged(baseAutomatic, context)` 在完成既有的 `rules.evaluate(...)` 校验后（不修改 `DiscoveryVerificationRules` 的 `outcome`/`qualification`/`route`/`matchedPersonId` 一致性校验，保证既有 `discovery_verification_item` 行全部通过防篡改校验），从已匹配 `item.evidenceJson` 只读提取：
  - `payload.evidence` 中 `field in setOf("employment", "education")` 的 JSON `role` 字段；
  - 若 `item.apolloPersonId != null`，`payload.search?.candidates` 中 `id == item.apolloPersonId` 的 `title` 与 `headline` 字段。
  - 仅当提取到非空 `supplementalRoles` 时调用 `classificationService.classify(context.profile, supplementalRoles)`：若结果为 `ExpertType.SERVICE_ONLY` 则追加阻塞码 `"RND_SERVICE_ONLY"`，若为 `ExpertType.OUT_OF_SCOPE` 则追加阻塞码 `"RND_OUT_OF_SCOPE"`。
  - 若 `evidenceJson` 无角色文本，不重复触发分类，保持零额外开销。
- Applies to: `DiscoveryVerificationAdmissionGate.kt`, `DiscoveryAdmissionPolicy.kt`
- Violation consequence: 若改动 `DiscoveryVerificationRules.evaluate` 或 `snapshot(...)`，将导致全库既有已核验记录报 `VERIFICATION_EVIDENCE_INVALID` 或 `FACT_CHANGED`。
- 来源: K-verification-cached-evidence-replay, K-discovery-admission-read-write-parity

## 现状审计

### 1. 分类与资格判定链路
- `ExpertClassificationService.kt:34-65`：`classify(profile)` 纯函数；`VERSION = "rnd-v3-20260927"`（L233）；`CLINICAL_OCCUPATION_TERMS`（L265–276）仅查 `employment`/`keyword`；`MEDICAL_DOMAIN_TERMS`（L279–297）缺 `clinic`/`surgical`/`oncological`/`cardiovascular`/`orthopedic`/`medical physics`；`fieldIds.none(...)`（L57）未考虑主领域占比与物理 subfield。
- `CandidateEligibilityService.kt:56-67`：对 `DiscoveryIdentity.isDiscovery(expert)` 调用 `classificationService.classify(expert)`，映射 `OUT_OF_SCOPE -> "RND_OUT_OF_SCOPE"`、`SERVICE_ONLY -> "RND_SERVICE_ONLY"`、`UNKNOWN -> "RND_SCOPE_UNCONFIRMED" | "RND_EVIDENCE_INSUFFICIENT"`。
- `DiscoveryAdmissionPolicy.kt:238-245`：`RND_OUT_OF_SCOPE` 与 `RND_SERVICE_ONLY` **不在** `SOFT_REASON_CODES` 中，天然属于硬阻断原因；`evaluate`（L70–80）先算 `evaluateBase` 再调用 `verificationGate.evaluateManaged(base, loaded)`。
- `DiscoveryVerificationAdmissionGate.kt:54-87`：持有 `repository` 与 `rules`，尚未注入 `ExpertClassificationService`（新增带默认值 `private val classificationService: ExpertClassificationService = ExpertClassificationService()`，保持所有既有测试构造器逐字兼容）。
- Interaction points:
  - `DiscoveryVerificationCommitService.kt:129-133`、`ExpertRevalidationService.kt:368-397`、`DiscoveryReviewService.kt:1255/1394` 全部经 `DiscoveryAdmissionPolicy.evaluate(docId, profile, ..., context)` → `DiscoveryVerificationAdmissionGate.evaluateManaged` 统一消费，因此门禁收口在 `ExpertClassificationService` + `DiscoveryVerificationAdmissionGate` 即可使**入库提交、人工审核预览、重验、刷新**四条路径 100% 口径一致。
  - `ExpertClassificationVersionGateGuardTest.kt` 校验 `src/main/kotlin/` 不得新增 `classification.version == ExpertClassificationService.VERSION` 直接比较；本计划只在 `ExpertClassificationService.VERSION` 递增版本串，不新增任何版本比较门禁。

## 实现方案

### Task 1: 升级 `ExpertClassificationService` 至 `rnd-v4-20261220`（遵循 I-1, I-2）
- 修改 `src/main/kotlin/com/weibo/talentintroduction/expert/service/ExpertClassificationService.kt`：
  - `VERSION = "rnd-v4-20261220"`；
  - 扩展 `classify(profile: ExpertProfile, supplementalRoles: List<String> = emptyList())`（保留单参重载兼容 Java/Kotlin 调用方）；
  - 扩充 `CLINICAL_OCCUPATION_TERMS`（新增 `"medical physicist"`, `"head of medical physics"`, `"orthopedist"`, `"orthopaedist"`, `"clinical fellow"`, `"chief resident"`, `"md"`, `"m d"`? 注意：遵守既有注释「裸 `MD` 禁止加入」——**不加裸 `md`**，只加明确临床职业短语如 `"medical physicist"`, `"orthopedist"`, `"orthopaedist"`, `"attending surgeon"`, `"clinical specialist"`）；
  - 扩充 `MEDICAL_DOMAIN_TERMS`（新增 `"clinic"`, `"surgical"`, `"oncological"`, `"cardiovascular"`, `"orthopedic"`, `"orthopaedic"`, `"radiological"`, `"medical physics"`, `"rehabilitation"`, `"epidemiology"`, `"hepatology"`, `"geriatrics"`, `"palliative"`）；
  - 在 `NormalizedInputs` 中加入 `institutionType`, `supplementalRoles`, `primaryFieldId`, `primarySubfieldId`, `targetFieldShare`, `medicineShare`, `arxivPrimaryCategory`，按 I-1 / I-2 实现完整判定优先级并更新 `fingerprint(normalized)`；
  - 新增稳定负向证据常量：`E_RND_MEDICAL_PRIMARY_FIELD`, `E_HEALTHCARE_CLINICAL_INSTITUTION`, `E_RND_PHYSICS_SUBFIELD_EXCLUDED`, `E_RND_PRIMARY_FIELD_OUTSIDE_TARGET`, `E_RND_ARXIV_CATEGORY_OUTSIDE_TARGET`。

### Task 2: `DiscoveryVerificationAdmissionGate` 接入只读核验职称复核（遵循 I-3）
- 修改 `src/main/kotlin/com/weibo/talentintroduction/discovery/service/DiscoveryVerificationAdmissionGate.kt`：
  - 构造函数末尾新增带默认值的 `private val classificationService: ExpertClassificationService = ExpertClassificationService()`；
  - 新增纯辅助方法 `extractVerifiedRoles(item: VerificationItem, payload: VerificationAdmissionEvidence): List<String>`，安全解析 `payload.evidence` 中 `employment`/`education` 的 `role` 及匹配 `item.apolloPersonId` 的 `title`/`headline`；
  - 在 `evaluateManaged` 完成 `rules.evaluate(...)` 校验后，若 `roles.isNotEmpty()` 则调用 `classificationService.classify(effectiveSnapshot.profile, roles)`，命中 `SERVICE_ONLY` 追加 `"RND_SERVICE_ONLY"`、命中 `OUT_OF_SCOPE` 追加 `"RND_OUT_OF_SCOPE"`；
  - 补充 `DiscoveryAdmissionPolicy.kt` 的 `CANDIDATE_FACTS`（确保既有 `"RND_OUT_OF_SCOPE"` / `"RND_SERVICE_ONLY"` 展示正常，必要时在 `evaluateManaged` 复用友好文案而非裸码）。

### Task 3: 确认 `CandidateEligibilityService` 兼容性（最小改动或只读验证）
- 核对 `src/main/kotlin/com/weibo/talentintroduction/expert/service/CandidateEligibilityService.kt`：已自动映射 `ExpertType.OUT_OF_SCOPE -> "RND_OUT_OF_SCOPE"`、`ExpertType.SERVICE_ONLY -> "RND_SERVICE_ONLY"`，无需改业务分支（若需透传新负向证据诊断仅在单测断言）。

### Task 4: 单元测试与全量分类回归
- 更新与新增测试：
  - `ExpertClassificationServiceTest.kt`：
    - 保留用例：光学 `3107`、凝聚态 `3104`、仪器 `3105`、声学 `3102`、`physics.app-ph`、`physics.optics`、`cond-mat.mtrl-sci`、与医院合作的 CS 教授（`institutionType="healthcare"` 但 `targetFieldShare=0.85`, `medicineShare=0.05`）；
    - 排除用例：数学 `26`（混入 10% CS）、高能物理 `3106`、天文 `3103`、统计物理 `3109`、辐射 `3108`、纯化学 `16`、生化 `13`、环境 `23`、社科 `33`、arXiv `math.NA`/`quant-ph`/`physics.med-ph`、临床主领域 `27` 带 `medical imaging` 白名单词仍被阻断、核验职称 `Pathologist` / `Attending Surgeon` 传入 `supplementalRoles` 判 `SERVICE_ONLY`；
    - 兼容用例：老文档无 `disciplineProfile` 时沿用 `researchFieldIds` 规则；非发现档案不受 `targetFieldShare` 门禁影响。
  - `DiscoveryVerificationAdmissionGateTest.kt`：
    - 验证 `evidenceJson` 含 ORCID `Pathologist` 或 Apollo `Chief Oncologist` 时，`evaluateManaged` 返回 `NEEDS_REVIEW` + `RND_SERVICE_ONLY`，且不改 `factFingerprint`、不报 `VERIFICATION_EVIDENCE_INVALID`；
    - 验证 `evidenceJson` 含 `Professor of Electrical Engineering` 时保持 `AUTO_PASSED`。
  - `DiscoveryAdmissionPolicyTest.kt` / `CandidateEligibilityServiceTest.kt`：端到端验证 `disciplineProfile` 与 `supplementalRoles` 进入 `blockingReasons`。

## 变更文件清单

| # | 文件路径 | 变更类型 |
|---|---|---|
| 1 | `src/main/kotlin/com/weibo/talentintroduction/expert/service/ExpertClassificationService.kt` | 修改 |
| 2 | `src/main/kotlin/com/weibo/talentintroduction/discovery/service/DiscoveryVerificationAdmissionGate.kt` | 修改 |
| 3 | `src/main/kotlin/com/weibo/talentintroduction/discovery/service/DiscoveryAdmissionPolicy.kt` | 修改 |
| 4 | `src/test/kotlin/com/weibo/talentintroduction/expert/service/ExpertClassificationServiceTest.kt` | 修改 |
| 5 | `src/test/kotlin/com/weibo/talentintroduction/expert/service/CandidateEligibilityServiceTest.kt` | 修改 |
| 6 | `src/test/kotlin/com/weibo/talentintroduction/discovery/service/DiscoveryVerificationAdmissionGateTest.kt` | 修改 |
| 7 | `src/test/kotlin/com/weibo/talentintroduction/discovery/service/DiscoveryAdmissionPolicyTest.kt` | 修改 |

（共 7 个文件，≤ 10；2 个子系统 `expert` + `discovery`；0 新增存储字段。）

## 验收标准

- I-1: `ExpertClassificationServiceTest` 验证全部阈值边界（`targetFieldShare = 0.34` 阻断 vs `0.35` 保留；`healthcare` + `targetFieldShare = 0.80` 保留 vs `medicineShare = 0.25, targetFieldShare = 0.20` 阻断；`VERSION == "rnd-v4-20261220"`）。
- I-2: `ExpertClassificationServiceTest` 覆盖全部 4 个保留物理 subfield（`3102/3104/3105/3107`）与全部 4 个排除物理 subfield（`3103/3106/3108/3109`）、数学/化学/生化/环境/社科、arXiv `quant-ph`/`math.NA`/`physics.app-ph`、临床主领域不被白名单豁免。
- I-3: `DiscoveryVerificationAdmissionGateTest` 验证既有已提交 `VerificationItem` 的 `evidenceJson` 在新代码下不触发 `VERIFICATION_EVIDENCE_INVALID` 或 `FACT_CHANGED`，且临床核验职称稳定产出 `RND_SERVICE_ONLY`。
- 回归命令：`JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-11.jdk/Contents/Home mvn test -Dtest=ExpertClassificationServiceTest,ExpertClassificationVersionGateGuardTest,CandidateEligibilityServiceTest,DiscoveryVerificationAdmissionGateTest,DiscoveryAdmissionPolicyTest,DiscoveryVerificationCommitServiceTest,ExpertClassificationBackfillServiceTest,ExpertClassificationAdminControllerTest` 全绿。

## 人工验收清单

### A-1: 新增/补全后的高能物理、数学、纯化学、社科专家被自动拦在候选库外
- 前置条件: 部署 Plan 02 + 03 + 04，跑通一轮深度发现及自动学术补全。
- 操作步骤:
  1. 在深度发现审核页筛选状态为 `NEEDS_REVIEW` 的新近专家。
  2. 检查主领域为 `26`（数学）、`3106`（高能物理）、`3103`（天文）、`16`（纯化学）、`33`（社科）或 `27`（医学）的记录。
- 预期结果: 阻断原因显示 `RND_OUT_OF_SCOPE`（不在研发范围内）或 `RND_SERVICE_ONLY`（仅有服务性工作），且不会自动晋升到 `orcid_info_candidate`。
- 覆盖: 需求描述第 1、2 条、I-1、I-2

### A-2: 光学、凝聚态、应用物理专家正常放行进候选库
- 前置条件: 同 A-1。
- 操作步骤:
  1. 在 `orcid_info_candidate` 中按 `disciplineProfile.primarySubfieldId` 查询 `3107`（光学）、`3104`（凝聚态）及 `disciplineProfile.arxivPrimaryCategory: "physics.app-ph"` 的新发现专家。
- 预期结果: 符合学历/职称核验条件的光学/凝聚态/应用物理专家正常处于 `AUTO_PASSED` 并进入 `orcid_info_candidate`。
- 覆盖: 需求描述第 1 条、I-2

### A-3: 核验表带临床医生职称的专家被阻断且存量核验记录不报 `FACT_CHANGED`
- 前置条件: 找一名 ES `employment` 为空、但 `discovery_verification_item.evidence_json` 中 ORCID 职称为 `Pathologist` 或 `Attending Surgeon` 的专家，以及一名正常工程教授的存量核验记录。
- 操作步骤:
  1. 触发两人重验或查看审核详情。
- 预期结果: 临床医生记录阻断原因包含 `RND_SERVICE_ONLY`；正常工程教授保持 `AUTO_PASSED`，无 `FACT_CHANGED` 或 `VERIFICATION_EVIDENCE_INVALID`。
- 覆盖: 需求描述第 3 条、严禁改变的行为第 3 条、I-3
