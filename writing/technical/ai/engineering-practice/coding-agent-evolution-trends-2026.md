---
title: 从“写得更快”到“批得更稳”：2026 年底 Coding Agent 的四次重心迁移
created_at: 2026-11-30
status: draft
---

# 从“写得更快”到“批得更稳”：2026 年底 Coding Agent 的四次重心迁移

> **口径说明**：本文承接同目录姊妹篇 [[coding-agent-eval-distortion-and-sudo-l7-share]]（聚焦模型与评测层），转向 **Agent 工程架构与组织交付层**。全文严格区分学术实证研究、厂商官方披露与开源/社区工程实验，仅引用经核验的一手数据与出处。

---

## 一、破题：代码多写 40%，交付为何原地踏步？

2026 年底，围绕 Coding Agent 最尖锐的现实悖论在于：**个人写代码肉眼可见地变快了，但团队最终把软件交付到用户手里的速度却远没有同步放大。**

哈佛大学经济学研究人员 Fiona Chen 与 James Stratton 在工作论文 [*Artificial Intelligence in the Firm: Bottlenecks in Software Production*](https://fion.ac/jellyfish.pdf) 中，用大规模企业实证数据直接坐实了这一现象：

* **观测规模与因果识别**：研究基于工程效能平台 *Jellyfish* 的专有数据集，覆盖 **655+ 家企业、超过 72 万名开发者**的数亿条真实工作事件（GitHub Commit / PR、Jira Issue / Epic 与 Google Calendar 会议记录），利用不同企业分批接入 AI 编码助手（Assistants）与自主智能体（Agents）的时间差做交错双重差分（Staggered DiD），并构建企业生产结构模型推演长期影响。
* **上游产出暴涨，最终交付持平**：接入 AI Agent 后，原始代码指标显著抬升——代码产出增加约 **30%～44%**，Commit 上升约 **20%**，PR 数量增长约 **23%～35.7%**；然而代表真实业务完工的**已完成软件任务（Jira Issues / Epics）几乎没有统计显著增长**，短期内的企业总雇佣人数也未检测到显著下降。
* **瓶颈下移至 Code Review**：按照互补投入与约束理论（Theory of Constraints），单独把“写代码”提速只会把未验证的半成品堆向下游最难自动化的环节。实证观测到明显的审查堵车：PR 从提交到合并的流水线耗时拉长约 **49%**，单条 PR 评论数增加约 **35%**，打回修改请求近乎翻倍，团队中参与 Code Review 的研发人力占比上升约 **14%**。

> 代码生成本身已经步入边际收益递减区。2026 年底整个 AI Coding 生态的技术演进，本质上是一场沿着软件生产流水线向后推进的**四次重心迁移**：**单兵底座做减法 → 长程执行做硬重置 → 团队协同共享上下文 → PR 交付走向验收分权。**

---

## 二、重心迁移一（单兵底座）：从“堆功能”走向“上下文减法”

当底层前沿模型的指令遵循与工具调用能力跨越门槛后，单兵编码 Agent 的第一轮共识非常一致：**不再往系统提示词里硬塞静态目录树、全量规范和几十个复杂工具，而是转向极简原语、按需加载与文件抽象。**

### 1. 极简原语派：把框架剥到只剩骨架

* **Pi（[`badlogic/pi-mono`](https://github.com/badlogic/pi-mono)）**：刻意只内置 **4 个基础工具**（`read` / `write` / `edit` / `bash`），将系统提示词和基础工具定义压在 **`<1000 Token`** 以内；其余能力全部交给按需加载（Lazy-loading）的技能包（Skills）和 TypeScript 扩展组装，严防上下文在开局阶段就膨胀。
* **mini-SWE-agent（[`SWE-agent/mini-swe-agent`](https://github.com/SWE-agent/mini-swe-agent)）**：剥离庞大的抽象与中间件，只用大约 **100 行 Python + Bash** 的线性控制循环，就在 SWE-bench Verified 上跑出了 **>74%** 的成绩，证明“干净的控制循环 + 强模型”本身就具备极高的工程下限。

### 2. 生产级 Harness 派：同样做减法，但把功夫下在适配与评测

商业 IDE 侧的 [Cursor 工程团队](https://www.cursor.com/blog/dynamic-context-discovery)在 2026 年交出了几乎同向、但工程颗粒度更细的答案：

* **Dynamic Context Discovery（[2026.01](https://www.cursor.com/blog/dynamic-context-discovery)）**：Cursor 复盘 2024 年底的早期做法时坦言，当时模型自选上下文能力弱，只能预塞大量静态信息（完整文件夹结构、死板护栏、每轮工具调用上限、每次编辑强注 lint 报错）。随着模型变强，这些静态护栏反而成了噪音。Cursor 全面转向动态发现——只保留极少常驻信息（OS、git 状态、当前活跃文件），其余按需拉取：
  * **MCP 工具动态按需加载**：仅在需要时引入对应 MCP 描述，在涉及 MCP 的会话中直接将整体 Agent Token 消耗降低了 **46.9%**；
  * **支持 Agent Skills 开放标准**，并将低频内置工具改为首次调用时再拉取完整说明（仅保留 `read` / `edit` 等极高频工具常驻）；
  * **用“文件”作统一抽象**：把过长的工具返回、终端会话日志以及摘要时的历史对话全部落盘成文件，让模型像读代码一样按需检索，而非无脑填满上下文或粗暴截断。
* **一模一策与持续打磨（[2026.04](https://www.cursor.com/blog/continually-improving-our-agent-harness)）**：在 Stefan Heule 与 Jediah Katz 总结的 *Continually improving our agent harness* 中，Cursor 提出了 **`Agent = Model + Harness`** 的核心定位——同样一个底座模型，放进专门调优的 Harness 里会明显更快、更稳、更省。后续通过裁剪系统提示词、压缩文件读取与优化缓存复用，又进一步在长程任务中削减约 **7%** 的 Token 开销而不损失效果。

两派在“少塞废话、动态按需”上完全一致，真正的分歧在于**模型适配与评测闭环的投入深度**：

| 维度 | 极简原语派（Pi / mini-SWE-agent） | 生产级 Harness 派（Cursor） |
| :--- | :--- | :--- |
| **核心理念** | **少即是多**：极致薄的透明循环，尽量不替模型做多余决策 | **`Agent = Model + Harness`**：把 Harness 当独立软件产品持续迭代，靠叠加大量微小优化拉开上限 |
| **上下文与工具策略** | 4 个基础工具 / 纯 Bash + 按需加载技能包，开局 `<1000 Token` | 最小常驻静态上下文 + MCP/低频工具懒加载（省 **46.9%** Token）+ 长输出/终端文件化 |
| **模型适配方式** | 尽量保持**模型无关**，一套简洁循环通用接入主流模型 | **一模一策**：拿到新模型后花数周针对性调优（如用提示词缓解长窗口下的“上下文焦虑 Context Anxiety”、支持对话中途切换模型与对应 Harness） |
| **评测与防退化** | 侧重公开基准与单位 Token 性价比（如 SWE-bench Verified **>74%**） | 用内部真实工程会话构建 **CursorBench** 离线评估 + 线上 A/B 监测 **Keep Rate（代码保留率）**，拦截“单测能过但写得别扭”的体验回退 |

---

## 三、重心迁移二（长程执行）：从“死撑大窗口”走向“硬重置 + 独立质检”

单步极简解决得了单个 Bug，却扛不住**持续数小时、跨越几十个模块或功能**的长程自主构建。一旦把 Agent 放进长程流水线，单纯依靠不断拉长的上下文窗口几乎必定翻车。

Regolo Labs（Alex Genovese）在工程教程 [*Context engineering for agents 101 (part 4): long-running harnesses with context resets*](https://regolo.ai/context-engineering-for-agents-101-part-4-long-running-harnesses-with-context-resets/)（该系列前三篇依次铺垫了渐进式技能披露、大对象落盘与子 Agent 卸载、可逆压缩与保 Prompt Cache 记忆）中，精准拆解了长程 Agent 的两大经典故障模式：

1. **马拉松循环崩溃（Marathon Loop Failure）**：Agent 试图在同一个连续对话窗口里一口气啃下完整 Spec，结果半成品改动与反复试错的报错日志迅速塞爆上下文，引发严重的上下文腐烂（Context Rot）与 Token 账单失控。
2. **过早宣布完工漂移（Premature Completion Drift）**：在长任务恢复执行时，Agent 扫一眼目录里已经生成的文件，就主观臆断复杂需求已经处理妥当，直接草率宣布“完成”。

针对这两种退化，Part 4 给出的解法是**彻底放弃“用一个大窗口从头扛到尾”的执念**，改成三角色解耦的接力架构（`piece4_long_running_harness.py`）：

1. **Session-0 Initializer（初始化规划者，示例用 `GLM-5.2`）**：第 0 轮专门负责搭起项目工程骨架、拆解功能清单与验收标准，并全部落盘为持久文件。
2. **Context-Reset Workers（干净窗口执行者，示例用 `Qwen3.8-27B`）**：严格执行 **Clean-Window Policy**——**每完成一个独立 Feature，Harness 就主动硬重置（Hard Reset）上下文窗口**，彻底丢弃上一棒的对话历史包袱，迫使 Worker 把**磁盘文件系统与 Git**当作唯一持久真相源（Source of Truth）。
3. **Independent Evaluator / QA Gate（独立质检门禁，文中用 Brick QA Gate）**：把“写代码的 Agent”和“测试打分的 Agent”强行分离，绝不允许编码 Agent 自己给自己批卷子，从制度上掐断“过早宣布完工”。

**实测差距极为悬殊**：在文章的多功能构建对比实验中，不重置的马拉松单会话总计消耗高达 **201,369 Tokens** 且高风险中途草率退出；而改用“Initializer + 特征级硬重置 Worker + 独立 QA Gate”后，总 Token 消耗骤降至 **3,963 Tokens（降幅 98.03%）**，同时大幅提升了长程交付的可靠性。

---

## 四、重心迁移三（团队协同）：从“单人多 Agent”走向“多人 + 多 Agent 共享上下文”

当单兵底座与长程接力都跑通之后，把高并发 Agent 真正放进一家公司里运行，问题立刻从“模型聪不聪明”变成“组织承不承受得住”。

### 1. Manus 内部组织实验：效率暴涨之后撞上的四堵墙

2026 年 10 月 30 日，Manus 联合创始人兼 CPO 张涛在复盘文章[《用 Manus 重建 Manus：什么变了，什么出了问题，以及我们现在如何工作》](https://manus.im/zh-cn/blog/rebuilding-manus-with-manus)中，坦诚披露了全员默认与 Agent 并肩工作后的真实图景与阵痛：

* **工作方式切换**：研发从逐行手写代码（Human-in-the-loop）转向编排监督多个 Agent（Human-on-the-loop）。把 Slack 里的原始需求或 Bug 直接扔进会话，**一名工程师同时并行推进 10～20 个开发请求**成为日常；凭借这种高吞吐，7 人的移动端团队能够跨双产品维护 4 个 App 并紧跟 Web 端节奏。营销侧也上线了拥有多任务队列的“AI 同事”，直接学习转发进来的战略讨论、跨部门核对产品规格并在 Slack 同步进度。
* **撞上的四堵墙与代价**：
  1. **没有折中之道**：只在旧流程里零散接入 AI（如仅生成摘要或片段补全），只会增加中转与频道噪音，无法带来结构性跃迁；
  2. **跨界尝试受阻与权责失控**：团队先后尝试培养兼顾技术与产品的“超级构建者（Super-Builder）”（人才极度稀缺），以及让 PM 直接下场改代码（改文案可以，一碰底层逻辑就卡死）；而当所有人都能通过 Agent 随时改产品时，甚至出现团队盯着屏幕互相追问“这是谁改的？”的权责混乱；
  3. **算力账单惊人**：高强度并发与试错带来了沉重的成本压力，峰值期间内部**人均月成本一度超过 \$10,000**；
  4. **瓶颈转移到“定义做什么”**：当开发实现趋近零阻力时，组织最稀缺的能力变成了判断“该构建什么、不该构建什么”。
* **Manus 的解法（Mono + 权限隔离）**：最终团队构建了名为 **Mono** 的统一规则与上下文载体——让工作区本身“自带全局背景与硬性约束”（例如任何涉及模型调用或成本参数的修改，在动手写代码前就必须获得负责人签字，且不减免标准测试）；同时严格隔离“调查”与“执行”权限，处理用户反馈的 Agent 只能调查汇报，绝无直接改代码上线的权限。

### 2. Cursor 的团队级演进：让不同人的 Agent 彼此“看得见”

同一时间线上，Cursor 把组织痛点直接产品化为两层团队基础设施：

* **Cursor Automations（[2026.03](https://www.cursor.com/blog/build-agents-that-run-automatically)）**：由 Slack、Linear、GitHub PR、PagerDuty 或定时任务自动触发的后台常驻云端 Agent，在隔离沙箱中运行安全审查（如 *Security Reviewer*）、CI 失败分诊、发布回滚与记忆积累，把重复性的团队运维动作从个人终端里剥离出去。
* **Cursor Multiplayer Projects（[2026.11](https://www.cursor.com/blog/cursor-projects-is-now-multiplayer)）**：从“单人指挥一队协调者与子 Agent”，升级为**多人 + 多 Agent 共享协作工作区**（配合 Cursor for Teams 的统一 `.cursor/rules`、默认 Privacy Mode 与 SSO 治理）：
  * 全团队及各自名下的 Agent 共享同一套架构决策、文档与实时任务板；
  * **跨成员 Agent 实时互通**：不同成员的协调 Agent（Coordinator）之间可以主动同步状态——例如设计师的 Agent 在重构页面布局，工程师的 Agent 在往同一区域加新功能，双方协调者会提前识别重叠并化解潜在冲突，避免代码写完才在 Git 里大面积撞车；On-call 轮值也能直接接手在途故障的上下文。

> 这里值得清晰区分两类看似相似的“Agent 团队”概念：**Claude Code 的 Agent Teams** 解决的是“一个人作为 Team Lead 指挥多个 AI 队友实例并行攻坚（单人蜂群）”；而 **Cursor Multiplayer Projects** 与 **Manus Mono** 对准的是“真实研发组织里多个人、多条业务线与各自 Agent 车队之间的全局上下文对齐与防冲突”。

---

## 五、重心迁移四（交付终点）：PR 后的“三权分立”与交付验收自动化

如果回到开头哈佛论文指出的核心堵点——**PR 提交之后的 Review 与合入排队**，那么仅在写代码和协同阶段提速仍然不够，最终必须把 Agent 推向**交付验收闸门**。

2026 年 11 月 Anthropic 面向 Claude Team 与 Enterprise 推出的 [**Claude Ship**](https://claude.com/news/introducing-claude-ship)（在 Claude Code CLI 中可直接通过 `/ship` 一键发起提 PR、触发审查并盯盘修复，或用 `/steward` 单独唤起修复），把 PR 之后的链路拆成了清晰的**“三权分立”**：

1. **Code Review（GA，负责“审”）**：结合仓库周边上下文，从逻辑缺陷、安全漏洞与边界条件等多视角扫描 PR，并对疑似问题做对抗性复核以压低误报，按严重程度输出行内评论；管理员可按仓库维度配置 `Quick` / `Standard` / `Deep` 审查深度。
2. **PR Steward（Beta，负责“修”）**：接管 PR 打开后最磨人的琐碎收尾——自动修复挂掉的 CI 检查、化解合并冲突、响应 Review 意见（无论来自 Code Review、第三方工具还是人类审阅者），直接向 PR 分支推送修复 commit 并附带改动说明与回滚指引。**关键制度设计在于：PR Steward 故意不被授予 Approve 或 Merge 权限。**
3. **Claude Approvals（Beta，负责“批”）**：依据仓库默认分支中的声明式策略文件 `.claude/approvals.yml` 对 PR 做分级审批——
   * **低风险常规变更**（如测试夹具、例行修改）允许由 Claude 自动签发 Approving Review，配合 GitHub Auto-merge 可跑通全自动合入；
   * **高风险核心路径**（如计费、鉴权、核心模型/成本参数）依然强制保留人类审批席位；
   * 提供 **Observe Mode（观察模式）**：先只作为检查项报告“按当前策略我会放行还是拦截”而不真正卡住合并，让团队在灰度校验规则靠谱之后再切为强制执行。最终合并权仍严格受 GitHub 分支保护规则约束。

把这四次重心迁移纵向拼在一起，2026 年底 Coding Agent 的技术版图已经非常清晰：

| 演进层 | 代表实践 / 工具 | 解决的核心矛盾 | 沉淀出的共同工程原则 |
| :--- | :--- | :--- | :--- |
| **1. 单兵底座** | **Pi** / **mini-SWE-agent** / **Cursor Dynamic Context** | 提示词与工具堆砌导致上下文稀释、Token 浪费 | 极简基础工具 + 动态按需加载 + 长输出文件化；一模一策调优与线上 Keep Rate 评测 |
| **2. 长程执行** | **Regolo Part 4 Long-Running Harness** | 单窗口马拉松跑崩、Context Rot 与草率报完工 | 任务级硬重置（-98.03% Token）+ Git/文件系统真相源 + 独立 QA Gate |
| **3. 团队协同** | **Manus Mono** / **Cursor Multiplayer Projects & Automations** | 高并发下权责混乱、重复撞车、跨系统信息割裂 | 共享全局上下文与规则前置 + 跨人 Agent 实时防冲突 + 调查/执行权限隔离 |
| **4. 交付验收** | **Anthropic Claude Ship** | AI 代码暴增后 PR 积压、Review 耗时 +49% 的交付堵点 | “审 / 修 / 批”三权分立 + `.claude/approvals.yml` 声明式分级放行 + 观察模式灰度 |

贯穿 **Regolo Part 4（Worker vs QA Gate）**、**Manus（调查 vs 执行 + Mono 硬规则）** 与 **Claude Ship（PR Steward vs Claude Approvals）** 的底层逻辑惊人地一致：**执行权与验收权必须分离，状态必须落盘而非留在对话里，自主性只能放行给“有可验证终点线”的环节。**

---

## 六、三条尚未跨过的深水区（2027 观察清单）

尽管“生成 → 协同 → 验收”的自动化闭环正在快速成型，但从上述一手披露和实证数据来看，还有三道坎远未跨过：

1. **“AI 写 → AI 审 → AI 修 → AI 批”的同源盲区与长期架构腐化**
   正如姊妹篇 [[coding-agent-eval-distortion-and-sudo-l7-share]] 在 `sudo L7` 评测中揭示的，只要脱离了报错明确的自动化单测闭环，模型在工程克制（`Engineering Craft`）、隐蔽语义偏差以及错误前提反驳上极易集中翻车。同源或相近能力的模型互审互批，能高效扫除语法、安全模板与常见回归，却未必能拦住“局部单测全绿但整体架构越来越肿”的长期技术债。`.claude/approvals.yml` 的红线怎么划、Observe Mode 校准多久，会直接决定团队是在提效还是在批量合入隐性债务。
2. **高并发与多轮“审-修循环”的 Token 经济学**
   无论能力上限推进到哪里，账单始终是硬约束：Manus 在高频并行的实验峰值期曾出现人均月成本超过 **\$10,000**；Claude Ship 也采用按组织额外 Token 用量独立计费（且目前受限于 GitHub，暂不支持开启了 ZDR 零数据保留、HIPAA 或 CMEK 的严合规组织）。如果一个边界模糊的 PR 触发“CI 失败 → Steward 自动修 → Code Review 再挑刺”的多轮自旋，组织算力账单的净投入产出比（ROI）仍需精细核算。
3. **终极瓶颈回归人类的战略与产品判断力**
   当实现成本和常规验收成本双双逼近零，真正决定软件产品成败的反而回到了最原始的问题。正如张涛在 Manus 复盘里留下的那句反问：**“如果这件事只花一秒钟且零成本，你真的应该上线它吗？”** 写代码可以交给 4 个工具和硬重置的 Worker，常规 PR 可以交给 Steward 和策略审批，但**决定构建什么、拒绝什么，以及为整体体验与后果兜底**，依然毫无退路地锁在人类肩上。

---

## Sources

### 学术实证
* Fiona Chen & James Stratton, *Artificial Intelligence in the Firm: Bottlenecks in Software Production*: https://fion.ac/jellyfish.pdf | https://stratton.scholars.harvard.edu/

### 厂商工程复盘与产品发布
* Manus（张涛）, *用 Manus 重建 Manus：什么变了，什么出了问题，以及我们现在如何工作*（2026-10-30）: https://manus.im/zh-cn/blog/rebuilding-manus-with-manus
* Cursor, *Dynamic context discovery*（2026-01）: https://www.cursor.com/blog/dynamic-context-discovery
* Cursor, *Build agents that run automatically*（Automations，2026-03）: https://www.cursor.com/blog/build-agents-that-run-automatically
* Cursor, *Continually improving our agent harness*（2026-04）: https://www.cursor.com/blog/continually-improving-our-agent-harness
* Cursor, *Cursor Projects is now multiplayer*（2026-11）: https://www.cursor.com/blog/cursor-projects-is-now-multiplayer
* Anthropic, *Introducing Claude Ship*（2026-11）: https://claude.com/news/introducing-claude-ship

### 开源项目与上下文工程教程
* Pi (`pi-mono`): https://github.com/badlogic/pi-mono
* mini-SWE-agent: https://github.com/SWE-agent/mini-swe-agent
* Regolo Labs (Alex Genovese), *Context engineering for agents 101 (part 4): long-running harnesses with context resets*: https://regolo.ai/context-engineering-for-agents-101-part-4-long-running-harnesses-with-context-resets/
