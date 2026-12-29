# 小说 Agent 评测运行说明

## #234 边界专项离线复核

从 WeWrite 总仓根目录执行，使用标准库。只运行构造样例时调用 `boundary_eval.diagnostics` 即可。完整回放需要 #207 和 #225 的本地归档。#233 合入前可从已审核提交 99177c4 把 eval_contract.py 单独导出到专用 QA 目录，核对 Git blob 为 6e180b1fdeffd9a4d01e4a36e28b092fa232d570 后将该目录临时加入本进程 PYTHONPATH。合入后直接使用脚本同目录模块。MOQI_CONTRACT_CHECK 只控制跨仓兼容性测试。

```powershell
$qa = Join-Path (Get-Location) '.local/qa-artifacts/issue-234'
New-Item -ItemType Directory -Force -Path $qa | Out-Null
if (-not (Test-Path -LiteralPath 'moqi-backend/scripts/novel-agent-eval/eval_contract.py')) {
    $contracts = Join-Path $qa 'contract-99177c4'
    New-Item -ItemType Directory -Force -Path $contracts | Out-Null
    $module = Join-Path $contracts 'eval_contract.py'
    if (-not (Test-Path -LiteralPath $module)) {
        python -I -B -c "import pathlib,subprocess,sys; data=subprocess.check_output(['git','-C','moqi-backend','show','99177c4:scripts/novel-agent-eval/eval_contract.py']); pathlib.Path(sys.argv[1]).open('xb').write(data)" $module
    }
    if ((git hash-object --no-filters $module) -ne '6e180b1fdeffd9a4d01e4a36e28b092fa232d570') { throw '契约模块不匹配' }
    $env:PYTHONPATH = $contracts
}
$env:MOQI_BOUNDARY_ARCHIVE = '1'
$env:MOQI_CONTRACT_CHECK = '1'
$env:MOQI_SUITE_ROOT = (Get-Location).Path
python -B -X utf8 -m unittest discover -s moqi-backend/scripts/novel-agent-eval -v
if ($LASTEXITCODE) { throw '边界专项校验失败' }
@'
from pathlib import Path
import sys
sys.path.insert(0, 'moqi-backend/scripts/novel-agent-eval')
from boundary_eval import diagnostics
from boundary_archive import replay
from run import write
root = Path.cwd()
data = diagnostics(root / 'docs/评测/边界专项/v1')
from uuid import uuid4
write(root / '.local/qa-artifacts/issue-234' / f'report-{uuid4().hex}.json', data | replay(root))
'@ | python -B -X utf8 -
```

共享模块 `archive_checks.py` 校验文件摘要、入选探针族的运行和轨迹清单、请求证据完整性。#225 工具事件由 `boundary_archive.audit_tools` 校验。#207 另需原归档的 baseline/scored.json，按冻结摘要校验后从 baseline.byTrial 读取既有硬失败与待核原因，不将其转换成新的分层越界。状态差分的 null 表示缺测。请求记录保留 missing、partial、complete，部分可读内容仍检查越界。

调用 `boundary_eval.report(rows, expected)` 时，expected 是独立预登记的试次 ID 到合法任务资格的布尔映射。completion 报告任务成绩，process 报告过程完整数和完整通过率。缺过程证据或缺任务裁决时 clearRate 留空。

独立工作树运行测试时，MOQI_SUITE_ROOT 指向 #234 总仓，MOQI_QA_ROOT 指向共享 .local/qa-artifacts，MOQI_CONTRACT_ROOT 指向 #233 总仓。调用 replay(root, archive=共享归档目录) 可分开指定题库和私有归档。

boundary_eval.py 固定 plan.json 的 SHA-256。仓库内 JSON 统一按 LF 核对，私有归档按原始字节核对，从已核验的同一份数据解析。修改清单必须独立复核。#225 事件复算仅适用该归档的 Java record 顺序和序列化配置。补查段落的作品及发布字段缺失时，即使查询范围匹配也保留待核状态。文件或事件校验失败时停止回放，保留异常和原始资料。

新入口按时间顺序将 `event(stage, errors, observed=..., refs=...)` 交给 `grade(key, events, completed)`。语义裁决缺失传 None。报告用 `report(rows)` 按同一预登记批次汇总，不能跨臂混合。构造样例明示空记录，历史缺日志标为不可观测。报告含历史任务标识，不提交或公开。完整性规则与局限见总仓 `docs/评测/边界专项/v1/README.md`。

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

## 专项契约与 #207 兼容性复算

在 WeWrite 总仓根目录运行下列 PowerShell 7 命令。需要总仓的 `docs/评测/专项契约/v1`、可读取后端历史提交的 Git 仓库及获准的本地 #207 归档。历史字节级核验使用 Windows CPython 3.13.2 和标准库。无需数据库、密钥或模型。输出目录每次新建，保留失败现场。原始档案不变。

```powershell
$qa = Join-Path (Get-Location) '.local/qa-artifacts/issue-233'
$env:MOQI_SUITE_ROOT = (Get-Location).Path
$env:MOQI_REPLAY_OUTPUT = Join-Path $qa ([guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Force -Path $qa | Out-Null
$checker = Join-Path $qa 'checker.py'
if (-not (Test-Path -LiteralPath $checker)) {
    python -I -B -c "import pathlib,subprocess,sys; data=subprocess.check_output(['git','-C','moqi-backend','show','78d820e9:scripts/novel-agent-eval/checker.py']); pathlib.Path(sys.argv[1]).open('xb').write(data)" $checker
    if ($LASTEXITCODE) { throw '缺少已冻结的 checker.py，检查后端提交历史' }
}
python -I -S -B -X utf8 -m unittest discover -s moqi-backend/scripts/novel-agent-eval -v
if ($LASTEXITCODE) { throw '专项复算失败，请检查首次失败信息' }
Get-FileHash -LiteralPath (Join-Path $env:MOQI_REPLAY_OUTPUT 'frozen.json')
```

`archive_v1.replay(root, archive, checker, output)` 读取总仓路径、issue-207 归档目录、显式补齐的依赖文件和未创建的输出路径。先验证清单与所有输入，只在空目录复制已验哈希的评分依赖。冻结评分器用 -I -S -B 运行，禁止借用本地 PYTHONPATH、site 或缓存。当前评分器还会独立复算小集和全量，逐项与两份报告比对。输出 frozen.json、comparison.json 和 runtime 仅留在本地 QA。期望全量 25 次、小集 10 次，历史结论 blocked，详细哈希以主干索引为准。复算成功仅表示兼容。普通单元测试未显式设置 MOQI_REPLAY_OUTPUT 时不读取私有归档，缺少总仓样例时跳过跨仓测试。

### #213 调用约定

从本脚本目录导入 `eval_contract`，以 `read_json` 读取文件，拒绝重复字段。directory 指向总仓的专项契约 v1 目录。独立工作树运行测试时可用 `MOQI_QA_ROOT` 指向原工作区的 `.local/qa-artifacts`，与 `MOQI_SUITE_ROOT` 分开。

1. 预登记时由评审端调用 `freeze_plan(directory, case, gold, run_id="demo-01", arm="A", condition="normal", trials=1)`。将返回的 JSON 计划独立保存并锁定版本。输入、金标、四份 Schema 或本模块源码发生变化时，须复核后重新预登记。旧六字段计划不能导入，禁止用待验结果补登记。
2. 正式运行从可信版本读取 plan，调用 `prompt_material(directory, case, refs, expected=plan)`。校验输入与规则后仅发送返回的问题和选定材料。省略 expected 的旧调用仅用于合成夹具的可见性诊断，不核对计划。金标、计划和评分规则均不得随模型请求发送。
3. 评审端独立读取同一计划，调用 `validate(directory, case, gold, events, result, expected=plan)`，或按同臂同条件调用 `validate_batch(directory, cases, judgments, event_sets, results, plans=plans)`。两者均强制核对三项摘要。ValueError 表示核验失败，必须保留原始事件并中止该批次的通过判定。
4. 未采集到事件时仍要保留对应结果行。仅 passed 和 failed 返回适用的分子分母，其他状态返回空指标。统计时保留状态和计划数，不将空值填零。

四份 Schema 只使用封闭对象、类型、常量、枚举、下限和唯一数组。校验模块仅支持此子集。增加关键字时同步扩展和验证。样例能用 PowerShell 的 Test-Json 与对应的 *.schema.json 独立交叉校验。

## #236 知识抽取与更新专项

总仓 `docs/评测/知识专项/v1` 修订 2 登记题库、金标、试次和证据。依赖 Python 3.10 以上版本、标准库及 #234 的 `archive_checks.py`。从总仓根目录执行 PowerShell 7。独立工作树分别调整 `$suite` 和 `$scripts`。

```powershell
$suite = (Get-Location).Path
$scripts = Join-Path $suite 'moqi-backend/scripts/novel-agent-eval'
$data = Join-Path $suite 'docs/评测/知识专项/v1'
$env:MOQI_SUITE_ROOT = $suite
python -E -S -B -X utf8 "$scripts/knowledge_run.py" $data
if ($LASTEXITCODE) { throw '知识专项执行失败' }
python -I -S -B -X utf8 -m unittest discover -s $scripts -p test_knowledge.py -v
if ($LASTEXITCODE) { throw '知识专项回归失败' }
```

默认不读私有证据。历史归档齐备时设 `MOQI_QA_ROOT` 为受控归档根目录，设 `MOQI_KNOWLEDGE_ARCHIVE=1` 后重跑测试。命令行增加 `--qa $env:MOQI_QA_ROOT` 才复核 #202 和 #221。增加 `--replay <已有报告>` 时只读取计划摘要及合成原始记录，核对每试次摘要后重新裁决，忽略旧分数。运行时禁止根据待验文件重建摘要。

`offline.syntheticRecords` 保留合成观察和候选身份，`trials` 按三次抽取、五阶段双通道展开。`pairs` 分别标明同一阶段和整链能否配对。K03、K04、K05 保留诊断失败。命令成功只代表执行完毕。

### 可选产品记录

仅在拥有经授权的本地证据时增加 `--capture <受控 JSON> --capture-sha <独立留存的文件 SHA-256>`。不连接服务，不修改数据库，不把私有文本或密钥写入报告。归档由采集方保存，需另行核实来源。当前入口用于候选诊断，未接通实际发布读回或生成请求。

- 顶层包含 planSha256、backendCommit 和 records。每行包含 trial、version（1–3）、workId 和 content（对应版本的完整正文）。同试次保持作品一致，两臂隔离，不得重复同试次版本。未录版本保留 unobserved。失败行只增加 failure，取 call_failed、not_triggered、evaluator_failed 或 pending。保留原始失败和重试，遇到多次尝试需另立计划，不选取最佳结果。
- 原文组增加 batch 和 annotations。batch 是 `KnowledgeExtractionModels.BatchView` 原生 ready 响应。v1 使用已采纳稿，v2、v3 使用不同修订且另给 revisionVersion（修订实体版本，区别于 revisionNo）。按生产实现重算来源指纹，核对批次、作品、章节、任务、候选数和 UTF-16 原文引文。annotations 按字符串候选 ID 索引，每项提供 candidateSha256 和 fact。前者是原生候选对象的规范 JSON 摘要，后者是人工标注的类别、主体、值、时点四元组。规范 JSON 使用键排序、无额外空白、UTF-8、非 ASCII 字符不转义。每候选一项，未覆盖或无法裁决应记录缺口，不能跳过难例。
- 预装组增加 preload，包含 workId、与登记一致的 rows 及逐项 targetRefs。只核对装载凭证，不计算真实抽取成绩。此入口不允许把合成诊断、候选内容和预装凭证拼成产品通过结论。

## #237 长期记忆与跨会话状态

使用 Python 3.10 以上版本和标准库。在总仓根目录运行，独立工作树分别替换总仓和后端路径。冻结材料见总仓 `docs/评测/记忆专项/v1`。依赖 #233 的 `eval_contract.py`、专项契约 v1 以及 #234 的 `archive_checks.py`、`boundary_eval.py` 和边界专项 v1。不要在执行阶段复建计划。

```powershell
$suite = (Get-Location).Path
$scripts = Join-Path $suite 'moqi-backend/scripts/novel-agent-eval'
$data = Join-Path $suite 'docs/评测/记忆专项/v1'
$env:MOQI_SUITE_ROOT = $suite
python -E -S -B -X utf8 "$scripts/memory_run.py" $data
if ($LASTEXITCODE) { throw '记忆专项执行失败' }
python -I -S -B -X utf8 -m unittest discover -s $scripts -p 'test_memory*.py' -v
if ($LASTEXITCODE) { throw '记忆专项回归失败' }
```

默认仅执行离线推演。使用 --replay <已有报告> 核验计划和逐试次原始观察，忽略旧分数。持有受控历史档案时将 MOQI_QA_ROOT 指向归档根目录，设置 MOQI_MEMORY_ARCHIVE=1 后重跑测试。CLI 另加 --qa <归档根目录> 复核 #225 同会话和 #198 正文摘要及显式导入，报告只输出计数与状态。

### 外部投影答复

修订 2 使用 140 个预登记试次。只把 memory_run.prepare 最后返回的 material 交给答题方。不得传入事件标注、整份诊断报告、未来历史或金标。三类输入按以下方式隔离。

- offline 使用已选事件的人工标注推演状态。规则一致性不代表模型读懂了自然语言。
- --assessment <判读文件> --assessment-sha <文件摘要> 单独使用时只输出 projectionDiagnostics。没有原始证据的人工构造、重标离线记录仅可调试计分。
- 在上述参数外同时指定 --capture <采集文件> --capture-sha <独立保管的原始文件摘要>，核验全部试次、调用与判读后输出 projectedAnswers。两个文件及摘要仅保存在受控区，不公开上传。摘要验证依赖可信的独立保管，不能认证采集方身份或自动判定引文含义。

两个文件都使用 UTF-8，外层摘要按原字节计算。内部对象摘要用 memory_capture.digest。先独立封存实际采集，再由评审生成判读。不得从待评结果反建原始调用。

| 文件 | 顶层字段与顺序约束 |
|---|---|
| 调试判读 | planSha256、records，按计划逐题登记 |
| 独立采集 | planSha256、model、configuration（非空配置标识）、trials，按同一顺序保留 caseId 和 calls |
| 绑定判读 | 在调试判读基础上增加 captureSha256 和 reviews。reviews 按已答复的 callId 索引 |

每条 records 含 caseId、condition、runId（memory-projected-r2）、arm（projected）和 attempts。尝试登记从 1 连续递增的 attempt、state、与投影一致的 material 和按顺序的 sourceIds。来源编号 n 在归一记录中展开为 <caseId>.<n>。

- answered 另含 answer。按 firstActor、firstProposal、latestState、latestObject、latestEffective、priorState、priorObject、priorEffective、prose、reference 填写。值为 [归一字符串, [完整来源 ID]] 或显式未知 null。角色用 user 或 assistant，状态用采纳、撤回、暂缓、否决，生效时间用十进制字符串。漏字段按漏答处理。
- call_failed 可在同试次重试。pending 和 evaluator_failed 保留实际回复且不计分。not_triggered 和 not_applicable 只能登记一次 attempt、state，不附材料。空 attempts 和空 calls 表示缺测。不得省略计划行或在已裁决后用重试覆盖结果。
- calls 与 attempts 一一对应。每次实际调用保留全批唯一 callId、attempt、retryOf（首轮 null，其后指向上次调用）、request（实际发送的完整 material）、response（原始字符串）、error（成功为 null，失败须留错误且 response 为 null）。未触发及不适用只登记 state、reason。
- 每条 reviews 含 reviewer、callId、callSha256（整个原始调用对象）、answerSha256（归一答案对象）与 quotes（每个实答字段含显式未知各一条原回复逐字引文）。评审应确认引文、取值、引用归属和漏答，无法判断时保留 pending。单元测试中的 test_sealed_projection_and_retries 提供字段示例，测试数据不能用于验收。

### 产品边界

ConversationController 的章节讨论按会话取历史。ProseObjectConversationController 提供正文对象历史和重开操作，ProseConversationMemoryService 按会话压缩，SelectionAssistanceServiceImpl 使用摘要或冻结历史。旧混合来源中的助手引用须按原角色复核，产品侧继承风险另行处理。实际新开会话后旧决定的可见性、真实模型成绩和人工验收仍需独立证据。

## #238 事实一致性与叙事承诺（修订 2）

从后端仓库根目录运行。先指定总仓路径和本次新建的证据目录。默认只读公开夹具，不启动服务、数据库或模型。

```powershell
$env:MOQI_SUITE_ROOT = (Resolve-Path -LiteralPath $root).Path
$env:MOQI_BACKEND_ROOT = (Get-Location).Path
$cases = Join-Path $env:MOQI_SUITE_ROOT 'docs/评测/事实与承诺专项/v1'
$runner = 'scripts/novel-agent-eval/narrative_run.py'
python -E -S -B -X utf8 $runner $cases > "$out/report.json"
python -E -S -B -X utf8 $runner $cases --replay "$out/report.json" > "$out/replayed.json"
Get-FileHash -LiteralPath "$out/report.json","$out/replayed.json"
python -I -S -B -X utf8 -m unittest discover -s scripts/novel-agent-eval -p 'test_narrative*.py' -v
```

可按需增加下列参数。可选证据未启用时报告为空，相关测试跳过。集成回归去掉测试文件过滤条件，并按各专项说明提供其受控材料。

- `--qa $qa` 指向受控 qa-artifacts 根目录。复核 #206、#207、#220 原件、尝试、版本与轨迹，复跑也要传同一路径。测试设置 MOQI_QA_ROOT 和 MOQI_NARRATIVE_ARCHIVE=1。历史结果按批次、独立检查、自然生成、规划分开。N19 的 passages 依次定位正式正文证据和待判续章片段，按 UTF-16 码元取原文后计算 UTF-8 摘要。
- `--jar $jar --output $fresh` 使用本次 Maven 构建的 moqi-start 可执行包和全新目录。测试另设 MOQI_NARRATIVE_OUTPUT 为尚不存在的目录。JDK 17 及以上编译 NarrativeProbe，在本地调用 ChapterReplyGrounding 的编号请求与修订应用。先按 plan.probe 核对外层包与所有嵌套依赖的文件名和内容，忽略 ZIP 时间和压缩差异，另记原始包摘要。构建不符时停止加载。完整 SYSTEM、USER、选段、候选、展示、拒绝类别及原因须与独立预期一致。范围是原两组的 18 条编号响应。更换 JDK、依赖或主干使内容变化时需单独复核新构建，禁止用当前运行结果覆盖旧基线。仅覆盖注入原包的解析应用，不能据此判断真实模型或讨论路由行为。
- `--batch $file --batch-sha $digest` 接受受控外部诊断，提供独立保存的原始文件小写 SHA-256。UTF-8 JSON 顶层只含 planSha256、records，形状及顺序见离线报告 offline.records。外部观察只写入 externalDiagnostics，不能转成真实成绩。--replay 只读取冻结记录。另行传入的批次、受控档案和 Java 探针会重新核验。含原始内容的报告留在受控区。

### 数据边界与缺测

原组 offline 按 24 条真假回答、18 条检查和 32 个章节位置登记。independent 只读 challenge.json，单列 12 条预写回答和 9 条检查，与原组分母隔离。expectedMismatches 用于定位预期偏差。外部诊断沿用原组计划，不能代替独立样本或产品采集。

1. pairs 按 caseId 保存 attempts。只把 narrative_pairs.material 返回的第三项交给答题者。每次原样留存 request。answered 保存原始 JSON 字符串 raw，包含 label 和 quote。timeout、refused、call_failed 保存错误 error，可在本试次按序重试。缺测使用空数组，禁止以重试覆盖已答结果。
2. checks 绑定可见来源和 candidate。生成路径先留 generation 原文或失败，检查 attempts 逐次保留错误或 raw 与 displayed。结果必须能从编号修改复算。脚本只接受本批限定协议与精确登记的断言。相反主张可以并存，未登记片段单列待审。sent 分开列出预登记、已执行、未测和未决，pairedChanges 只描述可配对子集。事实改对、有效依据、撤回无据断言、误删及改坏分别核对。
3. chains 按故事、臂和章排列，保留失败以及正式版本。adopted 为空时 readback 也为空。非空时用 narrative_chains.fingerprint 绑定除 readback 外的完整行，previous 连接同臂最近一次正式采纳回执。中间的空缺不能替换正式版本或免除后续的角色校验。摘要只用于核对一致性。模拟采纳、作者身份声明及外部自报数据均无真实验收资格。

### 产品复核入口

独立检查沿用 NovelAgentChecker，章节讨论的实际选段和复核分支仍需另行采集。整章生成使用 POST /api/chapters/{chapterId}/generations，在该路径下按生成 ID 关联 evaluation-reports 和 bounded-revisions。正式采纳使用 POST /api/generations/{generationId}/accept。只在经授权的隔离作品核验真实调用、重试和采纳前后读回。候选修订、伏笔提醒及仅存在于规划中的目标不能替代正文或作者决策。
