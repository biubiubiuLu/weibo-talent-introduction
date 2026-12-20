# 深度发现学科精准过滤与存量候选治理主计划（Master）

> 制定日期：2026-12-20  
> 数据依据：`output/discovery-discipline-audit/stage2-candidates/summary.md`（2026-11-18 ~ 2026-12-18 共 104,956 条 RAW / 8,113 名 CANDIDATE 实盘只读排查）

## 1. 目标与最终业务口径

解决深度发现持续混入**数学、临床医学、高能/天文/统计/辐射物理以及其他非目标学科（社科/商科/人文/纯化学/生化/环境等）**的问题，同时明确**保留光学、凝聚态、应用物理、仪器与声学**方向。

- **保留的目标学科范围**：
  - OpenAlex 主研发大类：`15` Chemical Engineering、`17` Computer Science、`21` Energy、`22` Engineering、`25` Materials Science
  - OpenAlex `31` Physics and Astronomy 下保留 4 个 subfield：`3102` Acoustics and Ultrasonics、`3104` Condensed Matter Physics、`3105` Instrumentation、`3107` Atomic and Molecular Physics, and Optics
  - arXiv 主分类保留：`cs.*`、`eess.*`、`cond-mat.*`、`physics.optics`、`physics.app-ph`、`physics.flu-dyn`、`physics.ins-det`、`physics.comp-ph`、`physics.plasm-ph`、`physics.atom-ph`、`physics.chem-ph`、`physics.acc-ph`、`physics.class-ph`
- **明确排除范围**：
  - OpenAlex `31` 下排除 4 个 subfield：`3103` Astronomy and Astrophysics、`3106` Nuclear and High Energy Physics、`3108` Radiation、`3109` Statistical and Nonlinear Physics
  - OpenAlex 主领域为数学（`26`）、临床/医学健康（`27/29/35/36`）、纯化学（`16`）、生化/分子生物（`13`）、环境（`23`）、社科/商科/经济/人文/心理/决策/地学/农生/神经/免疫/药学（`11/12/14/18/19/20/24/28/30/32/33`）且有效目标研发占比 `< 0.35`
  - arXiv 主分类排除：`math.*`、`math-ph`、`quant-ph`、`hep-*`、`astro-ph*`、`gr-qc`、`nucl-*`、`nlin.*`、`q-bio.*`、`econ.*`、`q-fin.*`、`stat.ME`/`stat.AP`/`stat.TH`，以及 `physics.med-ph`、`physics.soc-ph`、`physics.ed-ph`、`physics.hist-ph`、`physics.pop-ph`、`physics.bio-ph`、`physics.geo-ph`、`physics.ao-ph`、`physics.space-ph`
  - 临床医学职业/科室（含核验表已抓回的 ORCID `role-title` / Apollo `title`/`headline`）与受限临床医院机构，收紧宽泛医疗白名单反杀

## 2. 子计划清单与顺序门禁（遵循 `K-master-plan-shared-file-sequential-gates`）

每个子计划严格满足 `≤ 10 文件`、`≤ 2 独立子系统`、`每共享存储 ≤ 1 新增顶层字段`：

| 序号 | 子计划文件 | 核心内容 | 文件数 | 独立可发布性 |
|---|---|---|---:|---|
| 01 | [01-discovery-source-discipline-filter.md](01-discovery-source-discipline-filter.md) | OpenAlex 子领域源头排除 + checkpoint 隔离；arXiv `<arxiv:primary_category>` 解析与源头拦截 | 9 | **独立可发布** |
| 02 | [02-discipline-profile-es-schema-and-read.md](02-discipline-profile-es-schema-and-read.md) | ES 三层 mapping 新增单对象 `disciplineProfile` + `ExpertDisciplineProfile` + 全部 ES 读路径同步 | 8 | `IMPLEMENTED_NOT_RELEASABLE`（与 03 组成写入读出闭环，或无副作用前置部署） |
| 03 | [03-discipline-profile-write-and-enrichment.md](03-discipline-profile-write-and-enrichment.md) | `OpenAlexDataSource` 计算学科权重 + `ExpertDiscoveryService` 发现写入与补全合并写三层 + 学术字段集合同步 | 7 | **02+03 联合可发布**（开始积累新数据，不改变现有分类行为） |
| 04 | [04-classification-rnd-v4-and-verification-titles.md](04-classification-rnd-v4-and-verification-titles.md) | `ExpertClassificationService` 升级 `rnd-v4` + 临床词表/白名单/医院联合判定 + 核验表 ORCID/Apollo 职称只读接入准入门禁 | 7 | **依赖 02+03 后独立可发布**（对新增与重验生效） |
| 05 | [05-stock-candidate-discipline-backfill-and-cleanup.md](05-stock-candidate-discipline-backfill-and-cleanup.md) | 新增 `EnrichmentScope.DISCIPLINE_PROFILE_BACKFILL` + `ExpertRevalidationService` 增加 `CONTACT_PROTECTED` 保护 + 存量 dry-run 预览与分步治理 | 5 | **依赖 04 后独立可发布**（完成存量 8,113 名 CANDIDATE 清理） |

## 3. 共享文件矩阵与执行约束

以下生产文件被多个子计划触及，**严禁从同一旧基线并行实现后合并**；后一子计划必须在前一子计划通过 `mvn test` 与独立验证后再基于其产物实施：

- `SubjectScopeCatalog.kt`：01（新增 OpenAlex 排除 subfield 与 arXiv 排除前缀目录）→ 03（复用有效目标 subfield 判定计算 `targetFieldShare`）→ 04（分类器消费同一目录）
- `ExpertDiscoveryService.kt`：03（`buildProfile`/`toIndexMap`/`updateExpertAcademicFields` 写入与合并 `disciplineProfile`）→ 05（新增 `EnrichmentScope.DISCIPLINE_PROFILE_BACKFILL` 过滤与分支）
- `ExpertDiscoveryServiceTest.kt`：01（更新 OpenAlex `sourceKey`/`queueQueryHash` 隔离断言）→ 03（补充 `disciplineProfile` 写入与合并测试）→ 05（补充 `DISCIPLINE_PROFILE_BACKFILL` 过滤测试）

## 4. 原子发布与回滚单元

- **发布单元 A（Plan 01）**：源头减噪。回滚只需恢复 `SubjectScopeCatalog` / `DiscoveryCheckpointCodec` / `ArxivDataSource`，无 schema 变更。
- **发布单元 B（Plan 02 + Plan 03）**：ES 单对象 `disciplineProfile` 读/写闭环上线。`ExpertIndexService` 启动自动 `PUT _mapping` 增量推送新对象（遵守 `K-es-mapping-single-declaration-source`）；不改动 `expertClassification` 规则，对存量零破坏。
- **发布单元 C（Plan 04）**：启用 `rnd-v4` 分类器与只读核验职称门禁。老文档无 `disciplineProfile` 时自动向后兼容退回 `researchFieldIds`，不导致发送池误清零；不改 `factFingerprint` 与 `identityHash`，不触发存量 `FACT_CHANGED`。
- **发布单元 D（Plan 05）**：执行存量 CANDIDATE `DISCIPLINE_PROFILE_BACKFILL`（先用只读脚本/dry-run 核对人数），触发受保护的重验降级（`APPLICATION` / `expert_contact` / `MANUAL_APPROVED` / `LEGACY_APPROVED` 四重硬保护，绝不删除 RAW、联系人或邮件历史）。
