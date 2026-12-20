# Plan 02：ES 三层单对象 `disciplineProfile` 声明与全量读路径同步

## 需求描述

- **可观察结果**：
  1. RAW（`orcid_info`）、CANDIDATE（`orcid_info_candidate`）、APPLICATION（`orcid_info_application`）三层 ES mapping 统一新增 1 个顶层对象字段 `disciplineProfile`（`dynamic: false`），承载 `primaryFieldId`、`primarySubfieldId`、`targetFieldShare`、`medicineShare`、`researchSubfieldIds`、`arxivPrimaryCategory` 6 个子属性。
  2. `ExpertProfile` 新增可空字段 `disciplineProfile: ExpertDisciplineProfile? = null`，且系统全部 ES 读路径（`ExpertSearchService`、`ExpertIndexWriterService.discoveryProfile`、`DiscoveryReviewScanService`）均能一致投影并安全解析该对象（老文档缺字段时返回 `null`，非法类型 fail-closed 忽略该子项而不抛异常）。
- **严禁改变的行为**：
  1. 老文档（不含 `disciplineProfile`）的所有查询、排序、筛选、分类、晋升和外发行为与改动前 100% 一致。
  2. `DiscoveryVerificationAdmissionGate.snapshot` 的 `identityHash` 和 `factFingerprint` 计算不得纳入 `disciplineProfile`（防止存量核验快照触发 `FACT_CHANGED`）。
  3. 不改动既有 `researchFields` / `researchFieldIds` / `disciplineCategory` / `expertClassification` 任何字段的类型与读写语义。
  4. `OperatorStatusWriteSeamGuardTest` 钉死的 `ExpertSearchService.kt:547` 行号不得无意偏移（若偏移须同步维护，优先通过全限定名调用放在 L560 之后保持 L547 零偏移）。
- **不在本计划范围（Out of Scope）**：
  - 本计划不写 `disciplineProfile` 数据（由紧随其后的 Plan 03 实现，02+03 构成联合发布单元 B）。
  - 不修改 `ExpertClassificationService` 分类逻辑（留给 Plan 04）。
  - 不新增前端页面展示字段。

## 关键不变量

### Invariant I-1: 三层 ES mapping 唯一声明源与单顶层对象约束
- Rule: `disciplineProfile` 作为唯一新增顶层 ES 对象（`type: "object", dynamic: false`）在 `orcid_info_raw.json`、`orcid_info_candidate.json`、`orcid_info_application.json` 三份文件中声明**完全逐字一致**的子属性：`primaryFieldId` (`keyword`)、`primarySubfieldId` (`keyword`)、`targetFieldShare` (`float`)、`medicineShare` (`float`)、`researchSubfieldIds` (`keyword`)、`arxivPrimaryCategory` (`keyword`)。禁止拆成多个顶层根字段，也禁止在 `ExpertIndexService` 另建字段白名单。
- Applies to: `orcid_info_raw.json`, `orcid_info_candidate.json`, `orcid_info_application.json`
- Violation consequence: 三层结构漂移或 `dynamic: false` 下新字段无法被检索/聚合。
- 来源: K-es-dynamic-false, K-es-mapping-single-declaration-source, K-expert-classification-one-object-three-layers

### Invariant I-2: 全读路径同步投影与 fail-closed 解析
- Rule: `ExpertDisciplineProfile` 提供唯一解析入口 `ExpertDisciplineProfile.read(node: JsonNode?)`：
  - `node == null || node.isMissingNode || node.isNull || !node.isObject` → 返回 `null`；
  - `primaryFieldId` / `primarySubfieldId` 只接受纯数字字符串（去前导零），非法值视为 `null`；
  - `targetFieldShare` / `medicineShare` 只接受 `[0.0, 1.0]` 范围内的有限数值（非 NaN/Infinity），越界或非数值视为 `null`；
  - `researchSubfieldIds` 只保留纯数字字符串并去重排序；
  - `arxivPrimaryCategory` 仅接受非空文本（trim 后长度 `<= 64`）；
  - 若 6 个子字段解析后全部为 null/空，整体返回 `null`（不构造全空壳对象）。
  - 全部三个 ES 读入口（`ExpertSearchService.sourceFields/toExpertProfile`、`ExpertIndexWriterService.discoveryProfile`、`DiscoveryReviewScanService.SOURCE_FIELDS`）必须同步包含 `disciplineProfile` 并复用同一 `ExpertDisciplineProfile.read(...)`。
- Applies to: `ExpertProfile.kt`, `ExpertSearchService.kt`, `ExpertIndexWriterService.kt`, `DiscoveryReviewScanService.kt`
- Violation consequence: 搜索/审核扫描/重验读到的 `ExpertProfile` 不一致，导致线上重验与预览结论分叉。
- 来源: K-expert-profile-source-sync, K-discovery-admission-read-write-parity

### Invariant I-3: `disciplineProfile` 不进入身份/核验指纹
- Rule: `DiscoveryReviewIdentity.hash(...)`、`DiscoveryVerificationAdmissionGate.snapshot(...)` 和 `DiscoveryIdentity.institutionEvidence(...)` 均不得读取 `disciplineProfile`。
- Applies to: `ExpertProfile.kt`（只新增末尾带默认值 `null` 的字段，所有下游指纹构造不变）
- Violation consequence: 存量专家补写 `disciplineProfile` 后全量命中 `FACT_CHANGED` 导致核验作废。
- 来源: K-country-bound-to-institution-token

## 现状审计

### 1. ES 三层索引（`orcid_info` / `orcid_info_candidate` / `orcid_info_application`）
- Schema/mapping（已读取源码验证）：
  - `src/main/resources/es/orcid_info_raw.json:7`：`dynamic: false`，共 36 个顶层字段，含 `emailRouting`（`type: object, dynamic: false`）、`identityVerification`、`expertClassification`。
  - `src/main/resources/es/orcid_info_candidate.json:7`：`dynamic: false`，含与 RAW 同步的学术字段与 `operatorStatus`。
  - `src/main/resources/es/orcid_info_application.json:7`：`dynamic: false`，含全部学术字段与会话/申请字段。
  - `ExpertIndexService` 启动时按 JSON 自动 `PUT _mapping`，单字段冲突自动降级逐字段推送（`K-es-mapping-single-declaration-source`）。
- Read paths（grep 全量核对）：
  1. `ExpertSearchService.sourceFields()`（`ExpertSearchService.kt:649-665`）+ `toExpertProfile()`（`ExpertSearchService.kt:513-562`）— 列表、详情、`_mget`、滚动扫描、外发选人全部经此读取。注意：`ExpertSearchService.kt:547` 被 `OperatorStatusWriteSeamGuardTest.kt:102` 精确钉死行号。
  2. `ExpertIndexWriterService.discoveryProfile()`（`ExpertIndexWriterService.kt:809-836`）— 发现审核读取、重验（`revalidateDiscovery`）、核验准备（`DiscoveryVerificationCommitService.prepare`）全部经此构造 `ExpertProfile`。
  3. `DiscoveryReviewScanService.SOURCE_FIELDS`（`DiscoveryReviewScanService.kt:362-370`）— 审核列表与 `REFRESH_DISCOVERY` 扫描 ES 传给 `writer.discoveryProfile()`。
- Write paths（留给 Plan 03 接线，此处仅记录交互点）：
  1. `ExpertDiscoveryService.toIndexMap`（`ExpertDiscoveryService.kt:2879-2905`）
  2. `ExpertDiscoveryService.updateExpertAcademicFields`（`ExpertDiscoveryService.kt:3661-3709`）
  3. 晋升路径（`projectApprovedCandidate` / `promoteRawToCandidate` / `promoteToApplication`）均做 `_source` 全量透传，自动携带 `disciplineProfile`（`K-promotion-source-passthrough`）。
- Interaction points:
  - `ExpertSearchService.kt` 新增解析代码若在 L547 之前加 import 或插入行，将导致 `OperatorStatusWriteSeamGuardTest` 失败。规避方式：在 `ExpertProfile.kt`（与 `EmailRouting` 同包）定义 `ExpertDisciplineProfile`，在 `ExpertSearchService.kt:561` 使用全限定名 `com.weibo.talentintroduction.expert.domain.ExpertDisciplineProfile.read(...)`，确保 L547 零偏移。

## 实现方案

### Task 1: 三层 ES mapping 新增 `disciplineProfile` 对象（遵循 I-1）
- 修改 `src/main/resources/es/orcid_info_raw.json`、`src/main/resources/es/orcid_info_candidate.json`、`src/main/resources/es/orcid_info_application.json`，在 `researchFieldIds` 附近新增完全一致的声明：
```json
      "disciplineProfile": {
        "type": "object",
        "dynamic": false,
        "properties": {
          "primaryFieldId": { "type": "keyword" },
          "primarySubfieldId": { "type": "keyword" },
          "targetFieldShare": { "type": "float" },
          "medicineShare": { "type": "float" },
          "researchSubfieldIds": { "type": "keyword" },
          "arxivPrimaryCategory": { "type": "keyword" }
        }
      },
```

### Task 2: 定义 `ExpertDisciplineProfile` 并扩展 `ExpertProfile`（遵循 I-2, I-3）
- 修改 `src/main/kotlin/com/weibo/talentintroduction/expert/domain/ExpertProfile.kt`：
  - 新增 `data class ExpertDisciplineProfile`（包含 `primaryFieldId: String? = null`, `primarySubfieldId: String? = null`, `targetFieldShare: Double? = null`, `medicineShare: Double? = null`, `researchSubfieldIds: List<String>? = null`, `arxivPrimaryCategory: String? = null`），提供 `toEsMap(): Map<String, Any>`（只序列化非空/非空集属性）和 `companion object { fun read(node: JsonNode?): ExpertDisciplineProfile? }`（严格校验数字 ID、`[0.0, 1.0]` 有限小数、去重排序，全空返回 `null`）。
  - 在 `ExpertProfile` 末尾新增 `val disciplineProfile: ExpertDisciplineProfile? = null`。

### Task 3: 同步全部三个 ES 读路径（遵循 I-2）
- 修改 `src/main/kotlin/com/weibo/talentintroduction/expert/service/ExpertSearchService.kt`：
  - `sourceFields()`（L656 后）追加 `"disciplineProfile"`；
  - `toExpertProfile()`（L560 后，**不得改动 L547 及以上行号**）追加 `disciplineProfile = com.weibo.talentintroduction.expert.domain.ExpertDisciplineProfile.read(source.path("disciplineProfile"))`。
- 修改 `src/main/kotlin/com/weibo/talentintroduction/expert/service/ExpertIndexWriterService.kt`：
  - `discoveryProfile()`（L834 后）追加 `disciplineProfile = com.weibo.talentintroduction.expert.domain.ExpertDisciplineProfile.read(source["disciplineProfile"]?.let { objectMapper.valueToTree(it) })`。
- 修改 `src/main/kotlin/com/weibo/talentintroduction/discovery/service/DiscoveryReviewScanService.kt`：
  - `SOURCE_FIELDS`（L364）追加 `"disciplineProfile"`。

### Task 4: 单元测试与守卫测试验证
- 修改 `src/test/kotlin/com/weibo/talentintroduction/expert/service/ExpertSearchServiceTest.kt`：
  - 断言三层 mapping JSON 均声明 `disciplineProfile` 且结构一致；
  - 断言 `toExpertProfile` 正确解析完整 `disciplineProfile`、缺字段返回 `null`、非法 `targetFieldShare`（如 `1.5` / `"bad"`）/ 非法 `primaryFieldId`（如 `"abc"`）安全降级为 `null`；
  - 断言 `ExpertIndexWriterService.discoveryProfile` 对同一 JSON 产出等价的 `ExpertDisciplineProfile`。

## 变更文件清单

| # | 文件路径 | 变更类型 |
|---|---|---|
| 1 | `src/main/resources/es/orcid_info_raw.json` | 修改 |
| 2 | `src/main/resources/es/orcid_info_candidate.json` | 修改 |
| 3 | `src/main/resources/es/orcid_info_application.json` | 修改 |
| 4 | `src/main/kotlin/com/weibo/talentintroduction/expert/domain/ExpertProfile.kt` | 修改 |
| 5 | `src/main/kotlin/com/weibo/talentintroduction/expert/service/ExpertSearchService.kt` | 修改 |
| 6 | `src/main/kotlin/com/weibo/talentintroduction/expert/service/ExpertIndexWriterService.kt` | 修改 |
| 7 | `src/main/kotlin/com/weibo/talentintroduction/discovery/service/DiscoveryReviewScanService.kt` | 修改 |
| 8 | `src/test/kotlin/com/weibo/talentintroduction/expert/service/ExpertSearchServiceTest.kt` | 修改 |

（共 8 个文件，≤ 10；2 个紧密关联子系统 `expert` + `discovery` 读投影；1 个新增顶层 ES 对象字段。）

## 验收标准

- I-1: 校验三份 `orcid_info_{raw,candidate,application}.json` 均含 `"disciplineProfile"` 且 `dynamic == false`，子属性集合逐字一致。
- I-2: `ExpertSearchServiceTest` 验证 `toExpertProfile` 与 `ExpertIndexWriterService.discoveryProfile` 解析正常/缺失/畸形值一致；`rg -n "disciplineProfile" src/main/kotlin/` 确认 `ExpertSearchService.sourceFields()`、`ExpertSearchService.toExpertProfile()`、`ExpertIndexWriterService.discoveryProfile()`、`DiscoveryReviewScanService.SOURCE_FIELDS` 四处全部覆盖。
- I-3: `DiscoveryVerificationAdmissionGateTest`（回归）验证 `ExpertProfile` 携带/不携带 `disciplineProfile` 时 `snapshot(...).factFingerprint` 与 `identityHash` 完全相等。
- 回归命令：`JAVA_HOME=/Library/Java/JavaVirtualMachines/zulu-11.jdk/Contents/Home mvn test -Dtest=ExpertSearchServiceTest,OperatorStatusWriteSeamGuardTest,DiscoveryVerificationAdmissionGateTest,DiscoveryReviewScanServiceTest` 全绿。

## 人工验收清单

### A-1: 应用启动自动向 ES 三层索引推送 `disciplineProfile` mapping
- 前置条件: 部署 Plan 02（可与 Plan 03 合并部署）。
- 操作步骤:
  1. 启动应用并查看启动日志中 `ExpertIndexService` 的 mapping 同步输出。
  2. 请求 ES `GET /orcid_info/_mapping`、`GET /orcid_info_candidate/_mapping`、`GET /orcid_info_application/_mapping`。
- 预期结果: 三层索引均存在 `properties.disciplineProfile`（含 `primaryFieldId`、`primarySubfieldId`、`targetFieldShare`、`medicineShare`、`researchSubfieldIds`、`arxivPrimaryCategory` 6 个字段），无 mapping 冲突报错。
- 覆盖: 需求描述第 1 条、I-1

### A-2: 存量无 `disciplineProfile` 专家的列表、详情与审核页面零回归
- 前置条件: ES 存量文档尚未写入 `disciplineProfile`。
- 操作步骤:
  1. 打开前端专家管理（RAW / CANDIDATE / APPLICATION）和深度发现审核页，执行分页查询与按学科/类型筛选。
- 预期结果: 所有页面 HTTP 200 正常返回，既有专家总数、类型标签与审核列表与部署前完全一致，无反序列化异常日志。
- 覆盖: 严禁改变的行为第 1 条、I-2
