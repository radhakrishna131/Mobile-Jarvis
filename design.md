# Mobile Jarvis Design System (`design.md`)

Derived directly from the Android application styles, resources, custom views, OpenGL shaders, and accessibility overlay components in Mobile Jarvis.

---

## 1. Design Philosophy

- **OLED-first minimalism**: Pure `#000000` canvas with high-contrast `#FFFFFF` / `#E6E6E6` foregrounds and subtle dark neutral surfaces (`#161618`–`#2C2C2E`).
- **Jarvis `#596FAD` signature**: Slate-indigo radial wash (`#B9C6E8` → `#7D92C9` → `#596FAD` → `#3D4E7D` → `#263254`) anchored by Jarvis Primary (`#596FAD`).
- **Tactile & playful motion**: Spring-damped 3D mascot (`SkyView`), overshoot button presses, smooth cursor glides, and soft frosted dark pills.
- **Unobtrusive screen control**: Floating cursor and ink annotations pass touches through (`FLAG_NOT_TOUCHABLE`), while the compact top status pill sits in the safe top zone (`44dp` inset) as a single tap-to-stop control.

---

## 2. Color Tokens

### Core Surfaces & Neutrals
| Token / Usage | Value | Source |
| --- | --- | --- |
| App window background | `#000000` | `res/values/styles.xml` (`App`) |
| Primary ink (headings, labels) | `#FFE6E6E6` | `art/SetupViews.kt` (`ink`) |
| Muted ink (captions, status) | `#FFA1A1A6` | `art/SetupViews.kt` (`muted`) |
| Pure white (primary button text, cursor) | `#FFFFFFFF` | `art/SetupViews.kt`, `skydive/SkydiveAnnouncement.kt` |
| Task input fill | `#FF18181B` | `art/SetupViews.kt` (`taskInput`) |
| Task input hint | `#FF7D7D84` | `art/SetupViews.kt` (`taskInput`) |
| Chip / pill surface (inactive) | `#FF161618` | `art/SetupViews.kt` (`wakeChip`) |
| Chip surface (configured provider) | `#FF1C1C1E` | `art/SetupViews.kt` (`providerChip`), `AiSettingsDialog.kt` (`cardBg`) |
| Secondary pill surface | `#FF262626` | `art/SetupViews.kt` (`pill`) |
| Dialog / Popup menu panel | `#FF222225` | `res/drawable/dialog_panel.xml`, `res/drawable/menu_panel.xml` |
| Dialog input field fill | `#FF2C2C2E` | `AiSettingsDialog.kt` (`fieldBg`) |
| Dialog input hint | `#FF6E6E73` | `AiSettingsDialog.kt` |
| Dialog button neutral | `#FF3A3A3C` | `AiSettingsDialog.kt` (`toggleKeyBtn`) |
| Floating bubble fill | `#F5111111` | `skydive/SkydiveBubble.kt` |
| End-of-session pill fill | `#FF101014` | `skydive/SkydiveOverlays.kt` |

### Borders, Hairlines & Translucent Overlays
| Usage | Value | Source |
| --- | --- | --- |
| Floating bubble border | `#26FFFFFF` (`15%` white, `1px`) | `skydive/SkydiveBubble.kt` |
| Chip / input subtle border | `#26FFFFFF` / `#22FFFFFF` (`1dp`) | `art/SetupViews.kt` |
| End pill border | `#55FFFFFF` (`33%` white) | `skydive/SkydiveOverlays.kt` |
| Overflow button circle fill | `#1AFFFFFF` (`10%` white) | `res/drawable/more_background.xml` |
| Overflow button ripple | `#33FFFFFF` (`20%` white) | `res/drawable/more_background.xml` |
| Bubble drop shadow | `#40000000` (`25%` black) | `skydive/SkydiveBubble.kt` |
| Cursor drop shadow | `#BD10142C` | `skydive/SkydivePointer.kt` |

### Brand Accents & Semantic Colors
| Token / Usage | Value | Source |
| --- | --- | --- |
| Primary accent (`jarvis_primary`) | `#596FAD` | `res/values/colors.xml` |
| Dialog accent | `#7D92C9` | `res/values/styles.xml` (`OptionsDialog`) |
| Tear dot / glow | `#FF596FAD` | `art/SetupTokens.java` (`COLOR_TEAR_DOT`) |
| Action / toggle accent | `#FF596FAD` | `AiSettingsDialog.kt`, `art/SetupViews.kt` |
| Active chip fill (wake word ON) | `#FF2A3658` | `art/SetupViews.kt` (`wakeChip`) |
| Unconfigured provider chip fill | `#FF2F3D66` | `art/SetupViews.kt` (`providerChip`) |
| Helper link accent | `#FF8EA2D4` | `AiSettingsDialog.kt`, `art/SetupViews.kt` |
| Connection test success | `#FF34D399` | `AiSettingsDialog.kt` |
| Connection test error | `#FFFF6B6B` | `AiSettingsDialog.kt` |
| Ink pen — Default | `#FF596FAD` | `skydive/SkydiveInk.kt` |
| Ink pen — Red | `#FFFF4451` | `skydive/SkydiveInk.kt` |
| Ink pen — Green | `#FF14BD79` | `skydive/SkydiveInk.kt` |
| Pointer pulse outer outline | `#FF161522` | `skydive/SkydivePointer.kt` |
| Primary radial wash gradient (`joy_wash`) | `#B9C6E8` (0.0) → `#7D92C9` (0.27) → `#596FAD` (0.55) → `#3D4E7D` (0.82) → `#263254` (1.0) | `res/color/joy_wash.xml` |
| Home widget button ring stroke | `#70B9C6E8` (`1.4dp`) | `res/drawable/widget_button.xml` |

---

## 3. Typography

- **Base Font Family**: System `sans` (`Typeface.DEFAULT`), with `sans-serif-medium` for floating overlay bubbles (`SkydiveBubble.typeface`) and end-of-session notice pills.
- **Font Padding & Line Breaking**:
  - `includeFontPadding = false` across headings, labels, pills, and overlay bubbles for tight vertical alignment.
  - `LineBreaker.BREAK_STRATEGY_BALANCED` on page headings and labels (`SetupViews.kt`).

| Role | Size | Weight | Letter Spacing | Line Spacing / Notes |
| --- | --- | --- | --- | --- |
| Page Title (`title`) | `24sp` | `500` (Medium) | `-0.008` | `isAccessibilityHeading = true` |
| Home Hero Button (`Start` / `Stop`) | `23sp` | `600` (SemiBold) | `-0.02` | Bottom-aligned inside `204dp` circle (`32dp` bottom pad) |
| Primary / Secondary Pill CTA | `17sp` | `600` (SemiBold) | `0` | `isAllCaps = false`, min height `60dp` |
| Overlay Bubble / Banner (`SkydiveBubble`) | `17sp` | `sans-serif-medium` | `0` | `19:17` line-height ratio (`lineGap = round(textSize * 19 / 17) - fontMetricsInt`), max `5` lines (banner) / `8` lines (ink caption) |
| Body / Status Label (`label`) | `15sp` | `500` (Medium) | `0` | `+2dp` extra line spacing, centered |
| Task Input (`EditText`) | `14.5sp` | `400` (Regular) | `0` | Single-line, `IME_ACTION_GO` |
| Footer Credit & End Pill | `14sp` | `500` / `sans-serif-medium` | `0` | Baseline-aligned to setup captions |
| Provider Chip | `13sp` | `600` (SemiBold) | `0` | Single-line, ellipsized end |
| Wake-Word Chip | `12.5sp` | `600` (SemiBold) | `0` | Single-line pill |
| Dialog Model Preset Chips | `12sp` | `400` (Regular) | `0` | Horizontal scroll row |

---

## 4. Layout, Spacing & Shape System

### Window & Page Geometry
- **System Bars**: Dark status bar and navigation bar (`windowLightStatusBar = false`, `windowLightNavigationBar = false`), black background (`#000000`).
- **Max Content Width**: `520dp` horizontally centered on wide screens/tablets via dynamic side padding in `MainActivity`.
- **Standard Page Padding**: `30dp` horizontal, `24dp` bottom (`4dp` top on `SetupView`).
- **Overlay Safe Top**: `44dp` below display cutout/status bar (`SkydiveInk.safeTop`) so ink never covers the top status area.

### Radii & Elevation
| Component | Corner Radius | Padding | Elevation / Shadow |
| --- | --- | --- | --- |
| Primary & Secondary Pills | `100dp` (full capsule) | `16dp` H × `12dp` V | None (`stateListAnimator = null`) |
| Provider & Wake Chips | `100dp` (full capsule) | `14dp` H × `7–8dp` V | `1dp` hairline stroke |
| Task Input Bar | `24dp` | `18dp` H × `12dp` V | `1dp` hairline stroke |
| Dialog Panel (`dialog_panel`) | `24dp` | `16dp` outer inset, `8dp` V | System dialog window |
| Popup Menu (`menu_panel`) | `18dp` | — | `0dp` (`InstantPopupMenu`, no open/close animation) |
| Dialog Input Fields (`fieldBg`) | `12dp` | `14dp` H × `12dp` V | None |
| Overlay Bubble (`SkydiveBubble`) | `height / 2` (1 line) or `min(24 * unit, height / 3)` (multi-line) | `12 * unit` H × `8 * unit` V | `8dp` radius, `4dp` Y-offset (`#40000000`) |
| End-of-Session Pill | `32dp` | `17dp` H × `8dp` V | `1px` border (`#55FFFFFF`) |
| Guide Video Card | `20dp` (`clipToOutline`) | — | None |

---

## 5. Component Specifications

1. **Welcome Unwrap Stage (`WelcomeView`)**
   - Full-bleed OpenGL 3D foil pouch (`SkyView.Scene.WELCOME`, `288dp` base diameter) with interactive tear dot (`20dp` visual dot, `56dp` hit target).
   - Progressive reveal: `"Hi, I'm Joy."` $\rightarrow$ description with pulsing blue glow (`#007AFF` breathing `38%` toward white over `1600ms`) $\rightarrow$ `"Next"` white pill button.
2. **Home Screen (`HomeView`)**
   - Top-left: `providerChip` (`36dp` min height) showing active `Provider · Model` or blue-highlighted `"Set free API key"`.
   - Top-right: `48×48dp` circular `•••` button (`more_background` oval `#1AFFFFFF` with `6dp` inset).
   - Center: `204×204dp` interactive 3D Joy scene (`SkyView.Scene.HOME`) overlaid with `"Start"` / `"Stop"` action button.
   - Below center: `status` label (`15sp` muted) or clickable `#67B3FF` `"Add Widget to Home"` prompt.
   - Above footer: centered `"Say \"Joy\" · Off/On"` pill (`wakeChip`) + full-width rounded `taskInput` (`46dp` min height).
   - Footer: `"Join our Discord"` link with external icon + `14sp` credit line.
3. **AI Brain Settings Modal (`AiSettingsDialog`)**
   - Dark card (`#1C1C1E`), `#2C2C2E` inputs, provider dropdown (`Google Gemini`, `OpenRouter`, `NVIDIA NIM`, `Groq`, `Custom`), API key field with Show/Hide toggle, horizontal scrollable model preset chips, Voice Language selector (`Auto (Multilingual)` + BCP-47 locales), Gemini raw audio & TTS toggles, and capsule `"Test connection"` CTA (`#408BFF`).
4. **Live Accessibility Overlays (`SkydiveOverlays`)**
   - **Pass-through Layer** (`FLAG_NOT_TOUCHABLE | FLAG_KEEP_SCREEN_ON`):
     - `SkydiveInk`: strokes (`1–64dp` scaled, white/black contrasting rim `1.5dp`) and floating caption bubbles (`15–32dp`).
     - `SkydivePointer`: `44dp` cursor with `(4dp, 4dp)` tip pivot, auto-flips at screen edges (`41dp` margin), `62dp` touch pulse ring.
   - **Touchable Top Status Pill** (`bannerHost`, `FLAG_NOT_FOCUSABLE`, `WRAP_CONTENT` centered below `topInset + 8dp`):
     - Shows `24dp` cursor icon + status text (`"Working · Tap to stop"`, `"Listening… · Tap to stop"`, or AI speech). Tapping immediately stops the active task and shows a `5s` end pill (`"Stopped"`).

---

## 6. Motion & Animation Timing

| Element | Curve / Physics | Duration / Period | Source |
| --- | --- | --- | --- |
| Primary pill press / release | Scale `1.0 → 0.97`, alpha `1.0 → 0.85` / `OvershootInterpolator` | `80ms` down / `200ms` up | `art/SetupViews.kt` |
| Home Start button press / release | Scale `1.0 → 0.94` / `OvershootInterpolator` | `80ms` down / `240ms` up | `art/SetupViews.kt` |
| Page transition (Welcome $\rightarrow$ Access) | `DecelerateInterpolator`, `translationX` | `300ms` | `MainActivity.kt` |
| Welcome glow pulse | Linear reverse infinite | `1600ms` | `art/SetupViews.kt` |
| Connecting `"..."` dot shimmer | Cosine phase per dot (`0.18` offset) | `1050ms` infinite | `skydive/SkydiveAnnouncement.kt` |
| Banner enter / fade-out | `translationY -8dp → 0` + alpha | `140ms` in / `160ms` out | `skydive/SkydiveAnnouncement.kt` |
| Pointer glide | `PathInterpolator(0.2f, 0f, 0.15f, 1f)` | `100ms` default | `skydive/SkydivePointer.kt` |
| Pointer tap press & pulse ring | Cursor squash `(0.82x, 0.74y)` + `OvershootInterpolator(2f)`; ring `0.25x → 1x` | `190ms` press / `310ms` ring | `skydive/SkydivePointer.kt` |
| Cursor idle rocking | Dual-sine wave (`-3.5 sin θ - 0.75 sin 2θ`) with smooth ease-out/in | `4800ms` period (`150ms` out / `480ms` in) | `skydive/CursorIdle.kt` |
| Greeting bubble hold | Persistent while connecting; auto-fade after | `3000ms` | `skydive/SkydivePointer.kt` |

---

## 7. Accessibility & Safety Conventions

- **Minimum Hit Targets**: `48dp` minimum height/size for icon buttons, links, and interactive labels; `60dp` for setup action pills.
- **Tapjacking Protection**: `filterTouchesWhenObscured = true` on all primary action buttons, chips, and overflow controls.
- **Live Regions**: `ACCESSIBILITY_LIVE_REGION_POLITE` on status labels, setup detail text, and end-of-session pills.
- **Decorative Isolation**: `IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS` on GL illustrations, pointer overlays, and guide videos.
- **Sensitive Input Protection**: Password/PIN fields are excluded from both accessibility editing (`SkydiveEditor.sensitive`) and UI tree summaries (`UiTreeSummary`).
