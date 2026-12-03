# The RPM release (this fork)

This fork is the **RPM distribution** of
[regard2462/VeritasLocal](https://github.com/regard2462/VeritasLocal). It adds
packaging only: the app, its features and its version come from the original
author, and this fork's `main` is kept mergeable with his tree.

Upstream builds the apk, msi, deb, zip and tar.gz himself and uploads them to
his own repository; there is no build workflow in his tree to disable. The rpm
is the format he does not offer, and it is the only artifact this fork
publishes.

Nothing upstream is edited to get the package. Everything here is a new file, so
`git merge upstream/main` stays clean:

| File | Role |
| --- | --- |
| `.github/workflows/release-rpm.yml` | Builds llama.cpp and the app, bundles the rpm, publishes it as a GitHub Release |
| `docs/rpm-release.md` | This note |

The one packaging setting that has to differ from upstream is
`nativeDistributions.targetFormats(TargetFormat.Deb, TargetFormat.Msi)` in
`desktop/build.gradle.kts`. The workflow rewrites that one line to
`targetFormats(TargetFormat.Rpm)` **inside the runner** and never commits it, so
the file stays byte-identical to upstream — the same trick as passing a Tauri
config overlay on the command line instead of editing `tauri.conf.json`. If
upstream renames or removes that line, the build stops with an explicit error
instead of quietly shipping a deb.

## Install on Fedora / RHEL

```bash
sudo dnf install \
  "https://github.com/larsn03/VeritasLocal/releases/latest/download/VeritasLocal-latest-linux-x86_64.rpm"
```

Start it from the application menu (“VeritasLocal”) or with
`/opt/veritaslocal/bin/VeritasLocal`. Upgrade later with

```bash
sudo dnf upgrade veritaslocal
```

No key import and no `--nogpgcheck` are needed: `dnf` does not check signatures
of packages named on the command line (`localpkg_gpgcheck` defaults to false).

The package is named `veritaslocal` (rpm requires a lowercase name) and carries
its own Java runtime, the Compose/Skia libraries and llama.cpp:

```
/opt/veritaslocal/bin/VeritasLocal                       launcher
/opt/veritaslocal/lib/app/                               the app and its jars
/opt/veritaslocal/lib/app/resources/libggml-cpu-*.so     one llama.cpp CPU backend per x86-64 ISA
/opt/veritaslocal/lib/app/resources/libggml-vulkan.so    the Vulkan backend
/opt/veritaslocal/lib/runtime/                           the jlink runtime it runs on
/opt/veritaslocal/lib/veritaslocal-VeritasLocal.desktop  menu entry (installed by xdg-desktop-menu)
```

Two things to know about the payload:

- **CPU:** llama.cpp is built with `GGML_NATIVE=OFF -DGGML_CPU_ALL_VARIANTS=ON`,
  so the package holds a separate backend for every x86-64 instruction set and
  picks one at run time. The runner's own CPU never decides what the package
  needs; that flag is the difference between a build for the build machine and a
  build for everybody else.
- **OCR:** scanned pages are read through `libtesseract` from the system, which
  the app loads lazily. Install it with `sudo dnf install tesseract` if you want
  to ask questions about images; the package itself does not depend on it.

Models (Qwen3, Nemotron, LFM3 …) are downloaded inside the app on first start,
as upstream describes them.

## Publishing a release

Actions › **Publish RPM release** › Run workflow, on the commit that should
ship. The job

1. reads the version from `vlVersion` in `desktop/build.gradle.kts` and insists
   it equals `versionName` in `app/build.gradle.kts`,
2. checks out `llama.cpp` into `app/src/main/cpp/third_party/llama.cpp` (that
   folder is gitignored upstream) and builds it with the flags the upstream
   README names, plus `GGML_NATIVE=OFF`,
3. copies the resulting libraries into `desktop/native-libs/linux-x64` and
   refuses to continue if a backend is missing or is not an ELF library,
4. switches the target format to rpm and runs `gradle :desktop:packageRpm`,
5. checks the payload against the layout of upstream's deb (launcher, `cfg`,
   Skia, runtime, desktop entry, `libveritas_llama`, `libllama`, `libggml`,
   `libggml-base`, the Vulkan backend and at least one CPU backend),
6. asks a clean Fedora container to plan the installation, which is how a
   require that only Ubuntu can satisfy gets caught before a user sees it, and
7. creates or updates the `v<version>` release with

```
VeritasLocal-<version>-linux-x86_64.rpm    the package
VeritasLocal-latest-linux-x86_64.rpm       same file, stable name for …/releases/latest/download/
```

The release notes are copied from the same tag in `UPSTREAM_REPOSITORY`
(editable at the top of the workflow), so the fork's release carries the
original author's changelog plus the install line.

jpackage names the file `veritaslocal-<version>-1.x86_64.rpm`; the workflow
renames it to the `VeritasLocal-…-linux-x86_64.rpm` shape upstream uses.

### Republishing the same version

A fork-only fix (a packaging or shell change that does not touch upstream's
version) still ships as the same `veritaslocal-<version>-1`: the version is the
version the author released, and inventing a higher one here would put this fork
ahead of the upstream tag it merges next. The workflow re-uploads its assets
over the existing `v<version>` release, so move the tag to the new commit first,
otherwise the release keeps pointing at the old build:

```bash
git tag -f "v$(sed -n 's/^val vlVersion = "\(.*\)"$/\1/p' desktop/build.gradle.kts)"
git push -f origin "v$(sed -n 's/^val vlVersion = "\(.*\)"$/\1/p' desktop/build.gradle.kts)"
```

The installed NEVRA does not change, so `dnf install` on the same file says the
package is already installed; an over-the-top update is
`sudo dnf reinstall ./veritaslocal-<version>-1.x86_64.rpm`.

## Pulling the original author's patches

```bash
git fetch upstream --tags
git merge upstream/main
git push origin main
```

Then run **Publish RPM release** again. The version and the app come along with
his commit; the only thing to watch is that he keeps `vlVersion` and the Android
`versionName` in step (the workflow checks it), and that
`desktop/build.gradle.kts` still has the `targetFormats` line the workflow
patches.

## Building it yourself

Needs a JDK 17 with `jpackage`, Gradle 8.11 or newer, a C++17 toolchain with
CMake and Ninja, and `rpmbuild` (upstream's deb needs `dpkg-deb` instead):

```bash
# Fedora
sudo dnf install rpm-build gcc-c++ cmake ninja-build glslc spirv-headers \
  vulkan-headers vulkan-loader
# Ubuntu (what the workflow installs)
sudo apt-get install rpm glslc spirv-headers libvulkan-dev cpio zstd
```

Then, in the repository root:

```bash
git clone --depth 1 https://github.com/ggml-org/llama.cpp.git \
  app/src/main/cpp/third_party/llama.cpp
cmake -S app/src/main/cpp -B build/llama -G Ninja \
  -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=ON -DLLAMA_CURL=OFF \
  -DGGML_BACKEND_DL=ON -DGGML_CPU_ALL_VARIANTS=ON -DGGML_NATIVE=OFF -DGGML_VULKAN=ON
cmake --build build/llama --target veritas_llama -j"$(nproc)"
mkdir -p desktop/native-libs/linux-x64
find build/llama \( -name 'libggml*.so*' -o -name 'libllama.so*' -o -name 'libveritas_llama.so*' \) \
  \( -type f -o -type l \) -exec cp -Lf -- '{}' desktop/native-libs/linux-x64/ ';'
sed -i -E 's/^([[:space:]]*)targetFormats\(.*\)[[:space:]]*$/\1targetFormats(TargetFormat.Rpm)/' \
  desktop/build.gradle.kts
gradle :desktop:packageRpm
git checkout desktop/build.gradle.kts      # the rpm switch is not a commit
```

Output: `desktop/build/compose/binaries/main/rpm/`.

On Fedora, CMake's `find_package(Vulkan)` looks for a `libvulkan.so` that the
distro does not ship; point it at the loader explicitly
(`-DVulkan_INCLUDE_DIR=/usr/include -DVulkan_LIBRARY=/usr/lib64/libvulkan.so.1`)
or use the LunarG Vulkan SDK. The workflow builds on Ubuntu, where
`libvulkan-dev` provides that symlink.

The Vulkan backend is optional for the app — llama.cpp falls back to its CPU
backends — so dropping `-DGGML_VULKAN=ON` and the three Vulkan packages gives a
smaller, CPU-only build in a minute less.
