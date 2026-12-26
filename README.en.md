<p align="center">
  <img src="docs/images/icon.svg" width="112" alt="Simul Subtitle">
</p>

<h1 align="center">Simul Subtitle（同传字幕）</h1>

<p align="center">
  Real-time floating translated subtitles for Japanese and English videos &amp; livestreams on Android, macOS, and Windows.<br>
  100% on-device speech recognition · Bring Your Own LLM (BYOK) · Works on top of any app.
</p>

<p align="center">
  <a href="README.md">中文</a> ·
  <a href="../../releases">Releases</a> ·
  <a href="docs/README.md">Technical Docs (Chinese)</a>
</p>

---

## Screenshots

<table>
  <tr><th colspan="3">Android</th></tr>
  <tr>
    <td align="center" valign="top"><img src="docs/images/screens/home.png" width="240" alt="Android · Home"><br>Home</td>
    <td align="center" valign="top"><img src="docs/images/screens/caption.png" width="240" alt="Android · Settings · Subtitles"><br>Settings · Subtitles</td>
    <td align="center" valign="top"><img src="docs/images/screens/translate.png" width="240" alt="Android · Settings · Translation"><br>Settings · Translation</td>
  </tr>
  <tr><th colspan="3">Desktop (macOS / Windows)</th></tr>
  <tr>
    <td align="center" valign="top"><img src="docs/images/screens/desktop/home.png" width="260" alt="Desktop · Home"><br>Home</td>
    <td align="center" valign="top"><img src="docs/images/screens/desktop/caption.png" width="260" alt="Desktop · Settings · Subtitles"><br>Settings · Subtitles</td>
    <td align="center" valign="top"><img src="docs/images/screens/desktop/translate.png" width="260" alt="Desktop · Settings · Translation"><br>Settings · Translation</td>
  </tr>
</table>

## Key Features

- **Works across your apps**: Watch Bilibili, YouTube, Twitch, browser streams, or local players. On Android, the app captures only the audio of the app you pick, via Shizuku/Sui or root (no screen-recording consent, no microphone); on macOS and Windows, it captures system audio output directly without using a microphone.
- **Live drafts &amp; final subtitles**: Draft captions appear while someone is speaking and settle into a polished translation as soon as the sentence ends—or switch to final-only mode to save battery and tokens.
- **100% on-device speech recognition**: Ships with bundled ReazonSpeech and Silero VAD models (~78 MB). Nothing extra to download, and **your audio never leaves your device**.
- **Bring Your Own LLM (BYOK)**: Connect any OpenAI-compatible API endpoint (DeepSeek, Qwen, OpenRouter, etc.) with your own base URL, model ID, and API key. On first use, the app automatically probes and disables reasoning/thinking mode for low-latency streaming.
- **Translate into any language**: Built-in presets for Chinese, English, Japanese, and Korean, or choose **Custom…** (自己填…) to type any target language or dialect (e.g., Traditional Chinese, Cantonese, French, Spanish).
- **Scene context &amp; glossaries**: Includes a built-in *Bilibili VTuber Livestream* preset and lets you create custom scenes with background notes and a term glossary—or have your LLM generate domain terms automatically from your description.

## Get Started in Three Steps

> Note: The app's UI is currently in Chinese. Button labels below include both English meanings and their exact Chinese text.

1. **Configure your LLM API**: On first launch, tap **Configure** (去填写) on the home screen—or go to **Settings → Translation** (设置 → 翻译). Enter your OpenAI-compatible base URL, model ID, and API key, then tap **Test Connection** (测试连接).
2. **Grant permissions**:
   - **Android**: Allow displaying over other apps, and provide Shizuku (started over wireless debugging), Sui (if rooted), or root; then allow "listen to the selected app's audio" (① 听选中 App 的声音) on the home screen when prompted.
   - **macOS**: Allow **System Audio Recording** the first time you start subtitles.
   - **Windows**: No special permissions required.
3. **Start subtitles**: Select the spoken language (Japanese / English) on the home screen and tap **Start Captions** (开始字幕). On Android, pick the app to listen to in the pop-up (apps currently playing are listed first); only that app's audio is captured. On desktop, it listens to all system playback immediately. Switch back to your video to watch with live subtitles.

### Subtitle Overlay Controls

Controls work the same way via touch on Android or mouse click on desktop:

| Action | Effect |
|---|---|
| **Drag** | Move the floating subtitle window anywhere (including external displays on desktop) |
| **Tap / Click** | Show or hide the toolbar: font size, background opacity, live draft vs. final-only mode, original text &amp; latency stats toggle, lock, and stop |
| **Drag corner arrows** | Resize the subtitle box width and height while the toolbar is visible |
| **Lock** | Fix position and size to prevent accidental touches; tapping while locked only reveals an unlock button in the bottom-right corner |

Until you set a height, the box fits its text: in the lower half of the screen its bottom edge stays put and it grows upward, so the last line you are reading is never pushed away; in the upper half its top edge stays put and it grows downward. Whenever the lines have to move up (a new line pushes them, or an old sentence leaves), they slide smoothly instead of jumping.

## Installation

Download the latest package for your platform from the [Releases](../../releases) page.

### Android

- **Requirements**: Android 10 (API 29) or later, `arm64-v8a`.
- **Install**: Download the `.apk` from [Releases](../../releases) and open it on your phone (allow *Install unknown apps* when prompted).
- **In-app updates**: Since v0.4, the app checks for updates on launch and can download and install new releases directly. You can also check manually or disable auto-checks under **Settings → About** (设置 → 关于).
- **Hearing an app's audio**: requires **Shizuku / Sui** or **root** (the privilege to loop back a single app's audio is granted by Android only to shell and root). On rooted phones install Sui (a Magisk module) or start Shizuku as root; otherwise install Shizuku and start it over wireless debugging. The app no longer asks for screen-recording / playback-capture consent and does not use the microphone.

### macOS

- **Requirements**: Apple Silicon (M1 or later), macOS 14.2 or later.
- **Install**: Download `SimulSub-<version>-mac-arm64.dmg` from [Releases](../../releases), open it, and drag **同传字幕** into **Applications**.
- **First launch (unnotarized app)**: Because the DMG is not notarized by Apple, macOS will warn that the developer cannot be verified on first launch. **Right-click 同传字幕 in Applications and choose Open**, or click **Open Anyway** in *System Settings → Privacy &amp; Security*.
- **System audio permission**: On the first subtitle session, grant permission in the macOS prompt (*System Settings → Privacy &amp; Security → Screen &amp; System Audio Recording*).
- **Background &amp; data**:
  - Closing the main window keeps subtitles running; use the menu bar icon to start, stop, or reopen the window.
  - Preferences and optional session logs are stored in `~/Library/Application Support/SimulSub/`, and API keys are stored in the macOS Keychain.

### Windows

- **Requirements**: Windows 10 / 11, 64-bit (`x64`).
- **Run**: Download `SimulSub-<version>-windows-x64.zip` from [Releases](../../releases), extract the folder anywhere, and run `SimulSub.exe` (portable, no installer needed).
- **First launch (unsigned binary)**: If Windows SmartScreen displays *"Windows protected your PC"*, click **More info** → **Run anyway**.
- **Background &amp; data**:
  - Captures audio from the default playback device via WASAPI loopback and automatically follows device switches (e.g., plugging in headphones).
  - Closing the main window keeps subtitles running in the system tray; right-click the tray icon and choose **Quit** (退出) to exit completely.
  - Network requests follow the system proxy and fall back to direct connections when a proxy cannot reach the target host.
  - Preferences and optional logs live in `%APPDATA%\SimulSub\`. API keys are encrypted with Windows DPAPI (bound to your Windows user account) in `keys.json`.

## FAQ

**Q: Why don't subtitles appear for certain apps on Android?**
First check that the app picked in the list is the one actually playing audio (apps marked "正在播放" / playing come first) and that it has not been killed or muted. If the app is selected but no audio arrives, it may simply not be playing or its audio may use a path that is not captured. Desktop builds capture system output directly and do not have this limitation.

**Q: Which spoken languages are supported?**
**Japanese**, **English**, **Chinese**, and **Korean**. Selecting the matching source language on the home screen picks the default speech model (SenseVoice for Japanese, Whisper for English, Paraformer for Chinese, Zipformer for Korean; "unsure" uses one model that hears Japanese and English) and also tailors the translation prompt. Stray characters of the other script that a model still writes are filtered out — see [the ASR notes](docs/asr.md). Other models tested here — a Japanese-only ReazonSpeech, Whisper small and tiny.en — can be downloaded and chosen under Settings › Subtitles › Speech recognition model. Five models are bundled, so the installer is about 700 MB; downloaded ones add nothing to it.

**Q: Is my audio ever uploaded to the cloud?**
**No.** Speech-to-text runs locally on your phone or computer. Only the recognized text transcript is sent to the LLM API endpoint you configured. See [docs/privacy.md](docs/privacy.md) for details.

**Q: Which LLM model should I choose for translation?**
Pick a fast model whose reasoning/thinking mode can be disabled—otherwise thinking tokens add several seconds of delay to every sentence. The first time you connect a model, the app automatically tests and remembers the parameter needed to disable thinking.

## Acknowledgements

Simul Subtitle builds on these open-source projects:

- **[ReazonSpeech](https://github.com/reazon-research/ReazonSpeech)**: Japanese and English speech recognition ([reazonspeech-k2-v2-ja-en](https://huggingface.co/csukuangfj/reazonspeech-k2-v2-ja-en) exported for sherpa-onnx).
- **[sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)**: On-device speech recognition and voice activity detection runtime ([Silero VAD](https://github.com/snakers4/silero-vad)).

The optional **Smart Sentence Segmentation** and **Translation Verification** features use **[TypeSafe Jev](https://typesafe.ai)**—a closed-source commercial cloud service for structured decisions (disabled by default; billed at ~$0.04 per hour of speech when using a paid endpoint; see [docs/jev.md](docs/jev.md)).

---

License: [MIT](LICENSE). Bundled models and third-party libraries remain under their respective licenses.
