# Kairos Stage 8 — Physical Device & Emulator Test Checklist

Use this checklist when validating Stage 8 (**Time Archaeologist**, **Privacy Sentinel**, and **KairosServiceRegistry**) on a real Android device or emulator. Do **not** mark any physical-device item as passed based on JVM/Robolectric tests alone.

---

## 1. Usage Access Grant & Revocation (`PACKAGE_USAGE_STATS`)
- [ ] Start with Usage Access **OFF** (`Settings → Special app access → Usage access → Kairos`).
- [ ] Open **Time Archaeologist**: confirm banner says **Optional Usage Access is disabled**, query status shows **Access denied**, and no third-party app usage is fabricated.
- [ ] Tap **Enable Usage Access** and confirm Android opens Usage Access settings (or reports a clear fallback screen message).
- [ ] Toggle Usage Access **ON** and press **Back** to return to Kairos.
- [ ] Confirm `ON_RESUME` automatically refreshes the screen without restarting Kairos and updates the tag to **USAGE ACCESS ON**.
- [ ] Return to Android Settings, revoke Usage Access **OFF**, press **Back**, and confirm Time Archaeologist reverts cleanly to **KAIROS DATA ONLY** / **Access denied**.

## 2. Actual App Usage History & Diagnostics
- [ ] Open 2–3 apps (e.g., Chrome, Settings, Calculator) for ~1–2 minutes each, then return to **Time Archaeologist**.
- [ ] Expand **UsageStats Diagnostics** and verify:
  - [ ] Access status = `Granted (PACKAGE_USAGE_STATS)`
  - [ ] Query status = `Records returned` (or `Empty history` on a brand-new profile with zero events)
  - [ ] Last successful query timestamp updates after each refresh
  - [ ] Event ordering reports `Chronological (verified)` or `Out-of-order (sorted before pairing)`
- [ ] Verify real app names, icons, session periods, daily totals, hourly chart, and search filter.
- [ ] Switch between **Today**, **Yesterday**, **Last 7 Days**, and a **Custom** date range; confirm records match each window.

## 3. Android Settings Hand-Offs
Test each button in **Privacy Sentinel → Permissions** and **Overview → User Controls**:
- [ ] **App Permissions** (`APP_DETAILS`)
- [ ] **Accessibility Settings** (`ACCESSIBILITY`)
- [ ] **Notification Access** (`NOTIFICATION_LISTENER`)
- [ ] **Usage Access** (`USAGE_ACCESS`)
- [ ] **Display Over Other Apps** (`OVERLAY`)
- [ ] **Battery Optimization** (`BATTERY_OPTIMIZATION`)
- [ ] **Alarms & Reminders** (`EXACT_ALARM`)
- [ ] **VPN Settings** (`VPN_SETTINGS`)
- [ ] **Android Privacy Dashboard** (`SYSTEM_PRIVACY`)
- [ ] Confirm none silently modify permissions, and any unavailable primary Intent falls back cleanly with an explanatory status banner.

## 4. Service Start & Stop (Centralized `KairosServiceRegistry`)
Open **Privacy Sentinel → Services → Open Full Service Diagnostics**:
- [ ] Confirm services not yet started in the current process show **Unknown** (never falsely Active from the manifest).
- [ ] Start and stop **AgentForegroundService** (voice toggle) → verify `CREATED` → `STARTED` → heartbeat → `STOPPED`, plus Kairos Microphone session transitions (`ACTIVE`/`PAUSED`/`IDLE`).
- [ ] Enable and disable **AgentAccessibilityService** → verify `STARTED` / `STOPPED`.
- [ ] Enable and disable **NotificationHub** → verify `STARTED` / `STOPPED`.
- [ ] Open and close **LiveAssistantOverlayService** → verify `STARTED` / `STOPPED` (or `PERMISSION_REQUIRED` if overlay is denied).
- [ ] Start and stop **StudyDnsFirewallService** → verify `STARTED` / `STOPPED` (or `PERMISSION_REQUIRED` if VPN consent is absent/revoked).
- [ ] Start and stop **CameraGuardForegroundService** → verify `STARTED` / `STOPPED` and Kairos Camera session transitions (`ACTIVE`/`RECORDING`/`IDLE`).
- [ ] Confirm **MemoryConsolidationJobService** displays `Unknown`/`Stopped`/`Started` truthfully based on actual `onStartJob` execution.

## 5. Service Restart After Process Termination
- [ ] With an active service (e.g., Accessibility or `AgentForegroundService`), swipe Kairos away from Recents or run `adb shell am force-stop com.kairos.creods`.
- [ ] Relaunch Kairos and inspect **Service Diagnostics**:
  - [ ] Confirm the fresh process resets in-memory registry entries honestly to `UNKNOWN` until callbacks fire again.
  - [ ] Verify Accessibility/Notification Listener rebind callbacks move their entries back to `STARTED` when Android rebinds them.

## 6. Device Reboot (`BootReceiver`)
- [ ] Enable at least one routine, task reminder, Night Shield schedule, or Study DNS Firewall policy.
- [ ] Reboot the device.
- [ ] Wait 60 seconds after unlock, open Kairos, and verify:
  - [ ] Routines, reminders, and Morning Wakeup reschedule properly.
  - [ ] **Service Diagnostics** reports real live states after reboot (no stale fake `Active` badges).

## 7. Battery Restriction Behavior
- [ ] Test under **Optimized** / **Restricted** battery settings and confirm heartbeats age accurately (or trigger `STALE` when a `STARTED` service exceeds its threshold).
- [ ] Switch Kairos to **Unrestricted** battery optimization and confirm **Privacy Sentinel → Permissions → Battery Optimization Exemption** updates on `ON_RESUME`.

## 8. Microphone & Camera Privacy Settings Hand-Off
- [ ] Confirm **Privacy Sentinel → Overview** separates:
  - [ ] **Kairos Microphone Session (Own App Only)** (`KAIROS_RUNTIME`)
  - [ ] **Kairos Camera Session (Own App Only)** (`KAIROS_RUNTIME`)
  - [ ] **Other Apps' Mic & Camera Access History** → explicitly labeled **`OS_RESTRICTED`** with **Open Privacy Dashboard** button.
- [ ] Tap **Open Privacy Dashboard** and verify Android Privacy Dashboard (or fallback `ACTION_PRIVACY_SETTINGS` / `ACTION_SETTINGS`) opens.
- [ ] Confirm **Location** remains truthfully marked **`NOT_DECLARED`**.

## 9. Returning to Kairos After Changing Permissions
- [ ] Toggle Microphone, Camera, Notifications, Usage Access, and Overlay in Android Settings one at a time.
- [ ] Press Back to return to Kairos each time and verify statuses refresh automatically via `ON_RESUME` without manual force-refresh.

## 10. HyperOS / Xiaomi-Specific Verification (NOT YET TESTED — Requires Physical HyperOS Device)
- [ ] **Restricted Settings (sideloaded APK)**: verify Android/HyperOS guidance lets users unlock Accessibility / Notification Access if initially greyed out (`App Info → ⋮ → Allow restricted settings`).
- [ ] **Autostart**: enable *Settings → Apps → Kairos → Autostart* and verify `BootReceiver` runs after reboot.
- [ ] **Battery Saver**: test *No restrictions* vs *Battery saver (recommended)* and monitor whether HyperOS kills `AgentForegroundService` or `StudyDnsFirewallService`.
- [ ] **Lock App in Recents**: lock Kairos card in Recents and verify foreground services stay alive across screen-off idle periods.
- [ ] **Special Permissions UI**: confirm `USAGE_ACCESS`, `OVERLAY`, `BATTERY_OPTIMIZATION`, and `SYSTEM_PRIVACY` intent fallbacks open valid HyperOS Security/Settings pages without crashing.
- [ ] **Status claim note**: HyperOS compatibility is **unverified** until executed on a physical HyperOS device.
