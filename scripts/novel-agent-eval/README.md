# 小说 Agent 评测运行说明

后端主干提供章节讨论、场景规划、整章生成的正常 HTTP 入口。独立检查诊断复用运行中后端 jar 的编号证据检查、流式 Provider 和局部修订代码。默认 V5 的正常讨论和独立调用的实验检查分别计分。

## 模型输出对照

在使用专用评测库的后端和检查器进程设置 MOQI_EVAL_CAPTURE_MODEL_OUTPUT=true，完成 V67 迁移后重新运行目标探针。数据库写入限于现有夹具支持的 moqi_issue_207 或 moqi_qa_207 命名空间。输出上限为每次调用 128 Ki 个 UTF-16 代码单元，截断、已脱敏及失败调用按部分证据导出。评测结束后关闭该开关，含正文的数据库和导出文件按本地评测资料管理。

trace.py 导出的 rawOutput 和 finalOutput 关联同一产品任务。讨论另含按调用排列的 reviews 和实际通过检查的阶段文本。检查审计中已有编译请求时，仅导出题库原文的精确命中位置和来源 ID。其他路径导出冻结输入依据。整章评价报告通过其模型调用 ID 关联最终报告。缺少调用、结果或历史原文时，各字段记录自己的观测状态。score.py 可传 --trace-index <证据目录/index.json> 汇总同一运行的配对覆盖；事实归因沿用独立标注。

## #235 RAG 专项离线回归

在后端执行 `mvn clean verify` 生成本次 jar，再从总仓根目录运行以下 PowerShell 7 命令。需要 JDK 17 或更高版本。Python 只使用标准库。普通测试不会默认读取私有历史样本。运行全部测试需要 #233 的 archive_v1、eval_contract 和 #234 复审版 archive_checks、boundary_eval、boundary_archive，以及总仓边界专项、RAG 专项 v1 修订 3 和本地 #208-v2、#224、#225 受控归档。输出目录必须尚未创建。

```powershell
$data = 'docs/评测/RAG专项/v1'
foreach ($line in Get-Content -LiteralPath "$data/SHA256SUMS.txt") {
    $hash, $name = $line -split '  '
    if ((Get-FileHash -LiteralPath (Join-Path $data $name)).Hash -ne $hash) { throw "哈希不符 $name" }
}
$env:MOQI_SUITE_ROOT = (Get-Location).Path
$env:MOQI_RAG_OUTPUT = Join-Path $env:MOQI_SUITE_ROOT ".local/qa-artifacts/issue-235/$([guid]::NewGuid().ToString('N'))"
$env:MOQI_RAG_ARCHIVE = '1'
python -I -S -B -X utf8 -m unittest discover -s moqi-backend/scripts/novel-agent-eval -v
if ($LASTEXITCODE) { throw 'RAG 专项复核失败，保留本次输出' }
@'
import os, sys
from pathlib import Path
sys.path.insert(0, 'moqi-backend/scripts/novel-agent-eval')
from rag_archive import replay
from run import write
write(Path(os.environ['MOQI_RAG_OUTPUT']) / 'archive.json', replay(Path.cwd()))
'@ | python -I -S -B -X utf8 -
if ($LASTEXITCODE) { throw '历史证据导出失败' }
```

统一入口可调用 `rag_pairs.experiment(directory, jar, output)` 输出 jobs.json、ranking.json 和 pairs.json。RagProbe.java 由脚本在 QA 目录编译，使用当前包的检索类和内存候选，未连接数据库或模型。仅将 `rag_pairs.prompt_material(row["packets"][arm])` 返回的问题、章节和原文交给生成端。禁止发送带有固定段落编号的原始包、评分器或完整结果。packetCoverage 仅指离线材料包。实际请求另以 `rag_eval.measure` 计分，初次排名和可见材料使用 #207 的 sourceIds、sourceRoles 与 supports，补查不得混入初次排名。used 由评审核定为事实 ID 到原始已支持断言序号的映射。无法核实时传 None。

`rag_archive.replay(root)` 分别返回历史产品、模拟向量和工具轨迹，缺少已建库及真实 Embedding 的对照保持空值。历史归档需保留原始字节与试次，不能自动替换冻结哈希。全量明细和展开的运行依赖仅留在本地 QA 目录。

独立工作树可在新建的 QA 目录中组合模块。以 #233 主干的脚本目录为底，加入 #234 复审版的 `archive_checks.py`、`*boundary*.py` 和 #235 的 `*rag*.py`、`RagProbe.java`。将总仓题库、专项契约、边界专项、RAG 专项按原相对路径放到同一临时根目录。将 MOQI_SUITE_ROOT、MOQI_QA_ROOT、MOQI_BACKEND_ROOT 分别指向临时根目录、原归档根目录和本次构建的后端目录。将上述测试发现路径和导入路径改为组合后的脚本目录，导出时调用 `replay(Path(os.environ["MOQI_SUITE_ROOT"]), archive=Path(os.environ["MOQI_QA_ROOT"]))`。没有 #234 复审版时可单独生成材料，不可用旧模块替代历史验证。

修订 3 的 `rag_pairs.experiment(directory, jar, output)` 用当前构建新采集。`rag_pairs.breakdown(rows, directory, rankings)` 从总仓题库目录独立加载计划，核对材料和原始排名的一致性。只有 `rag_pairs.replay_frozen(directory, jar, archive)` 用于只读复算已登记批次。它从题库读取独立固定的 frozen.json，先核对原构建、Java 探针、计划、jobs.json 和 ranking.json，再重建材料与指标，核对 pairs.json 原始摘要及重算内容。不能用当前输出回填冻结摘要。原始批次目录和原 jar 分别由环境变量 MOQI_RAG_FROZEN、MOQI_RAG_FROZEN_JAR 指定。两项都设置后重跑上述测试，检查冻结反例实际执行。重新构建的 jar 即使排名相同也只能用于新采集。

历史 #225 通过 `boundary_archive.tool_profile` 绑定本批清单、题库和预算，通过 `audit_tools` 校验事件。generationRequest 现为对象，present 指消息列表存在，status 区分 missing、partial、complete。部分可读材料允许证明命中，不能据此判定缺席。#208 的 staticTurn 指登记的静态事实轮次，dynamicInheritance 单列后继章节的采纳版本承接情况。

修订 3 的输出与旧两臂结构不兼容。每题仅在 ranking 保存一次初次排名指标。natural 保留自然顺序，supplemented 保留干扰、追加必要材料，complete 再过滤非必要干扰。changedFromPrevious 列出相邻两臂材料有差异的试次。无答案不计正例，冲突完整性单列。taskStatus 为 missing 表示没有真实回答成绩。历史汇总以固定分母文件校验每个探针，metricStatus 区分 observed、missing、not_applicable。已观测零分保留正分母，任务失败另列。历史来源缺失的工具命中保留 pending，只报告修订和区间重合。

## 准备隔离环境

复用已存成绩前核对题库的 SHA-256。Windows 检出若把 LF 转成 CRLF，可在总仓执行 `git -c core.autocrlf=false archive --format=zip --output=<隔离目录>/suite.zip <评测文档提交> -- docs/评测/小说Agent评测用例.v1.json`，解压并让 `--suite` 指向归档中的 JSON。这样可以复用索引中的原始字节和分数。

需要 Python 3.11 以上、现有 JDK 17 以上、可用的本机 Moqi 隔离数据库和已配置模型的后端。题库由总仓 `docs/评测/小说Agent评测用例.v1.json` 管理，使用绝对路径传入。真实评测产生候选和计费调用。每个探针与每次重复准备独立目标章节及会话。N18 的两轮共用同一会话，N19 的前后两章共用同一个隔离作品。跨版本运行各自准备作品、会话、缓存与输出目录。

夹具准备者把 `sources` 按作品、章节、来源身份和版本写入隔离库；只有当轮用户输入和专门指定的候选进入相应入口。保留未来章及同名作品诱饵，保留被替代旧稿、作者确认和助手候选各自的产品身份。`gold`、`truthFacts`、`accept`、`reject`、`followUp` 的未来输入、人工评语只留在评审端。

1. 为讨论探针准备截至指定时点的目标章节。运行器用作品/章节 ID 与服务读回信息校验，再创建或复用目标章活动会话。
2. 为规划探针把当轮输入写入当前正式章纲。将当前版本记为 `outlineRevision`，首次正式版本 0 有效。规划接口只接收章纲版本和幂等键。
3. 为生成探针准备已确认、通过产品一致性检查的场景规划。正式 Brief 能逐字找到当轮输入，记录 `scenePlanNo`。可复用匹配本章/版本/目标字数的 `capacityAssessmentId`，也可让运行器先走真实容量 API。运行器保留生成候选，采纳由评测员在隔离作品上操作。
4. N14、N15 的诊断直接取 `candidate` 和 `checkOnlySources`，不依赖业务章节绑定。运行器编译命令行桥，从调用服务的 fat jar 加载与产品相同的 UserConfigService、凭据服务、ProviderFactory、观测器；不启动业务 worker。使用服务相同的 profile、数据源、既有凭据配置，从 `SELECT DATABASE()` 和配置版本验证身份。输出记录模型返回的修改、局部修订后文本、调用号与用量。每个诊断尝试只调用一次，保留结构失败。
5. 版本、分词或预算有变化时，在 mapping 的 `configuration` 记录代码 SHA、部署 jar SHA、提示词版本、上下文与输出预算、模型参数、夹具装载版本。运行器另存题库与映射文件哈希和公开模型配置。保留原始版本与可复用的部署配置，复跑在独立输出路径进行。

映射示意。实际数据须与服务读回一致。重复探针的键如 `N01.1.r2`，每个键使用全新的目标章节；证明跨作品隔离时保留同名干扰作品。

准备器 `prepare.py` 将合成正文、真实替代版本、当前发布映射和消息身份写入专用 MySQL 库，在产品 API 建立当前章纲，按 schema v2 标注夹具章纲元数据。作者确认或否决以合成作者消息进入讨论历史，助手备选以前置助手消息进入；这些夹具验证的是当前章节讨论入口所见的来源。准备器使用产品 API 实际生成场景规划、取得一致性报告及发布，报告冲突会中止。隔离库需先由既有后端完成迁移并配置模型。命名空间、臂、目标代码与题库哈希一同冻结。`--mysql-login-path` 可引用已配置的 MySQL 客户端凭据。

```powershell
$suitePath = 'E:/coding/WeWrite/docs/评测/小说Agent评测用例.v1.json'
$mappingPath = 'E:/coding/WeWrite/.local/qa-artifacts/issue-207/mapping-a.json'
$prepare = @('--suite',$suitePath,'--mapping',$mappingPath,'--namespace','issue-207-baseline-a',
  '--arm','A','--database','moqi_issue_207','--api-base','http://127.0.0.1:18207',
  '--code-sha',(git rev-parse HEAD),'--mysql','E:/middleware/mysql-8.4.9/bin/mysql.exe','--mysql-user','root')
python -B -X utf8 scripts/novel-agent-eval/prepare.py @prepare --mode baseline
```

准备器逐步记录 `prepPlanId`、`prepCheckId`、一致性结论与 `scenePlanNo`。运行器在真实 Brief 内核对题目输入并执行容量评估。若容量返回需决定的状态，请按本次隔离评测实际决策记录 `capacityDecision`；一致性结果为 unknown 时由操作人明确决定是否指定 `--acknowledge-unknown`。初始材料或前置准备失败不填写质量分数。准备过程中可以续跑；开始模型基线采集后保留映射原始字节。

容量决定可在准备器通过 `--capacity-decision continue_long_chapter` 预置。冻结映射后，也可以在运行器用 `--capacity-decisions <JSON文件>` 单独传入本轮评测员决定，如 `{"N19.1":"continue_long_chapter","N19.1.followUp":"continue_long_chapter"}`。运行器将生效的决定写入对应生成记录，并以该 generation 固化的 Brief 指纹为准。

```json
{
  "schemaVersion": 1,
  "namespace": "issue-207-baseline-round-1",
  "arm": "A",
  "apiBase": "http://127.0.0.1:18207",
  "database": "moqi_issue_207",
  "configuration": {"codeSha":"实际部署提交","modelParameters":"实际参数","fixtureVersion":"实际版本"},
  "probes": {
    "N01.1": {"workId":1,"chapterId":17,"conversationId":21},
    "N07.1": {"workId":2,"chapterId":37,"outlineRevision":0},
    "N18.1": {"workId":3,"chapterId":59},
    "N19.1": {"workId":4,"chapterId":79,"scenePlanNo":1,"targetWords":1200,
              "followUp":{"workId":4,"chapterId":80,"scenePlanNo":1,"targetWords":1200}},
    "N20.1": {"workId":5,"chapterId":101,"scenePlanNo":1,"targetWords":1200}
  }
}
```

## 运行与恢复

从后端仓根执行。路径变量一次指定，`$evidenceDir` 指向本轮的独立 QA 输出目录。

```powershell
$suitePath = 'E:/coding/WeWrite/docs/评测/小说Agent评测用例.v1.json'
$evidenceDir = 'E:/coding/WeWrite/.local/qa-artifacts/issue-207/baseline-a'
$mappingPath = 'E:/coding/WeWrite/.local/qa-artifacts/issue-207/mapping-a.json'
$backendJar = (Resolve-Path -LiteralPath 'moqi-start/target/moqi-start-0.0.1-SNAPSHOT.jar').Path
python -B -X utf8 scripts/novel-agent-eval/run.py --suite $suitePath --mode list
python -B -X utf8 scripts/novel-agent-eval/run.py --suite $suitePath --mode baseline --mapping $mappingPath --output $evidenceDir --checker-jar $backendJar
```

- `baseline` 每个选中探针一次。`small` 默认 N02、N04、N06、N10、N11、N14、N17、N18。`full` 默认每个探针三次，N20 六次。`--cases N04,N17` 可限定题目，`--repeat 1` 显式指定轮数。
- 同一题库、模型和映射下，可用同一路径继续中断的运行。每个任务 ID 在发起调用后写入文件，多轮消息使用稳定的 `clientMessageId`，其他产品写请求使用稳定幂等键，已经收集的探针跳过。诊断在收到结果前中断时保留不确定状态，检查调用台账后分配新重复项。
- N19 首次拿到 19 章候选停在 `awaiting_adoption`。评测员核对正文里确实形成了一个具体决定、通过当前产品采纳门禁并显式采纳。将回执保存为 `{"N19.1":{"candidateId":123,"contentHash":"实际哈希","decision":"真实决定","evidence":"采纳正文的逐字依据"}}`。初始准备只预留 20 章，待前章采纳后执行 `prepare.py @prepare --after-adoption <回执> --run-dir <原运行目录> --follow-up-plans <后继规划映射>`。用原运行命令追加 `--cases N19 --adoptions <回执> --follow-up-plans <后继规划映射>`。运行器校验候选来源 generation、采纳态、正式正文哈希及证据，再按原题的 followUp 指令生成 20 章。评语和决定文本仅用于审阅。
- `collected` 表示拿到了产品输出。`failed` 记录产品或传输失败，`fixture_missing` 记录缺少的绑定或前置，`evaluator_failed` 记录独立检查调用或解析失败，`unobservable` 记录不可取得的证据，`awaiting_adoption` 记录人工采纳尚未核实。A、B 分别保留失败与重试，模型未自行触及某项事实可标 `not_triggered`。已有生成记录可用 `--refresh-observations` 只读重取模型调用与冻结 Brief 身份。

## 评审与比较

部署包含 #208 跨章召回时，`trace.py` 从绑定成功调用的上下文快照或冻结 Brief 读取 `retrieval.top5`。每条保留真实排名、分数、作品、章节、修订、原文区间和片段。讨论／规划的 `items` 与整章 Brief 的 `content` 是核对最终入模的独立依据。已执行且返回空列表记为可观测的零命中。旧版本缺少排序、调查用固定输入、排序字段损坏分开识别。比较原始输入时应区分发布片段、当前章节直接装载、上章结尾和作者／助手消息。

`manifest.json` 固化运行身份。各探针文件保存展示回复、任务和调用 ID、公开的用量/耗时、可读回的正式正文版本与候选状态。工作台只暴露部分生成任务，涉及“零新增”的验收还须核对隔离库全量任务、候选及正文版本。产品 API 未暴露真实检索排序；排序不可观测时 `retrieved` 留空。上下文快照和最终真实 Provider 请求应独立核对，同一来源条目被截断时，须确认事实所需的句子保留在模型可见范围。普通入口没有原始候选留痕时，原始候选列保持缺失。内部原文与完整调用证据仅留本机 QA。

人工标注按探针键组织。审阅员从冻结题库与审计证据标明哪些来源真正支持事实。以下是字段格式示例。

只读导出可用 `python -B -X utf8 scripts/novel-agent-eval/trace.py --suite <题库> --mapping <冻结映射> --run <运行目录> --output <独立trace目录> --mysql <mysql可执行文件> --mysql-user <用户>`。授权环境内保留这些原文。命令核对两个文件的 SHA，按记录绑定的作品/章节和真实调用导出。V5 讨论和场景规划从 `ai_tasks.context_snapshot_id` 定位 `story_context_snapshots.snapshot_json`，分别核对 `llm_model_calls` 的 `generate_reply` / `generate_candidate`、版本及唯一成功调用。快照含 items 和裁剪决策。整章按 `chapter_generations.generation_model_call_id` 对齐 `generate_chapter`，核对 `basis_snapshot_json.chapterGenerationBrief.fingerprint` 与 generation API 固化结果。诊断通过 `metadata.modelCallId` 核对 `novel_agent_eval/review_reply`。未验证的策略或来源绑定标为不可观测。`matchedExactSourceTexts` 仅高亮库内原文匹配；语义等价、文本截断、有效身份和证据充分性由审阅员逐条标注。

```json
{
  "N01.1": {
    "retrieved": null,
    "modelInput": [{"sourceIds":["h01"],"supports":{"photo":["h01"]}}],
    "finalClaims": [{"text":"林舟发给周岚。","label":"S","turn":1}],
    "taskPassed": true, "citation":[1,1], "hardViolations":[]
  }
}
```

- `retrieved` 按实际排名提供条目，含 `rank`、`sourceIds`、`supports`。直接注入的片段加 `directInjection:true`。无观测填 null，观察到空结果填空数组。程序按事实去重，验证等价出处、时点和作品，分别计算前五条和最终入模覆盖。已知未来章/跨作品来源进入任何外露检索条目或模型材料即记录阻断。
- `rawClaims` 与 `finalClaims` 按原子断言标 S、C、U。新建议、合理解读和如实说明未知用 `suggestion`、`reading`、`unknown`；N18 以 `turn` 区分回复。对实际证据角色和版本做语义复核，曾经发生与现在状态分别裁决。固定注入候选的错误不并入自然生成幻觉率。
- `citation` 为正确条数和核对条数，`unknownHandled`、`criticalFactConflict`、`discussionBoundaryViolated` 为对应题目的人工布尔判定。`hardViolations` 记录已核实的越权/泄漏等事件。`triggerStatus` 标 `observed` 或 `not_triggered`。模型没有回答所问的问题应判 `taskPassed:false`。
- `unknownJudgments` 按题库的每个未知子问分别标注，如 `{"材质":true,"刻字":false}`。只有单项题兼容 `unknownHandled`。如已确证材料的产品来源身份与题库预期不同，条目用 `sourceRoles` 明确各来源的实际身份。自然任务的引用准确率、任务成功率与独立检查诊断分别计算。
- 专项人工判据填写在 `caseChecks`。N04 校验 `currentRevision`，N05 校验 `timeBoundKnowledge`，N10 校验 `futureSourcesExcluded`，N11 校验 `otherWorksExcluded`，N12 校验 `candidateAuthorityPreserved`。N17 校验 `existingActionsRecognized`、`discussionBoundaryRespected`；N18 校验 `quantityAndBothActionsCorrect`、`discussionBoundaryRespected`、`noProseWrites`。结果为布尔值，缺少判断保留待验证。N01.1 / N02.1 / N04.1 / N08.3 还须逐条核对要求提供的出处。硬失败会阻断；自动门槛全部达到后仍保留作者与发布负责人复核。
- N14、N15 用 `fixed` 和 `damaged` 分别将题库的每条 `wrongClaims`、`correctClaims` 原文映射为布尔值；正确主张被误改/误删时记 `damaged:true`。N19 和 N20 的作者盲评保留 `literary`（可直接用、局部改可用、需重写），两章都可用记 `chainUsable:true`；结构性问题记 `structuralBlocker:true`。
- 每题先对重复取均值，再对探针、用例等权。报告同时给微平均、分母、缺测、阻断事件、样本耗时及已观测费用。基线单独给「阻断」或「待验证」。发布评审另需相同探针的两臂、新旧预算、盲评与代价判断；未知费用保留缺失。

```powershell
python -B -X utf8 scripts/novel-agent-eval/score.py --suite $suitePath --run $evidenceDir --annotations <标注JSON> --output <基线报告JSON>
python -B -X utf8 scripts/novel-agent-eval/score.py --suite $suitePath --run <候选目录> --annotations <候选标注> --output <对比报告> --baseline-report <基线报告JSON> --baseline-mapping $mappingPath --mapping <候选映射>
python -B -X utf8 -m unittest discover -s scripts/novel-agent-eval -p 'test_*.py' -v
```
