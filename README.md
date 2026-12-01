<h1 align="center">VeritasLocal</h1>

<p align="center">Deep research on your own device for Android, Windows and Linux. A small local language model searches the web or your documents and answers only with sentences it can quote.</p>

<p align="center"><a href="../../releases/latest"><b>Download the latest version</b></a></p>

| Device | File in the [latest release](../../releases/latest) |
|---|---|
| Android 9 or later (arm64) | `VeritasLocal-<version>.apk` |
| Windows 10 and 11 | `VeritasLocal-<version>.msi` or without installation `…-windows-x64.zip` |
| Debian, Ubuntu | `VeritasLocal-<version>-linux-amd64.deb` |
| other Linux systems | `VeritasLocal-<version>-linux-x64.tar.gz` |

Free and open source (AGPL), no account, no server, no tracking. Models are downloaded on first start.

## Highlights

- The model runs on the device: `llama.cpp` with Qwen3, Qwen3.5, Nemotron 3 Nano or LFM3, on the desktop also on the graphics card.
- Every sentence of an answer rests on a quote that is checked word by word against its source, numbers included.
- Searches the web, Wikipedia, arXiv, Google Scholar and OpenAlex, or your own PDFs, Office files, EPUBs and scans.
- Answers from a short summary up to a structured paper of 3,000 words with chapters.
- Export as PDF, DOCX or ODT with table of contents and references in APA, Harvard, Chicago, IEEE or DIN ISO 690.
- 28 interface languages; questions and answers in any of them.

## Web research

<p align="center">
<img src="docs/screenshots/android-running.png" width="250" alt="Web research while it runs (Android)">
<img src="docs/screenshots/android-answer.png" width="250" alt="Answer with checked quotes (Android)">
</p>

- The plan with its search queries or chapters is approved automatically; untick the box to check and edit it first.
- If the app closes during research or writing, it continues on the next start where it stopped. Pages and finished model replies are kept; only a reply that was still being written starts over.
- Several search engines in turn, plus your own SearXNG instance; captchas can be solved by hand on Android.
- Sources cited in Wikipedia articles and scholarly works are followed.
- A tap on `[1]` opens the passage with the quote marked. Unchecked numbers are marked yellow.
- "Watch live" lists every query, page and rejected claim while the search runs.

## Your own documents

<p align="center">
<img src="docs/screenshots/android-documents.png" width="250" alt="Own documents with overview and suggested questions (Android)">
</p>

- PDF, DOCX, PPTX, XLSX, ODT, ODP, ODS, EPUB, HTML, TXT, Markdown, CSV and images, whole folders at once.
- Books with thousands of pages; scans are read with Tesseract.
- Each document gets an overview and suggested questions.
- Quotes name the page.

## Desktop

<p align="center">
<img src="docs/screenshots/desktop-web.png" width="49%" alt="Web research on Windows">
<img src="docs/screenshots/desktop-documents.png" width="49%" alt="Document question on Windows">
</p>

- Research, documents and export as on Android; the model runs on the graphics card through Vulkan.
- A server with an OpenAI-compatible API (Ollama, LM Studio, OpenAI and others) can write instead of the local model. Search and checks stay on the device.

<details>
<summary><b>How an answer is made</b></summary>

1. The model splits the question into search queries or chapters.
2. Pages, PDFs and documents are split into chunks and ranked with BM25, a multilingual embedding (`multilingual-e5-small`) and a cross-encoder (`mmarco-mMiniLMv2`).
3. The model extracts claims with a verbatim quote (JSON forced by a GBNF grammar).
4. Kotlin checks every quote, claim and number against the source and drops what does not match.
5. The model writes the answer from the checked claims only; every sentence is checked again.
</details>

<details>
<summary><b>Models</b></summary>

- Qwen3 0.6B, 1.7B, 4B and Qwen3.5 2B, 4B (Apache-2.0)
- NVIDIA Nemotron 3 Nano 4B (NVIDIA Open Model License)
- Liquid LFM3 1.7B (LFM Open License)
- Your own GGUF file

Downloads use HTTPS and are checked against the SHA-256 hash from Hugging Face.
</details>

<details>
<summary><b>Building</b></summary>

Requirements: Android SDK with NDK 27 and CMake 3.22.1, Gradle 8.11 or newer.

```sh
git clone --depth 1 https://github.com/ggml-org/llama.cpp.git app/src/main/cpp/third_party/llama.cpp
gradle :app:assembleRelease             # Android, arm64-v8a
gradle :desktop:createDistributable     # Windows or Linux program folder
gradle :desktop:packageMsi              # Windows installer
gradle :desktop:packageDeb              # Debian package, Linux only
```

For the desktop, build `llama.cpp` from `app/src/main/cpp` with CMake (`-DGGML_BACKEND_DL=ON -DGGML_CPU_ALL_VARIANTS=ON -DGGML_VULKAN=ON`) and place the libraries in `desktop/native-libs/windows-x64` or `desktop/native-libs/linux-x64`. On Linux, OCR needs the package `tesseract-ocr`.

Data folder: `%LOCALAPPDATA%\VeritasLocal` or `~/.local/share/VeritasLocal`.
</details>

<details>
<summary><b>Limitations</b></summary>

- Small models write plain text and sometimes find few facts, especially in Chinese, Japanese and Korean.
- Search engines throttle automated queries; the app then pauses that engine.
- Android limits background research to 6 hours a day.
- The release APK is signed with a debug key.
</details>

<details>
<summary><b>Privacy</b></summary>

- Questions, documents and answers stay on the device.
- Pages cannot reach addresses in the local network, also not through redirects.
- With a server model, questions and source excerpts go to that server. The API key is sent only to the address it was entered for.
</details>

## Licence

AGPL-3.0-or-later. `llama.cpp` (MIT) is fetched separately. Tesseract, Tesseract4Android, Tess4J and `tessdata_fast` are under Apache-2.0.

---

<p align="center"><a href="https://buymeacoffee.com/regard2462"><img src="https://cdn.buymeacoffee.com/buttons/v2/default-yellow.png" height="40" alt="Buy me a coffee"></a></p>
