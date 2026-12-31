# Kairos — Next-Generation Personal Intelligence System (Master Roadmap)

Assistant identity: **ORIN** (configurable from Settings and reflected consistently across the app).

## Status Overview
- **Stages 1–8:** Completed
- **Next Stage:** **Stage 9** — Researcher, visual intelligence, knowledge graph and analytics (pending after CI build fix)

---

## Implementation Stages

| Stage | Scope | Status |
|---|---|---|
| Stage 1 | Architecture, shared state management and reliability | Completed |
| Stage 2 | Living Context Engine, persistent memory and conversation continuity | Completed |
| Stage 3 | Universal Action Registry and Android app control | Completed |
| Stage 4 | Mission Control and Intent-to-Reality Engine | Completed |
| Stage 5 | File assistant, notification intelligence and app-specific integrations | Completed |
| Stage 6 | Intelligent planner, study companion and interruption recovery | Completed |
| Stage 7 | Adaptive Attention Guardian, VPN and app-blocker integration | Completed |
| Stage 8 | Background missions, automation and self-healing execution (+ Time Archaeologist, Privacy Sentinel, Service State Registry & real-device verification) | Completed |
| Stage 9 | Researcher, visual intelligence, knowledge graph and analytics | **Next** |
| Stage 10 | Privacy Sentinel, personalisation and remaining advanced capabilities | Pending |
| Stage 11 | UI integration, performance optimisation and regression testing | Pending |

---

## Part 1 — The 18 Signature Intelligence Features

1. **Living Context Engine** — Persistent context across current/previous conversations, active missions, study sessions, unfinished tasks, relevant files/documents, user-approved app activity, previous actions/results, and pending operations. Resolve references like "continue", "that file", "the previous task", and "where did I stop?". Restore working context after app restarts.
2. **Intent-to-Reality Engine** — Outcome-based execution planning from natural-language goals, including dependencies, apps, permissions, execution, verification, cancellation, modification, recovery, and resumption.
3. **Digital Memory Palace** — Personal searchable knowledge system connecting documents, notes, conversations, files, study questions, tasks, decisions, and user-approved activity records. Local-first storage, encryption for sensitive data, retention controls, inspection/deletion, and source references.
4. **Self-Healing Automation** — Reinspect accessible UI on missing elements, identify alternatives, re-evaluate screen, retry only safe actions, ask user when uncertain, record validated recovery procedures, prevent repeated taps/loops/duplicate actions.
5. **Interruption Recovery System** — Preserve meaningful working state; show what user was doing, last completed step, unfinished step, relevant docs/questions, and smallest useful next action with one-action resumption.
6. **Parallel Life Simulator** — Compare hypothetical schedules, wake-up times, deadlines, revision strategies, and missed sessions. Show assumptions, estimates, uncertainties, and alternatives; never claim guarantees.
7. **Adaptive Attention Guardian** — Context-aware distraction protection integrated with VPN, app blocker, Focus Mode, Night Shield, and Morning Focus.
8. **Autonomous Personal Researcher** — Structured research using approved search/app integrations: planning, source discovery, comparison, summaries, knowledge-gap detection, question generation, research notes, document generation, exportable reports with citations distinguishing facts from assumptions.
9. **Visual Intelligence** — User-shared screenshots, images, and explicitly enabled screen observation via supported Android APIs and explicit permissions (never secret capture).
10. **Personal Learning Engine** — User-approved learned preferences and working patterns (explanation length, task breakdown, reminders, study suggestions, interruption frequency), inspectable/correctable/resettable/disableable.
11. **Ambient Command Centre** — Context-sensitive floating assistant adapting controls to active activity (study, media, files, missions, interruption recovery); avoid duplicate overlays/excessive interruptions.
12. **Universal Conversation Bridge** — Multilingual interaction (Malayalam, English, mixed Manglish), meaning-based understanding, translation, tone transformation, message drafting, and voice interaction.
13. **Personal Time Archaeologist** — Optional activity timeline from permitted Android activity data (app usage, focus sessions, interruptions, planned vs actual, daily/weekly trends), respecting usage-access restrictions and privacy.
14. **Background Mission System** — Persistent, resumable background operations (WorkManager, task queues, progress, cancellation, retries, notifications, crash recovery, network/battery awareness). Do not promise uninterrupted execution where Android does not guarantee it.
15. **Personal Privacy Sentinel** — Privacy dashboard for supported permissions, access info, app activity, and unusual changes; never silently revoke permissions or bypass Android security.
16. **Personal Decision Journal** — Record decisions, reasons, expectations, and reflections with natural-language search and retrospective comparisons.
17. **Mission Control System** — Unified mission model (objective, subtasks, priority, deadline, required apps, dependencies, permissions, progress, state, completion criteria) integrated with planner, reminders, files, app control, focus, and background ops.
18. **Unified Intelligence and State Architecture** — Shared state across conversation, universal action engine, mission control, study, VPN, app blocker, Night Shield, Morning Focus, Movie Protocol, notifications, gestures, floating assistant, and background tasks. Prevent conflicts and duplicate services.

## Part 2 — Everyday Features

19. **Intelligent Daily Planner** — Conversational task capture, deadline/importance ordering, realistic schedules, rescheduling, completion tracking, tomorrow's plan, morning briefing, calendar/reminders integration.
20. **Active Study Companion** — ADHD-friendly sessions, subject/chapter tracking, progressive hints, screenshot Q&A, mistake tracking, revision recommendations, weak topics, practice, analytics, context-aware encouragement.
21. **Personal Automation Engine** — Natural-language rules (headphones → study audio, study time → Focus Mode, night → tomorrow's plan, low battery → suggestions, distraction app during mission → reminder) with review/pause/edit/delete.
22. **Notification Intelligence** — With explicit notification access: summaries, important alerts, read aloud, convert to reminders, contextual filtering, emergency preservation (without claiming access to full private conversations Android doesn't expose).
23. **Universal File Assistant** — Natural-language search for PDFs/notes/images/downloads/videos, content search where available, summaries, question extraction, organisation, sharing, preferred-app opening via SAF & content providers.
24. **Personal Device Assistant** — Open/search apps, alarms/timers, supported settings/modes, downloaded files, sharing, websites, compatible media controls, supported device info.
25. **Intelligent Recovery and Task Resumption** — Connects planner, study companion, interruption recovery, and mission engine with practical alternatives and preserved progress.
26. **Personal Knowledge and Productivity Analytics** — Meaningful trends (study progress, chapter mastery, time distribution, completed missions, frequent interruptions, unfinished commitments, productivity patterns); no meaningless vanity scores.

## Part 3 — Universal Android App Control

27. **Android integration mechanisms:** Intents/deep links, AccessibilityService, NotificationListenerService, MediaSession/MediaController, UsageStatsManager, ShareSheet, ContentResolver, WorkManager, supported system settings/device APIs.
28. **Universal Action Registry:** `open_app`, `search_installed_apps`, `open_url`, `tap_element`, `type_text`, `scroll_screen`, `press_back`, `navigate_home`, `share_file`, `search_files`, `read_notifications`, `media_control`, `set_alarm`, `create_reminder`, `manage_focus`, `get_app_usage`, `inspect_accessible_screen`, `restore_previous_task`. Each requires input schema, permissions, risk classification, execution method, timeout, cancellation, duplicate prevention, verification, and structured result. Never execute arbitrary AI-generated code.
29. **App-specific integrations:** WhatsApp, VLC (with Movie Protocol), Telegram, Browser (with VPN restrictions), File Manager, Clock, Calendar, YouTube (with Focus Mode restrictions), extensible modular architecture.
30. **Natural-language multi-app workflows** with planning, supported execution, confirmation, and verification.
31. **Permissions and safety:** Clear prompts, never silently enable restricted permissions, never bypass auth/security, confirm before sending messages / deleting files / purchases / transfers / security settings changes, cancellable sensitive actions, understandable action history, never secret capture/recording, explain unsupported operations clearly.

## Part 4 — ORIN Personality
Calm, thoughtful, intelligent, natural, slightly warm, direct, reliable, context-aware. Configurable assistant name reflected consistently throughout the app. Avoid generic chatbot intros, repetitive motivation, and unnecessary explanations.

## Part 5 — Design and Experience
Consistent design language, original emblem/identity, high-quality typography, refined spacing/hierarchy, restrained animations, smooth transitions, context-sensitive floating assistant, Mission Control dashboard, real-time action status, clear permission/confirmation/empty/loading/success/failure states, responsive phone & tablet layouts. Preserve established visual direction and existing assets.

## Part 6 — Critical Preservation Requirements
Preserve all working features: JSON export, API configs, AI providers/models, downloaded model files, gesture recognition/models, granted permissions, VPN, app blocking, website filtering, floating assistant, voice assistant, settings, user data, and project configuration. Never replace working systems with placeholders or create duplicate services/permissions/state managers.

## Part 7 — Verification Discipline per Stage
After each stage: build the Android project, fix compilation errors, run available tests, check existing features for regressions, verify permissions/lifecycle behaviour, report implemented functionality and items requiring manual device testing.
