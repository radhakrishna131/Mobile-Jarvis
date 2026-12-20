# Mobile Jarvis

An experimental Android voice and vision phone-control agent that brings your own free API keys (Google Gemini, OpenRouter, NVIDIA, Groq, OpenAI, or any OpenAI-compatible endpoint) — no login setup required.

**[Download Latest APK (`v0.5.7`)](releases/jarvis-v0.5.7.apk)** · **[SHA-256 Checksum](releases/jarvis-v0.5.7.apk.sha256)**

[![GitHub](https://img.shields.io/badge/GitHub-Mobile--Jarvis-596FAD?logo=github&logoColor=white)](https://github.com/radhakrishna131/Mobile-Jarvis)

Install `releases/jarvis-v0.5.7.apk` on an ARM64 phone running Android 13 or later.

## Key Features

- **Bring Your Own API Key (No Login)**: Works with Google Gemini (`gemini-3.5-flash-lite`, `gemini-3.6-flash`, `gemini-3.8-flash`, `gemini-4-hydrogen`, `gemini-4-neon`, `gemini-3.8-live`), OpenRouter, NVIDIA, Groq, OpenAI, and custom endpoints.
- **Hands-Free Wake Word**: Say **"Jarvis"** to start a session or restart a new task anytime. Uses a single steady 16 kHz `AudioRecord` + VAD pipeline.
- **Multilingual & Hinglish Support**: Auto-detect multilingual voice commands plus Hinglish (`hi-Latn`), Telugu, Hindi, Tamil, Kannada, Malayalam, Spanish, French, German, Arabic, Japanese, Korean, and Chinese.
- **Instant Zero-LLM Fast Path**: Local regex + phrasebook commands for scrolling, navigation, tapping, typing, and direct app/URL launching.
- **Real-Time Modes**: Supports **Act**, **Guide** (on-screen ink highlights without tapping), and **Dry-Run** modes, plus Gemini Live WebSocket and OpenAI Realtime WebSocket support.
- **Safety Gate & Verification**: Multi-language risky-action confirmation pill (Send / Delete / Pay / passwords), harmless-label whitelist, snap-to-control targeting, post-action outcome verification, PII/secret scrubbing, and duplicate-action blocking.
- **Floating Orb Over Apps**: Draggable `SYSTEM_ALERT_WINDOW` orb to start or stop tasks from anywhere.
- **Configurable API Timeout & Circuit Breaker**: Avoids stuck requests and repeated no-progress loops.
- **OLED Theme**: Dark `#000000` canvas anchored by `#596FAD` slate-indigo gradients (`#B9C6E8` → `#7D92C9` → `#596FAD` → `#3D4E7D` → `#263254`).

## How to Use

1. Open the foil pouch on first launch.
2. Tap **Enable app access**, then turn on **Jarvis Controls** in Android's Accessibility settings.
3. Tap the top-left provider pill to choose your AI provider, paste your API key, and select a model.
4. Tap **Start** (or enable **Say "Jarvis"**) to run voice or typed tasks.

## Build from Source

Use JDK 17+, Android SDK 37, and Build Tools 36/37.

```sh
./gradlew testDebugUnitTest compileDebugAndroidTestKotlin assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

---

An experiment by Radha Krishna · [MIT License](LICENSE). Third-party license notices are preserved under `LICENSE` and `app/src/main/assets/licenses/`. Not affiliated with OpenAI.
