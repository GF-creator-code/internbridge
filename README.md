<h1 align="center">🍀 InternBridge · 本地投递工作台</h1>
<div align="center">

[![License](https://img.shields.io/badge/📑license-PolyForm--NC-34D058?labelColor=22863A&style=flat)](LICENSE)
[![Upstream](https://img.shields.io/badge/🌱fork_from-loks666%2Fget_jobs-0969DA?labelColor=24292F&style=flat)](https://github.com/loks666/get_jobs)

[![JDK](https://img.shields.io/badge/☕JDK-21-FF8C00?labelColor=C04000&style=flat)](https://adoptium.net/temurin/releases/?version=21)
[![Spring Boot](https://img.shields.io/badge/🍃Spring%20Boot-3.5-6DB33F?labelColor=2E7D32&style=flat)](https://spring.io/projects/spring-boot)
[![Gradle](https://img.shields.io/badge/🐘Gradle-9.7-26A69A?labelColor=00695C&style=flat)](https://gradle.org/)
[![Playwright](https://img.shields.io/badge/🎭Playwright-Java-E2574C?labelColor=A93226&style=flat)](https://playwright.dev/java/)
[![SQLite](https://img.shields.io/badge/🗃️SQLite-3-4FC3F7?labelColor=0277BD&style=flat)](https://www.sqlite.org/)
[![Next.js](https://img.shields.io/badge/⚡Next.js-16-B39DDB?labelColor=5E35B1&style=flat)](https://nextjs.org/)
[![React](https://img.shields.io/badge/⚛️React-19-61DAFB?labelColor=1E88E5&style=flat)](https://react.dev/)

</div>

面向同时找香港与内地职位的求职者。你可以用同一份技能介绍核对两地职位要求，在各平台查看岗位、投递进度和原站链接。InternBridge 在自己的电脑上运行。本项目基于 [loks666/get_jobs](https://github.com/loks666/get_jobs) 二次开发，沿用上游的 PolyForm Noncommercial 许可。

- **🌐 十一平台覆盖**：Boss直聘、实习僧、智联招聘、猎聘、51job、JobsDB（香港）、OfferToday（香港）、CTgoodjobs（香港）、eFinancialCareers（香港）、牛客网（内地校园）、应届生（内地校园）；每平台独立配置页 + 投递分析标签页，4 个新平台共享通用 Board 采集引擎。
- **🚀 平台级并发**：每个平台独立 Playwright 实例 + 持久化浏览器 profile + 独立执行线程，多平台同时投递互不阻塞；Cookie 任务前后自动注入与回写。
- **🧩 通用关键词过滤**：`标题必含 / 排除关键词` 双列表机制（`KeywordFilter` + `BoardSpec`），实习僧 / OfferToday / JobsDB 及 4 个新平台共用；规则作为配置数据存在各平台配置页，**改规则不改代码**。Boss 保持上游原版过滤逻辑。
- **🤖 AI 智能打招呼**：接入 OpenAI 兼容接口，按岗位 JD 自动生成打招呼语 / Cover Letter（香港站英文、内地校园中文招呼语），可按平台开关，失败回退固定模板。
- **📷 图片简历**：Boss直聘 发送打招呼语后自动追加图片简历，先发为敬。
- **🛡️ 多层过滤闸**：**全局黑名单**（公司/职位/招聘者，Boss + 实习僧 + OfferToday + JobsDB 共用，在「设置中心 → 全局规则」维护）、HR 活跃度、公司规模、工作形式限定、单关键词投递上限，层层把关。
- **💬 可选重复沟通**：向已沟通 Boss 二次跟进的消息池，随机抽取发送，默认关闭，网页端自由编辑。
- **📊 数据看板与日报**：跨平台汇总采集、投递、进度与回复，每天固定时段生成日报；各平台另有独立的投递分析标签页，SSE 实时推送状态。
- **📝 网申自动填充（`/applyform.html`）**：申请人资料库（敏感字段脱敏）+ 通用表单填充器 + 任务状态机；支持 JobsDB 外部 ATS 自动入队、163 邮箱 IMAP 岗位邀约监听、多步向导 / 开放题 AI 草稿 / 截图留证，验证码或登录页自动暂停待人工处理。
- **📧 微信群岗位 Excel → 邮件自动投递**：`wechat-bridge/bridge.py` 监控微信 FileStorage 目录解析岗位表，AI 判匹配并按邮件命名要求生成主题，附简历 PDF 通过 163 SMTP 自动发信（需配置 163 授权码，见下文）。
- **🪟 静默窗口可点开查看**：浏览器窗口最小化到任务栏而非移出屏幕，不主动弹窗占屏，点任务栏图标即可查看实时进度。
- **🔐 本地化数据**：SQLite 单文件存储，配置/登录态/投递记录全部本地；配置接口密码不回显（WRITE_ONLY）。

| 地区 | 从哪里开始 | 可完成的操作 |
| --- | --- | --- |
| 香港 | JobsDB、OfferToday、CTgoodjobs、eFinancialCareers | JobsDB 默认只采集，外部 ATS 网申自动入队；CTgoodjobs 搜索后会触发 Cloudflare 验证，等待通过后采集；eFinancialCareers 用 offscreen 有头避免 403，香港站统一使用繁体/英文简历。 |
| 内地校园 | 牛客网、应届生 | 牛客 `/jobs/intern/center`、应届生搜索页采集；未登录时详情 JD 可能被登录墙截断，需先 `POST /api/<p>/login` 登录。 |
| 内地 | 实习僧、Boss直聘 | 配置城市、关键词和简历，登录平台后运行任务。实习僧需在原站选择附件简历。另有智联、猎聘和 51job 的配置入口。 |

## 首次启动

### 运行下载版

安装 [Java 21](https://adoptium.net/temurin/releases/?version=21)，将 [Releases](https://github.com/GF-creator-code/internbridge/releases) 中 `v0.2.0` 或更新版本的 JAR 放进自己的数据目录。在该目录打开终端运行（按下载版本修改文件名）。

```sh
java -jar internbridge-0.2.0.jar
```

打开 [本机投递工作台](http://127.0.0.1:9527/)。JAR 含管理界面和数据库模板，首次启动自动建立 `db/getjobs.db`。登录招聘平台、采集和投递时还需安装 Google Chrome。公开文档站提供使用说明，工作台运行在本机。

`v0.1.0` 随附旧版工作台。如果 Releases 还没有新版 JAR，可以按下面的源码方式启动当前版本。

### 从源码启动

准备 Git、JDK 21、Node.js 22.13 或更高版本，以及 [pnpm](https://pnpm.io/installation) 或 Corepack。将 `JAVA_HOME` 指向 JDK 21 后，在 Windows PowerShell 运行。

```powershell
git clone https://github.com/GF-creator-code/internbridge.git
cd internbridge
.\gradlew.bat bootRun
```

macOS 和 Linux 在仓库根目录运行 `./gradlew bootRun`。源码首次启动需要联网获取构建依赖。详细安装、升级和排错步骤见 [快速上手](docs/guide/quick-start.md)。

可以先打开「投递数据看板」确认页面能读到本机数据。想先看岗位，可在 JobsDB 保持默认的只采集模式，保存搜索条件、登录后点击「开始采集」。想试简历匹配，在「设置中心 → 连接与通知」配置模型，再切到「简历与匹配」。

## 平台投递设置

每个平台配置页的「投递行为」区块：

| 配置 | 说明 |
|---|---|
| 标题必含关键词 | 实习僧 / OfferToday / JobsDB 及 4 个新平台（CTgoodjobs / eFinancialCareers / 牛客网 / 应届生）：岗位标题须包含其中之一才投递；**留空 = 不限制** |
| 排除关键词 | 标题或公司名命中即跳过（按自己的求职方向填写），与黑名单互补 |
| AI 开关 | 招呼语 / Cover Letter 按平台开关，关闭用固定模板 |
| 投递间隔 | 每两次投递的等待秒数 |
| 只采集不投递 | 仅搜索入库不投递（JobsDB），适合先观察岗位池 |

配置保存后**下次启动投递生效**。**全局黑名单**：在「设置中心 → 全局规则」维护，或 `/api/global/blacklist`（GET/POST/DELETE），类型支持公司/职位/招聘者；对 Boss / 实习僧 / OfferToday / JobsDB 同时生效。

### 各平台使用提示

| 平台 | 提示 |
|---|---|
| Boss直聘 | 扫码登录；单日打招呼上限约 150，跑满会拒绝新招呼；图片简历可在平台配置页上传 |
| 实习僧 | 需在页面登录一次；投递必须选**附件简历**（网页可上传） |
| 智联招聘 | 需在 App/网页设置默认投递简历，否则投递失败；有投递上限 |
| 猎聘 | 默认打招呼无上限、主动发消息有上限；需绑定微信扫码 |
| 51job | 岗位与投递限制较多，谨慎使用 |
| JobsDB / OfferToday | 香港站；关键词建议英文（internship 等）；Quick apply 为多步表单，外部 ATS 入 `/applyform.html` 队列 |
| CTgoodjobs | 香港站；搜索跳转 `/jobs/<slug>-jobs` 后需等 Cloudflare 验证（最长 45 秒），英文关键词 |
| eFinancialCareers | 香港站；金融岗位为主，用 offscreen 有头模式规避 403，香港简历 |
| 牛客网 | 内地校园；`/jobs/intern/center` 采集，登录弹窗自动关闭，卡片 `a[href*="/jobs/detail/"]` |
| 应届生 | 内地校园；搜索页采集，未登录时详情 JD 被登录墙截断，会与卡片摘要合并 |

### 网申自动填充与微信群 Excel 邮件投递

- 打开 `/applyform.html`：导入申请人资料 JSON（证件号、电话、地址等敏感字段在接口返回时脱敏）、查看网申任务队列、配置 163 邮箱监听与 SMTP 投递。
- **163 邮箱配置**：监听用 `imap.163.com:993` + IMAP `ID` 命令 + 授权码；投递用 `smtp.163.com:465` + `AUTH LOGIN` + 授权码，附简历 PDF 发信。授权码需在 163 邮箱网页端开启 IMAP/SMTP 后获取，填入配置后才会实际收发信。
- **微信群岗位 Excel**：`wechat-bridge/bridge.py` 仅依赖 `openpyxl`，支持 `--file <xlsx>` 单次导入、`--watch-dir <dir>` 监控目录、`--listen --group <群名>` 监听。按动态表头定位「投递邮箱 / 岗位 JD / 邮件命名要求」列，清洗粘连与多邮箱并按 `to_email + jd_fingerprint` 去重；AI 判匹配后按命名要求生成主题发信。详见 [wechat-bridge/README.md](wechat-bridge/README.md)。
- **静默窗口行为**：浏览器启动后由 `WindowController` 通过 CDP 最小化到任务栏，不会主动弹窗占据桌面；点击任务栏图标可查看实时进度，此时不会被重新最小化。

---

### 运行截图

> 截图为上游版本界面，本 fork 增加了实习僧 / JobsDB / OfferToday 等平台页，布局一致。

![运行日志.png](doc/imgs/%E8%BF%90%E8%A1%8C%E6%97%A5%E5%BF%97.png)
![环境变量配置.png](doc/imgs/%E7%8E%AF%E5%A2%83%E5%8F%98%E9%87%8F%E9%85%8D%E7%BD%AE.png)
![AI配置.png](doc/imgs/AI%E9%85%8D%E7%BD%AE.png)
![boss配置.png](doc/imgs/boss%E9%85%8D%E7%BD%AE.png)
![boss岗位分析.png](doc/imgs/boss%E5%B2%97%E4%BD%8D%E5%88%86%E6%9E%90.png)

## 从简历提取技能和匹配岗位

在「设置中心 → 连接与通知」填写模型地址、密钥和模型名称。切到「简历与匹配」，上传文字版 PDF、DOCX 或 UTF-8 TXT（10 MB 以内）。简历文字会发送到当前配置的模型。每项技能附简历原文，勾选需要的项目并点击「加入并保存所选技能」，或选「先加入草稿」编辑后保存。启用 AI 的 Boss直聘、JobsDB 和 OfferToday 会读取已保存的技能介绍。

在同一页面粘贴职位描述，点击「分析岗位匹配」，即可查看有原文依据的匹配项及暂缺依据的要求。可用未保存的介绍试算。图片型 PDF 请先做 OCR 或上传有文字的版本。

## 🏗️ 架构速览

```
front/            Next.js 静态导出（设置中心 + 平台页 + 投递数据看板，构建产物进 src/main/resources/dist）
src/main/java/com/getjobs/
├── application/  controller · service · entity · mapper（每平台同构：config + data 两表）
├── applyform/    网申自动填充：申请人资料库、通用表单填充器、任务状态机、163 IMAP 监听、邮件投递引擎
├── worker/       各平台投递 worker（boss/shixiseng/zhilian/liepin/51job/offertoday/jobsdb）
│   ├── board/    通用 Board 引擎（BoardSpec / BoardWorker / BoardService）：4 个新平台共享
│   └── utils/    KeywordFilter（通用过滤）、WindowController（窗口最小化）、PlaywrightUtil 等
└── worker/manager/
    ├── PlaywrightManager.java      共享浏览器：登录检测 / 扫码 / Cookie 生命周期
    └── PlatformTaskBrowser.java    任务浏览器：每平台独立实例 + 持久化 profile + 单线程，平台间并发
wechat-bridge/    微信群岗位 Excel 解析与桥接脚本（openpyxl + 标准库 urllib）
```

## 维护与发布

构建 JAR、验证首次安装以及更新发布附件的步骤见[维护与发布](docs/guide/maintenance.md)。

## 📑 更新日志（本 fork）

| 日期 | 内容 |
|---|---|
| 2026-12-24 | 新增 4 个平台（CTgoodjobs / eFinancialCareers / 牛客网 / 应届生，通用 Board 引擎）；上线网申自动填充（`/applyform.html` + 申请人资料库 + 通用 filler + JobsDB 外部 ATS 入队 + 163 IMAP 监听）；新增微信群岗位 Excel 邮件自动投递引擎与 `wechat-bridge`；窗口改为最小化到任务栏可点开查看；修复 Git 浅克隆 pack 与空表列探测迁移 |
| 2026-11-26 | 统一设置中心与投递看板：4 个设置页合并为 `/settings` 四个分区，新增首页引导、任务进度面板、每日日报与有回复岗位看板；品牌统一为 InternBridge |
| 2026-11-26 | 修复 51job / 猎聘投递任务未注入页面导致 0 投递的问题；猎聘单关键词失败容错与分页等待放宽 |
| 2026-11-26 | 移除法律 / 猎头 / 腾讯 / 字节方向的硬编码筛选（个人定制需求），公司/岗位屏蔽统一走配置化的全局黑名单与排除关键词 |
| 2026-11-14 | 新增简历原文提取与岗位匹配，优化手机导航、香港及内地岗位筛选和首次启动 |
| 2026-11-14 | 黑名单升级为全局规则：`/api/global/blacklist` + 设置中心「全局规则」，新增平台接入；种子补 JobsDB 只采集模式 |
| 2026-11-14 | 与上游原版全面对齐：fork 仅保留新增平台及适配规则，旧平台代码还原上游 |
| 2026-11-14 | 全面代码审计：修复实习僧分析页/cookie 平台参数两处 P0、配置接口密码脱敏、任务浏览器生命周期与容错 |
| 2026-11-14 | 岗位过滤通用化：include/exclude 关键词双列表替代全部硬编码规则，六平台统一接入 + 种子迁移 |
| 2026-11-13 | 新增 OfferToday/JobsDB 香港平台；平台级并发（PlatformTaskBrowser）；实习僧技术岗过滤与只采集模式 |
| 2026-11-10 | 新增实习僧平台、智联新站适配 |
| 上游 | [loks666/get_jobs](https://github.com/loks666/get_jobs) 的完整更新日志见原仓库 |

## 📑 开源协议

本项目继承上游 [PolyForm Noncommercial License 1.0.0](LICENSE)：允许个人学习与求职等**非商业**使用，禁止任何形式的商业使用；上游版权与商业授权归原作者（[联系原作者](https://github.com/loks666/get_jobs)）。

## ⚠️ 使用须知

- 请遵守各招聘平台的使用条款，控制投递频率（本项目内置投递间隔与单关键词上限），仅供学习交流
- 配置、登录状态和岗位记录保存在本机数据库。使用 AI 解析或匹配时，会将相应的简历文字、技能介绍和职位描述发送给配置的服务商。
- 各平台页面结构会随时间变化，选择器失效属正常现象，可按平台自行修正 Locators
- 本项目不支持服务器部署（招聘网站会对数据中心 IP 拒绝返回数据）
