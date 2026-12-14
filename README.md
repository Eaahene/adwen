# Adwen

Run small AI models on an Android phone or tablet, fully offline.
Adwen downloads quantized GGUF models, auto-tunes llama.cpp for the device it
runs on, and gives you a chat screen, a benchmark and a local OpenAI-compatible
API. Think "local AI engine for desktop", but for phones.

Built for Senior High School students in Ghana (NaCCA curriculum), usable by anyone.

**Download:** see the website (GitHub Pages for this repo) or the
[Releases](../../releases) page.

## Features

- **Model catalog and downloader.** Curated small models (Qwen3 0.6B, Qwen3.5
  0.8B, Gemma 3 270M/1B, Llama 3.2 1B, SmolLM2) with the free RAM each needs.
  Downloads resume and run in the background. Import any `.gguf` file or paste
  a Hugging Face link.
- **Auto-tune on first load.** Sweeps thread counts on all cores and on the
  fast cluster only (big.LITTLE), batch sizes and thread polling, picks the
  context size that fits free RAM, and saves the fastest config per device and
  model. Ported from `bench.py quick` in the benchmark harness.
- **Offline chat** with KV-cache reuse between turns, so follow-up questions
  start fast. Thinking mode is off by default (small models waste their budget
  thinking).
- **NaCCA benchmark.** The 16-question set from the benchmark harness: read and
  write speed, time to first word, peak RAM, battery, heat. Results are written
  in the same files as `bench.py` (`device.json`, `quick.csv`,
  `requests.csv`, `summary.csv`, `answers.jsonl`, `report.html`) and can be
  shared as a zip.
- **Local API server.** `GET /v1/models`, `POST /v1/chat/completions`
  (streaming), `POST /v1/completions`, `GET /health`. Optional Wi-Fi sharing
  and API key, so one tablet can serve a classroom.

## Project layout

```
app/src/main/cpp/engine.cpp      JNI layer over llama.cpp (load, chat, bench, threads/affinity)
app/src/main/java/app/adwen/
  engine/   Engine (single-thread queue), JNI bindings
  device/   RAM, CPU clusters, battery, thermal readings
  models/   catalog, downloads (DownloadManager), import
  tune/     AutoTuner + saved configs
  bench/    16-question benchmark, results folder, HTML report
  server/   OpenAI-compatible HTTP server + foreground service
  ui/       Jetpack Compose screens
app/src/main/assets/             catalog.json, questions.jsonl, system_prompt.txt
docs/                            website (GitHub Pages)
third_party/llama.cpp            git submodule, pinned
```

## Build

You need JDK 17, the Android SDK and NDK (Android Studio installs them).

```
git clone --recursive https://github.com/<you>/adwen
cd adwen
./gradlew assembleRelease
# APKs: app/build/outputs/apk/release/
```

Open the folder in VS Code or Android Studio. GitHub Actions builds the APKs on
every push (`.github/workflows/android.yml`) and attaches them to a release when
you push a tag like `v0.1.0`. The website is deployed by
`.github/workflows/pages.yml`.

### Signing

Without secrets, builds are signed with the test key in `keystore/` so updates
install over each other. For public releases create your own key and add these
repository secrets: `ADWEN_KEYSTORE` (base64 of the .jks), `ADWEN_KEYSTORE_PASSWORD`,
`ADWEN_KEY_ALIAS`, `ADWEN_KEY_PASSWORD`. (Changing the key later means users must
uninstall once.)

## Textbooks on many tablets (book packs)

Preparing AI search for a long textbook takes minutes on a phone. For a school, do it once:

1. On a laptop: `pip install llama-cpp-python pypdf numpy`, download
   [bge-small-en-v1.5-q8_0.gguf](https://huggingface.co/ggml-org/bge-small-en-v1.5-Q8_0-GGUF), then
   `python tools/adwen_book_pack.py --model bge-small-en-v1.5-q8_0.gguf --out packs textbooks/*.pdf`
2. Copy the `.adwenbook` files to the tablets (USB, Bluetooth, shared folder or MDM) and add them in **Library**.
   They are ready at once, with no preparing on the tablet.

A book prepared on one tablet can also be shared from the Library (**Share**) as a pack.
Packs hold the book's passages and search vectors; the splitting rules in the tool match the app.

## Adding a model to the catalog

Edit `app/src/main/assets/catalog.json`. The app also fetches `models.json` from
the website at start, so catalog changes reach users without a new APK.

## License

MIT. llama.cpp is MIT. Each model keeps its own license (shown in the app).
