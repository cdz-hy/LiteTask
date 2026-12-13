# LiteTask

<div align="center">

一款轻量化的 Android 智能任务管理应用，融合多源语音识别与 AI Agent 工具调度，将自然语言一步转化为可执行日程。

[中文](README.md) | [English](README.en.md)

[![Release](https://img.shields.io/github/v/release/cdz-hy/LiteTask)](https://github.com/cdz-hy/LiteTask/releases)
[![License](https://img.shields.io/github/license/cdz-hy/LiteTask)](LICENSE)
[![Android](https://img.shields.io/badge/Android-26%2B-brightgreen)](https://developer.android.com)

</div>

## 应用截图

### 多维视图总览

<div align="center">

| 列表视图 | 甘特图视图 | 截止日视图 |
| :---: | :---: | :---: |
| <img src="images/home-timeline.png" width="205"> | <img src="images/home-gantt.png" width="205"> | <img src="images/home-deadline.png" width="205"> |

</div>

### AI 语音录入与 Agent 全流程

<div align="center">

| ① 语音聆听 (MiMo ASR) | ② 识别结果校对 | ③ Agent 并行思考 | ④ 任务与组件确认 |
| :---: | :---: | :---: | :---: |
| <img src="images/voice-listening.png" width="160"> | <img src="images/voice-transcript.png" width="160"> | <img src="images/ai-agent-thinking.png" width="160"> | <img src="images/ai-confirm-sheet.png" width="160"> |

</div>

### 规划建议、专注计时与数据洞察

<div align="center">

| 每日日程规划建议 | 专注计时（番茄钟 / 正计时） | 数据统计与个人画像 |
| :---: | :---: | :---: |
| <img src="images/daily-advice.jpg" width="205"> | <img src="images/focus-timer.jpg" width="205"> | <img src="images/user-analytics.jpg" width="205"> |

</div>

### 任务详情与扩展组件（长截图）

<div align="center">
<table>
  <tr>
    <td align="center" width="250">
      <img src="images/task-detail.png" width="215">
    </td>
    <td align="left" valign="middle">
      <strong>一站式任务详情抽屉</strong>
      <ul>
        <li><b>时间与专注</b>：起止时间与剩余时长一目了然，一键启动番茄钟 / 正计时并累计任务专注时长。</li>
        <li><b>智能提醒</b>：自动匹配路程缓冲与语义提前量，支持自定义多条闹钟。</li>
        <li><b>高德路线 & 天气</b>：静态地图缩略图、出行方式、预估耗时距离与目的天气预报，点击直达导航。</li>
        <li><b>书签 & 凭证卡</b>：网页书签一键打开，会议号、取件码、票务凭证支持一键复制。</li>
        <li><b>子任务清单</b>：支持完成进度条统计、AI 一键拆解及长按手柄拖拽排序。</li>
      </ul>
    </td>
  </tr>
</table>
</div>

## 核心特性

### AI 智能录入与 Agent 模式
- **语音 / 文本 / 多图录入**：支持长语音、自然文本及最多 5 张图片多模态输入，批量解析为结构化任务。
- **Agent 并行工具调度**：可检索修改历史任务（延期、改期）、解析地名坐标、搜索周边 POI、基于常去地锚点测算真实路程 ETA，并提供多候选地点切换。
- **可控自动拆解与配提醒**：可在设置中独立开关「自动拆解子任务」与「自动配置提醒」，结合语义与路程耗时生成出发缓冲提醒，确认页支持随时增删微调。
- **多模型适配与稳定保障**：内置 DeepSeek、小米 MIMO 及通用 OpenAI 兼容接口（可自定义模型），按场景分级扩展输出预算并支持限长自动降级重试与截断提示。

### 多源语音识别与离线转写
- 集成 **小米 MiMo-V2.5-ASR**（VAD 整句覆盖预览、异常标点清洗与停录终稿补全）、**讯飞实时语音转写** 与 **Android 原生 STT**。
- 支持任务内录制**语音备忘录**并执行本地音频解码离线转写（超长录音按静音谷底自动切分）。

### AI 子任务拆解与拖拽管理
- 针对复杂目标一键拆解为可执行步骤，支持补充提示词与图片辅助分析。
- 支持编辑、增量追加或重生成，并提供长按手柄拖拽排序与实时进度条反馈。

### 每日日程规划与专注计时
- **每日日程建议**：Agent 自主调度 14 类上下文工具（画像、逾期积压、系统日历冲突、空闲时段、精力节律、路线与天气等），生成短期执行与长期节奏建议卡片，支持一键启动专注、AI 拆解或应用建议时段。
- **专注计时器**：提供番茄钟与正计时双模式，关联具体任务累计专注时长并形成每日与近 7 日统计。

### 用户数据看板与个人画像
- **数据概览**：展示任务总数、完成率、按时率、专注时长与任务专注排行。
- **个人画像与每周自动刷新**：结合近 30 天时间节律、专注峰值与组件习惯推断用户特征与 AI 建议语气，支持每周后台静默自动更新与前后评分对比报告。
- **空间锚点**：自动沉淀并管理「家 / 公司 / 学校 / 常去」地点，作为路线规划与周边搜索默认起点。

### 多维可视化与定制偏好
- **列表视图**：左侧分类色条与组件胶囊预览；设置中支持隐藏顶部搜索栏，以及切换「合并排列已过期与未过期未完成任务」。
- **甘特图视图**：支持日 / 3 日 / 7 日 / 1 月视图与全屏模式，针对短时窄条提供最小可视宽度保护与外部标签自动避让排版。
- **截止日视图**：按逾期与紧急程度分级呈现，支持逾期项折叠收起。
- **中英双语适配**：默认首选系统语言（中文环境显示简体中文，其余语种自动使用英文），并在设置中支持手动切换。

### 扩展组件、强提醒与生态集成
- **六大扩展组件**：高德路线与天气、网页书签、会议/取件/核销凭证、本地托管文件附件（支持应用内预览与重连）、语音备忘录、周期重复规则。
- **强提醒与通知快捷操作**：锁屏全屏强提醒弹窗，通知栏直达导航、打开链接与复制取件码。
- **桌面小组件 & 系统分享**：提供列表 / 甘特 / 截止日三种桌面小组件；支持接收系统外部分享的文本、图片与文件快速建任务或关联已有任务。
- **日历互通 & ZIP 全量备份**：支持系统日历双向同步及 `.ics` 导入导出；新版 `.zip` 全量备份可将数据库、托管附件与语音文件一并打包并在跨设备恢复时自动重映射路径，兼容 `.json` 导入与指纹去重。
- **设置与密钥快捷备份**：支持将 API Key（AI / 语音 / 高德）与偏好设置导出或口令加密（AES-256-GCM）导入恢复，可按需保留本机现有密钥。

## 下载安装

前往 [Releases](https://github.com/cdz-hy/LiteTask/releases) 页面下载最新版本 APK。

**系统要求**：Android 8.0 (API 26) 及以上

## 技术实现

### 架构与技术栈
- **UI 层**：Jetpack Compose (Material Design 3) + Navigation Compose
- **数据层**：Room Database (v10) + Repository 模式 + EncryptedSharedPreferences
- **依赖注入 & 异步**：Hilt + Kotlin Coroutines & Flow
- **网络与地图**：Retrofit + OkHttp + Gson + 高德地图 Web 服务 API + Coil

### AI 与 Agent 调用结构

```mermaid
sequenceDiagram
    participant UI as UI 层
    participant Repo as AIRepository
    participant Provider as AIProvider
    participant Agent as AIAgentAssistant
    participant Data as 本地库 / 高德 API

    UI->>Repo: 语音 / 文本 / 图片输入
    Repo->>Provider: 携带配置与工具声明请求 LLM

    loop Agent 并行工具循环
        Provider-->>Repo: 返回 tool_calls
        Repo->>Agent: 并发调度工具执行
        Agent->>Data: 检索历史任务 / 编码地点 / 测算路线
        Data-->>Agent: 结构化返回结果
        Agent-->>Repo: 回填 tool 消息
        Repo->>Provider: 继续推理或强制收敛
    end

    Provider-->>Repo: 输出结构化 JSON 任务数组
    Repo-->>UI: 解析组件、子任务与提醒并展示确认页
```

- **AI 提供方适配器**：[AIProviderFactory.kt](app/src/main/java/com/litetask/app/data/ai/AIProviderFactory.kt) 统一调度 `DeepSeekProvider`、`XiaoMiProvider` 与 `OpenAICompatibleProvider`。
- **任务分析工具集 (8 个)**：`get_recent_tasks`、`search_tasks`、`get_task_details`、`get_categories`、`get_user_location`、`search_nearby_location`、`geocode_location`、`calculate_route`。
- **日程建议工具集 (14 个)**：`get_user_profile`、`get_incomplete_tasks`、`get_overdue_tasks`、`get_task_details`、`find_free_time_slots`、`get_focus_and_energy_pattern`、`search_task_history`、`get_previous_schedule_advice`、`get_system_calendar_events`、`get_user_location`、`geocode_location`、`calculate_route`、`get_weather`、`search_nearby_location`。
- **说明**：AI 与地图能力需在应用「设置」中配置个人 API Key 后启用，密钥仅经 `EncryptedSharedPreferences` 加密保存于本地。

### 数据模型

```text
Task (任务主表)
├── id, title, description, start_time, deadline
├── is_done, is_pinned, is_expired, category_id
├── created_at, completed_at, expired_at
└── original_voice_text, total_focus_seconds

SubTask (子任务表)               Category (分类表)
├── task_id (FK)                  ├── id, name, color_hex
├── content, is_completed         └── icon_name, is_default
└── sort_order

Reminder (提醒表)                TaskComponent (扩展组件表)
├── task_id (FK)                  ├── task_id (FK), component_type
├── trigger_at, label             └── data_payload (JSON), created_at
└── is_fired

FocusSession (专注记录表)        DailyScheduleAdvice (每日建议表)
├── task_id (FK), mode            ├── created_at, short_term_json
├── planned_seconds               ├── long_term_json, is_read
├── actual_seconds, completed     └── generation_status
└── started_at, ended_at

AIHistory (AI 历史表)            UserProfileHistory / UserLocation
├── content, source_type          ├── identity, industry, travel_preference
├── parsed_count, is_success      ├── delay_index, plan_ability, stress_level
└── target_title, image_count     └── name, address, lat, lng, location_type
```

## 项目结构

```text
app/src/main/java/com/litetask/app/
├── data/
│   ├── ai/              # AI 提供商适配、Agent 助手、画像与建议引擎
│   ├── local/           # Room DAO、数据库迁移与安全偏好存储
│   ├── model/           # 数据实体与组件业务模型
│   ├── remote/          # 高德地理 / 路线 / 天气网络接口
│   ├── repository/      # 任务、AI、备份与位置仓库
│   └── speech/          # 小米 MiMo ASR、讯飞转写与 Android STT
├── di/                  # Hilt 依赖注入模块
├── reminder/            # 闹钟调度、强提醒广播与通知快捷操作
├── ui/
│   ├── about/           # 关于页面
│   ├── agent/           # 每日日程建议展示交互
│   ├── backup/          # ZIP/JSON 备份恢复与日历互通
│   ├── components/      # 首页三视图、专注计时、详情抽屉与组件卡片
│   ├── history/         # AI 解析历史页面
│   ├── home/            # 主页状态管理与列表组装逻辑
│   ├── permissions/     # 权限引导界面
│   ├── search/          # 全局多维搜索
│   ├── settings/        # AI / 语音 / 地图与界面偏好设置
│   ├── state/           # 共享界面状态
│   ├── theme/           # Material 3 动态主题与扩展配色
│   ├── userdata/        # 数据统计看板与个人画像页面
│   └── util/            # UI 辅助与颜色工具
├── util/                # 音频解码、ICS 日历、系统分享解析与备份归档助手
└── widget/              # 桌面小组件 (列表 / 甘特图 / 截止日)
```

## 构建项目

- **环境要求**：Android Studio Hedgehog+、Kotlin 1.9.22、JDK 17+、Android SDK 34（最低支持 API 26）

```bash
# 1. 克隆仓库
git clone https://github.com/cdz-hy/LiteTask.git

# 2. 编译 Debug 包与运行纯 JVM 单元测试
./gradlew testDebugUnitTest assembleDebug

# 3. 安装应用后在「设置」中按需配置 AI / 语音识别 / 高德地图 API Key
```

## 主要依赖

| 库 | 版本 | 用途 |
|---|---|---|
| Jetpack Compose BOM | 2024.02.00 | Material 3 声明式 UI |
| Room | 2.6.1 | 本地持久化与迁移 |
| Hilt | 2.50 | 依赖注入 |
| Retrofit / OkHttp | 2.9.0 / 4.12.0 | AI / 语音 / 地图网络请求 |
| Kotlin Coroutines & Serialization | 1.9 / 1.6.2 | 异步并发与序列化 |
| Security Crypto | 1.1.0-alpha06 | API Key 本地加密存储 |
| Coil / Reorderable | 2.6.0 / 0.9.6 | 图片加载与子任务拖拽排序 |

## 贡献与开源协议

欢迎提交 [Issues](https://github.com/cdz-hy/LiteTask/issues) 与 Pull Request。本项目基于 MIT 协议开源，详见 [LICENSE](LICENSE)。
