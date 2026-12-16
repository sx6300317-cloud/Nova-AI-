# Nova AI (Android app)

Nova is a chat + voice assistant. This repo turns `nova-ai.html` into an installable Android app (APK).

- **Groq** (llama-3.3-70b) is the base brain for text. **Gemini** (2.5 Flash) handles pictures and camera frames.
  If one fails, the other answers.
- Voice typing, live voice mode, "Hey Nova", camera, photo/file attach, timers, call/YouTube commands all work.
- The API keys are **not in the code, not in the web page, not in this repo**.

## Settings: APKs and Connectors
- **APKs**: Settings has a dashed empty box and a **＋** button. Tap either, pick `.apk` files, and they are kept inside Nova.
  Tap **Install** on one to open Android's installer (the first time, Android asks you to allow "Install unknown apps" for Nova).
- **Connectors**: Groq and Gemini are built in. **ChatGPT**, **Claude** and **OpenRouter** connect with your own API key
  (OpenAI and Anthropic do not allow other apps to sign in with a ChatGPT/Claude account). The key is stored encrypted with the
  Android Keystore and is never handed back to the web page. Pick which one answers first under **AI brain**.

## Any AI key, character image, voices
- **Smart keys**: paste a key in any Connectors box and Nova recognises the service from the key (`gsk_` Groq, `AIza`/`AQ.` Gemini,
  `sk-ant-` Claude, `sk-or-` OpenRouter, `sk-` ChatGPT) and connects it to the right one. Spaces, quotes, `Bearer ` and `NAME=` are removed.
- **Free AIs**: Cerebras, Mistral, GitHub Models, NVIDIA NIM, Hugging Face and OpenRouter (free models) connect with their own free keys. Address and model are editable if a provider renames them. Every connected AI is also used as a backup when another fails.
- **Gemini**: Google retires models often, so Nova tries the free ones in turn (and asks Google for its list) and remembers the one that works.
- **Any model**: Settings > AI brain > pick an AI, then "Show all models of this AI" lists every model your key can use. Type or tap one. Custom AI (up to 4) has one-tap presets for DeepSeek, Together, xAI Grok, Perplexity, Fireworks, SambaNova, Cohere, Moonshot, Qwen, Z.ai and Hyperbolic, or any other OpenAI-compatible address. A wrong model name shows the real list so you can pick the right one.
- **Character**: Settings > Character > Change image (cropped to a square, kept on the phone). Reset brings back the original face.
- **Voice**: Settings > Voice lists every voice installed on the phone (also Bengali) from its own text-to-speech engine, with Voice style, Speed, Pitch and Volume. The "tu-dut" listening beep is silenced. The waveform button starts hands-free live talk: speak, pause, Nova answers, then listens again.
  Speed, Pitch and Volume sliders fine-tune it. The speaker button under each reply reads it aloud. Language, voice and style are remembered.

## Get the APK (no Android Studio needed)

1. Create a GitHub repository (GitHub does not allow spaces, so use `Claude-AI-repository`) and upload all these files.
2. Repo **Settings → Secrets and variables → Actions → New repository secret**. Add two secrets:
   - `GROQ_API_KEY` = your Groq key
   - `GEMINI_API_KEY` = your Google AI Studio key
3. Open the **Actions** tab → **Build Nova AI APK** → **Run workflow**.
4. When it is green, open the run and download **Nova-AI-apk** (contains `Nova-AI-1.0.apk`).
5. Copy the APK to your phone and install it (allow "install unknown apps" once).

### Local build instead
Copy `secrets.properties.example` to `secrets.properties`, fill in both keys, then run `./gradlew assembleRelease`
(needs JDK 17 + Android SDK 34). `secrets.properties` is git-ignored.

## How the keys are kept out of sight
- Keys live only in GitHub Secrets (or your local, git-ignored `secrets.properties`).
- At build time they are scrambled into the app's native code. The web page calls `NovaNative.call(...)`
  and Java adds the key to the request. The page's JavaScript never receives it.
- The bridge only talks to `api.groq.com` and `generativelanguage.googleapis.com`.

**Honest limit:** any key shipped inside an app can in theory be dug out by a determined person with tools.
Scrambling stops casual looking, not an expert. For real protection put the keys on a small server (for example a
Cloudflare Worker) and have the app call that. Also set a usage limit on both keys, and **replace the keys you pasted
in chat** (create new ones in Groq Console / Google AI Studio and update the two GitHub secrets).

## Known limits
- "Screen" share in live mode is not supported by Android WebView (the camera works).
- Timers fire only while the app is open. Chat history lives in memory (same as the original page).
- Speech recognition uses the phone's Google speech service; the system may play a small beep between turns.
- Re-installing a build signed on a different GitHub run may require uninstalling the old one first.

## Tests
`node tests/ai-logic.test.js` checks the page script and the Groq/Gemini routing with a mock bridge.

## Websites, silent voice, any Gemini model
- Ask Nova to build a website, web page or game: it writes one HTML file and shows a card with Preview, Copy code and Save .html (saved to Downloads).
- Silent live voice: the app records the microphone itself and turns it into text with a Gemini or Groq key, so the phone's listening "pip" never plays. Without such a key it falls back to the phone's own recogniser (which beeps).
- Gemini: pick Gemini as the brain in Settings and type or browse any model name (Gemini, Gemma, preview models). Gemma models get the instructions inside the first message because they refuse a system instruction.

## Live chat in the background
- Start live chat and leave the app: a round bubble floats over other apps (needs "Display over other apps"). Tap it to open a bar: open Nova, share screen, mute, end. Tap the bubble again to close the bar; drag it to move.
- Screen share: the newest picture of the screen is sent with your next question to Gemini.
- The microphone now stays open during a live chat (no click between turns) and button click sounds are off.

## Tools the AI can use
Say "open YouTube", "গুগল খোলো", "search for ...", or ask for a picture, alarm, call (opens the dialer) or a settings page. The AI does this with tags such as `[open: Google]` or `[image: a red car]`. Pictures come from the free Pollinations service (about one picture per 15 seconds). Videos cannot be made without a paid service.

## Offline AI
Settings, Offline AI: download a small model (default: Qwen2.5 0.5B, 547 MB) or choose a `.task` file already on the phone. It then answers with no internet (and is a last backup when online AIs fail). Runs with Google's MediaPipe LLM Inference. Small models are far weaker than Groq or Gemini.
