# LiteTask

<div align="center">

A lightweight Android task management app powered by multi-provider speech recognition and AI Agent tool orchestration to turn natural language into structured, actionable schedules.

[中文](README.md) | [English](README.en.md)

[![Release](https://img.shields.io/github/v/release/cdz-hy/LiteTask)](https://github.com/cdz-hy/LiteTask/releases)
[![License](https://img.shields.io/github/license/cdz-hy/LiteTask)](LICENSE)
[![Android](https://img.shields.io/badge/Android-26%2B-brightgreen)](https://developer.android.com)

</div>

## Screenshots

### Multi-Dimensional Views

<div align="center">

| Timeline View | Gantt Chart View | Deadline View |
| :---: | :---: | :---: |
| <img src="images/home-timeline.png" width="205"> | <img src="images/home-gantt.png" width="205"> | <img src="images/home-deadline.png" width="205"> |

</div>

### AI Voice Entry & Agent Workflow

<div align="center">

| ① Voice Listening (MiMo ASR) | ② Transcript Review | ③ Agent Tool Dispatch | ④ Tasks & Components Confirm |
| :---: | :---: | :---: | :---: |
| <img src="images/voice-listening.png" width="160"> | <img src="images/voice-transcript.png" width="160"> | <img src="images/ai-agent-thinking.png" width="160"> | <img src="images/ai-confirm-sheet.png" width="160"> |

</div>

### Daily Planning, Focus Timer & Analytics

<div align="center">

| Daily Schedule Advice | Focus Timer (Pomodoro / Stopwatch) | Analytics & User Profile |
| :---: | :---: | :---: |
| <img src="images/daily-advice.jpg" width="205"> | <img src="images/focus-timer.jpg" width="205"> | <img src="images/user-analytics.jpg" width="205"> |

</div>

### Task Details & Rich Components (Scroll View)

<div align="center">
<table>
  <tr>
    <td align="center" width="250">
      <img src="images/task-detail.png" width="215">
    </td>
    <td align="left" valign="middle">
      <strong>All-in-One Task Detail Sheet</strong>
      <ul>
        <li><b>Schedule & Focus</b>: Clear start/deadline timeline with one-tap Pomodoro or stopwatch timer tracking accumulated focus seconds.</li>
        <li><b>Smart Reminders</b>: Combines semantic lead times and travel buffer alerts with full custom alarm support.</li>
        <li><b>AMap Route & Weather</b>: Static map thumbnail, travel mode, ETA distance, and live weather forecast linking straight to navigation.</li>
        <li><b>Links & Access Passes</b>: Quick-open web bookmarks plus one-tap copy for meeting IDs, parcel pickup codes, and tickets.</li>
        <li><b>Actionable Subtasks</b>: Real-time completion progress bar, AI subtask breakdown, and drag-handle reordering.</li>
      </ul>
    </td>
  </tr>
</table>
</div>

## Key Features

### AI Intelligent Entry & Agent Mode
- **Voice, Text & Multimodal Input**: Create batch tasks from natural speech, text, or up to 5 reference images.
- **Parallel Agent Tool Dispatch**: Searches or reschedules existing tasks, geocodes landmarks, searches nearby POIs, calculates real travel ETAs using anchored locations, and offers multi-candidate destination switching.
- **Configurable Automation**: Toggle AI automatic subtask decomposition and automatic semantic/travel reminder setup independently in Settings, with full editable preview on the confirmation sheet.
- **Multi-Provider Support & Resilience**: Supports DeepSeek, Xiaomi MIMO, and custom OpenAI-compatible endpoints with scenario-tiered token budgets, automatic HTTP 400 ceiling downgrade retries, and length-truncation detection.

### Multi-Provider Speech Recognition & Offline Transcription
- Integrates **Xiaomi MiMo-V2.5-ASR** (RMS VAD whole-utterance preview, punctuation hallucination cleanup, and graceful stop finalization), **iFlytek RTASR**, and **Android native STT**.
- Supports in-task **voice notes** with local audio decoding and silence-boundary chunked offline transcription.

### AI Subtask Decomposition
- Breaks complex goals into concrete execution steps with optional refinement instructions and image context.
- Supports manual editing, appending/regenerating steps, and drag-and-drop reordering.

### Daily Schedule Advice & Focus Timer
- **Daily Schedule Advice**: Autonomously orchestrates 14 context tools (user profile, overdue backlog, system calendar conflicts, free slots, energy rhythm, routes, and weather) to deliver short-term action cards and long-term pacing insights with one-tap Focus/Decompose/Reschedule actions.
- **Focus Timer**: Built-in Pomodoro and stopwatch modes logged per task into session history.

### Analytics Dashboard & User Profile
- **Overview Dashboard**: Visualizes completion rate, on-time rate, 7-day/total focus duration, and top-focused tasks.
- **User Profile & Weekly Auto-Refresh**: Infers 30-day execution rhythm, peak focus windows, and behavioral traits; supports optional silent weekly background updates with before/after comparison reports.
- **Spatial Anchors**: Automatically builds Home / Work / School / Frequent place anchors for travel defaults.

### Multi-Dimensional Views & Customization
- **Timeline View**: Color-coded category strips, component chips, and next-step hints, with toggles to hide the top search bar or merge expired incomplete tasks cleanly in chronological order.
- **Gantt Chart View**: Day / 3-Day / 7-Day / Month zoom levels with full-screen mode, minimum bar width protection, and smart external label collision avoidance.
- **Deadline View**: Focuses on upcoming and overdue items grouped by urgency.
- **Bilingual Support (Chinese / English)**: Follows the system language by default (Simplified Chinese for Chinese locales, English for all other locales), with an instant switch in Settings.

### Rich Components, Reminders & Ecosystem
- **Six Extensible Components**: AMap route & weather, web bookmarks, access/meeting/pickup passes, managed local file attachments with in-app preview, voice notes, and recurrence rules.
- **Hard Reminders & Notification Actions**: Full-screen lock-screen reminder alerts and notification action shortcuts for navigation, links, and pass codes.
- **Widgets & System Integration**: Home screen Task List, Gantt, and Deadline widgets; system share-sheet import for text, images, and files; two-way system calendar sync plus `.ics` import/export.
- **Full Archive Backup & Restore**: `.zip` archives bundle database records, attachments, and voice notes with automatic cross-device path remapping, backward-compatible `.json` import, and fingerprint deduplication.
- **Settings & Key Quick Backup**: Export and restore API keys (AI, Speech, AMap) and preferences as plain or passphrase-encrypted backups (AES-256-GCM), with an option to preserve existing local keys.

## Download & Installation

Download the latest APK from the [Releases](https://github.com/cdz-hy/LiteTask/releases) page.

**System Requirements**: Android 8.0 (API 26) or higher.

## Technical Implementation

### Architecture & Tech Stack
- **UI Layer**: Jetpack Compose (Material Design 3) + Navigation Compose
- **Data Layer**: Room Database (v10) + Repository Pattern + EncryptedSharedPreferences
- **DI & Concurrency**: Hilt + Kotlin Coroutines & Flow
- **Networking & Maps**: Retrofit + OkHttp + Gson + AMap REST API + Coil

### AI & Agent Architecture

```mermaid
sequenceDiagram
    participant UI as UI Layer
    participant Repo as AIRepository
    participant Provider as AIProvider
    participant Agent as AIAgentAssistant
    participant Data as Local DB / AMap API

    UI->>Repo: Voice / Text / Image input
    Repo->>Provider: Call LLM with config & tool schemas

    loop Parallel Agent Loop
        Provider-->>Repo: Return tool_calls
        Repo->>Agent: Execute tool calls concurrently
        Agent->>Data: Query tasks / Geocode / Calculate route
        Data-->>Agent: Structured tool outputs
        Agent-->>Repo: Append tool messages
        Repo->>Provider: Continue reasoning or force finalize
    end

    Provider-->>Repo: Return structured JSON task array
    Repo-->>UI: Resolve components, subtasks & reminders
```

- **LLM Adapters**: [AIProviderFactory.kt](app/src/main/java/com/litetask/app/data/ai/AIProviderFactory.kt) dispatches across `DeepSeekProvider`, `XiaoMiProvider`, and `OpenAICompatibleProvider`.
- **Task Analysis Tools (8)**: `get_recent_tasks`, `search_tasks`, `get_task_details`, `get_categories`, `get_user_location`, `search_nearby_location`, `geocode_location`, `calculate_route`.
- **Schedule Advice Tools (14)**: `get_user_profile`, `get_incomplete_tasks`, `get_overdue_tasks`, `get_task_details`, `find_free_time_slots`, `get_focus_and_energy_pattern`, `search_task_history`, `get_previous_schedule_advice`, `get_system_calendar_events`, `get_user_location`, `geocode_location`, `calculate_route`, `get_weather`, `search_nearby_location`.
- **Note**: AI and map capabilities require configuring your own API keys in the in-app **Settings** screen; keys are stored locally using `EncryptedSharedPreferences`.

### Data Models

```text
Task (Primary Table)
├── id, title, description, start_time, deadline
├── is_done, is_pinned, is_expired, category_id
├── created_at, completed_at, expired_at
└── original_voice_text, total_focus_seconds

SubTask (Subtasks)               Category (Categories)
├── task_id (FK)                  ├── id, name, color_hex
├── content, is_completed         └── icon_name, is_default
└── sort_order

Reminder (Reminders)             TaskComponent (Components)
├── task_id (FK)                  ├── task_id (FK), component_type
├── trigger_at, label             └── data_payload (JSON), created_at
└── is_fired

FocusSession (Focus Logs)        DailyScheduleAdvice (Daily Advice)
├── task_id (FK), mode            ├── created_at, short_term_json
├── planned_seconds               ├── long_term_json, is_read
├── actual_seconds, completed     └── generation_status
└── started_at, ended_at

AIHistory (AI Logs)              UserProfileHistory / UserLocation
├── content, source_type          ├── identity, industry, travel_preference
├── parsed_count, is_success      ├── delay_index, plan_ability, stress_level
└── target_title, image_count     └── name, address, lat, lng, location_type
```

## Project Structure

```text
app/src/main/java/com/litetask/app/
├── data/
│   ├── ai/              # LLM adapters, Agent assistants, profile & advice engines
│   ├── local/           # Room DAOs, migrations & encrypted preferences
│   ├── model/           # Room entities & rich component models
│   ├── remote/          # AMap geocoding / route / weather APIs
│   ├── repository/      # Task, AI, backup & location repositories
│   └── speech/          # MiMo ASR, iFlytek RTASR & Android STT providers
├── di/                  # Hilt dependency injection modules
├── reminder/            # Alarm scheduling, full-screen alerts & quick actions
├── ui/
│   ├── about/           # About screen
│   ├── agent/           # Daily schedule advice UI
│   ├── backup/          # ZIP/JSON backup & calendar sync
│   ├── components/      # Views, focus timer, detail sheet & component cards
│   ├── history/         # AI history screen
│   ├── home/            # Home ViewModel & timeline helpers
│   ├── permissions/     # Permission onboarding
│   ├── search/          # Multi-filter task search
│   ├── settings/        # AI, speech, map & UI preferences
│   ├── state/           # Shared UI states
│   ├── theme/           # Material 3 theming
│   ├── userdata/        # Analytics dashboard & user profile
│   └── util/            # UI helpers
├── util/                # Audio decoder, ICS helper, share parser & ZIP archive helper
└── widget/              # Home screen widgets (List / Gantt / Deadline)
```

## Building the Project

- **Environment**: Android Studio Hedgehog+, Kotlin 1.9.22, JDK 17+, Android SDK 34 (minSdk 26)

```bash
# 1. Clone the repository
git clone https://github.com/cdz-hy/LiteTask.git

# 2. Run unit tests and build the Debug APK
./gradlew testDebugUnitTest assembleDebug

# 3. Configure AI / Speech / AMap API keys in Settings after installing
```

## Main Dependencies

| Library | Version | Purpose |
|---|---|---|
| Jetpack Compose BOM | 2024.02.00 | Material 3 Declarative UI |
| Room | 2.6.1 | Local Database & Migrations |
| Hilt | 2.50 | Dependency Injection |
| Retrofit / OkHttp | 2.9.0 / 4.12.0 | HTTP Networking |
| Kotlin Coroutines & Serialization | 1.9 / 1.6.2 | Concurrency & JSON |
| Security Crypto | 1.1.0-alpha06 | Encrypted API Key Storage |
| Coil / Reorderable | 2.6.0 / 0.9.6 | Image Loading & Drag Reorder |

## Contributing & License

Issues and Pull Requests are welcome at [Issues](https://github.com/cdz-hy/LiteTask/issues). Licensed under the MIT License — see [LICENSE](LICENSE) for details.
