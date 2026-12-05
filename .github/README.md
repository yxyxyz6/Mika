<div align="center">

# Mika · 通话人设版（persona-calls）

**让 Mika 替你打电话时像个靠谱的真人秘书：有人设、懂你的资料、开口就说正事，回话快。**

基于 [wangzan101/Mika](https://github.com/wangzan101/Mika) 的社区分支，专注 **AI 电话** 体验。其余功能与原版一致。

<a href="https://github.com/yxyxyz6/Mika/releases/latest"><img src="https://img.shields.io/badge/下载%20APK-Android%2010%2B-2ea043?style=for-the-badge&logo=android&logoColor=white" alt="下载 APK" /></a>
<a href="https://github.com/wangzan101/Mika"><img src="https://img.shields.io/badge/原版-wangzan101%2FMika-555?style=for-the-badge&logo=github" alt="原版" /></a>

简体中文 · [English](#english)

</div>

<!-- 截图占位：通话人设页、机主资料页、场景模板页、一通订位电话的通话记录（建议 3–4 张竖屏截图，放 docs/media/persona/） -->
<!-- 演示占位：一段 30 秒内的订位电话录屏 GIF / 视频（对方声音已获同意或使用测试号码） -->

## 和原版有什么不同

| | 原版 Mika | 本分支 |
|---|---|---|
| 打电话的口吻 | 通用 AI 助手 | 可选人设卡（学姐 / 御姐 / 学长，或自己写），统一自称「〇〇的秘书」 |
| 你的资料 | 每次在任务里写 | 「机主资料」存一次，按条勾选哪些允许在电话里报 |
| 常打的电话 | 每次重新描述 | 场景模板：餐厅订位、理发、酒店改期、快递、诊所、退订、报修、保养、110/119/120… 套用后改店名时间即可 |
| 回话速度 | 每句现想 + 现合成 | 拨号前就把开场、来意、常见问答写好并预合成；对方说完由 Jev 判断直接播哪句，选不中才现想 |
| 朗读 | 原样念 | 电话口语化：号码 3-4-4 分组、6:30 读成「六点半」、去掉分店括号；可选 Fish 语气标签（[轻笑] 等） |
| 开场 | 先核对对方身份 | 外拨有任务时「喂，您好」→ 对方一应就直接说来意 |
| 华为 / 荣耀 | 通话中对方听不到 AI | 已兼容（也已提交给原版，见下） |

## 功能列表

- **通话人设卡**：年龄、性格、口头禅、说话样本；`{称呼}` 会自动换成机主资料里的称呼。被认真问「你是不是机器人」时**如实说是 AI 秘书**（任何人设都改不掉）。
- **机主资料**：称呼、手机、地址、忌口、会员卡号等 18 项预设，**默认全部为空**，每项单独勾选是否允许在电话里使用。
- **场景模板**：11 个示例模板（店名、地址均为示例），可增删改；对 Mika 说「用餐厅订位模板，店换成××，周六七点」即可。模板不带号码，号码只认你明说的，拨号前照常让你确认。
- **预合成 + Jev 选播**：整通台词（开场、来意、分支、常驻问答）提前合成，接通即播；后台预测下一轮并提前合成。
- **电话口语化与 Fish 语气标签**：只在标准通话（文字 → 朗读）里生效，实时语音模型不加方括号。
- **紧急电话口吻**：110/119/120 模板用「我们家 / 家里人」的说法，先说事再说地址；紧急号码的拨打限制完全沿用原版。
- 附带：生成图片 / 视频的主备服务商自动切换、OpenAI 兼容网关的视频生成（画风 / 运镜预设、长视频多模型），生成时进度行写明大概要等多久。

## 安装

1. 到 [Releases](https://github.com/yxyxyz6/Mika/releases/latest) 下载 `Mika-persona-<版本>.apk`，在 Android 10 及以上安装。
2. Release 里的 APK 使用独立包名 `com.wangzan101.mika.persona`，可以和原版**同时安装**，数据互不影响；不能覆盖安装原版，也不会收到原版的自动更新。
3. 首次使用按原版的引导完成模型、无障碍 / Shizuku 等设置，见 [原版文档](https://github.com/wangzan101/Mika#get-started-in-three-steps)。

## 配置

1. **电话本身**：按原版「电话」设置完成默认 SIM、通话权限检查。
2. **朗读（TTS）**：设置 › 语音 里选朗读服务。推荐 Fish Audio 或任意 OpenAI 兼容的 `/audio/speech` 服务；用 Fish 时可在「通话人设」里打开「Fish 语气标签」。Key 只存在本机。
3. **想（通话用的模型）**：在 **作者原有的「语音 › 通话方式 › 想」** 里选模型。本分支平时用 low 思考档位，紧急电话自动提到 medium。
4. **Jev 判断**：设置里「Jev 判断」配置一个快速的小模型，用于在预合成的句子里选播；不配置也能用，只是每句都现想。
5. **通话人设**：电话 › 设置 › 通话人设：开启人设、选一张卡、填「机主资料」并勾选允许报的项、按需编辑场景模板。

## 合规与边界

- AI 打出的电话**会如实告知自己是 AI 秘书**（被问到时），不冒充真人、不冒充机主本人。
- 只拨打你明确给出的号码；拨号前需要你确认；紧急号码（110/119/120 等）的限制沿用原版，本分支只改说话方式。
- 机主资料只有勾选的条目会进入通话；所有资料与 Key 只保存在你的手机上，本分支不加任何服务器。
- 请遵守当地关于通话录音、自动外呼和个人信息的法律法规；不要用于骚扰、营销外呼或任何欺诈用途。

## 与原版的关系

- 通用的修复都以独立 PR 提交给原版（华为 / 荣耀通话无声、新对话首次生图报错、汇报行显示后台生成的图和视频、OpenAI `/videos` 视频后端等），合并后本分支随原版同步。
- 本分支会定期合并原版 `main`。原版的问题请到 [原版 Issues](https://github.com/wangzan101/Mika/issues)；本分支特有功能（人设、模板、预合成）的问题请在本仓库提。

## 致谢

感谢 [wangzan101/Mika](https://github.com/wangzan101/Mika) 及其全部贡献者。本分支沿用原版的开源许可（见 [LICENSE](../LICENSE) 与 [NOTICE](../NOTICE)）。

---

## English

**Mika · persona-calls** is a community branch of [wangzan101/Mika](https://github.com/wangzan101/Mika) focused on AI phone calls.
It adds persona cards for the calling voice, a saved owner profile with per-item consent, reusable call templates
(restaurant booking, haircut, hotel change, parcel, clinic, cancellation, repairs, car service, emergency numbers),
pre-synthesised call scripts with a fast picker model (Jev) for low-latency replies, phone-style spoken text and optional Fish Audio emotion tags.
The AI always says it is an AI secretary when asked, only dials numbers you explicitly give, and keeps upstream's emergency-number limits.
Everything else is upstream Mika; general fixes are sent upstream as separate pull requests.
Download the APK from [Releases](https://github.com/yxyxyz6/Mika/releases/latest); it installs side by side with the official app.
