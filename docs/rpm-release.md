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

Three things have to differ from upstream, and all three are rewritten
**inside the runner** and never committed, so the files in this fork's tree stay
byte-identical to the author's — the same trick as passing a Tauri config
overlay on the command line instead of editing `tauri.conf.json`:

- `nativeDistributions.targetFormats(TargetFormat.Deb, TargetFormat.Msi)` becomes
  `targetFormats(TargetFormat.Rpm)`. If he renames or removes that line, the
  build stops with an explicit error instead of quietly shipping a deb.
- the `linux { }` block gets `rpmLicenseType`, because jpackage writes
  `License: Unknown` into an rpm unless it is told otherwise. The value is read
  from his `copyright` line, so the tag follows him rather than this fork — the
  current package says `AGPL-3.0-or-later`, and the build fails if the tag is
  still `Unknown`.
- `main()` in `desktop/.../Main.kt` asks the display for its scale factor before
  it builds its window. This one is app code rather than packaging, and it is
  the only reason the fork's rpm does not render like upstream's deb on a scaled
  desktop; “Scaling” below explains the measurement, and it is worth sending
  upstream as a pull request.

## Install on Fedora / RHEL

```bash
sudo dnf install \
  "https://github.com/larsn03/VeritasLocal/releases/latest/download/VeritasLocal-latest-linux-x86_64.rpm"
```

Start it from the application menu (“VeritasLocal”) or with
`/opt/veritaslocal/bin/VeritasLocal`. The stable name always points at the
newest build of this fork; the current one is
`…/releases/download/v1.9.2-1/VeritasLocal-1.9.2-1-linux-x86_64.rpm`, and “Fork
revisions” below explains that number.

No key import and no `--nogpgcheck` are needed: `dnf` does not check signatures
of packages named on the command line (`localpkg_gpgcheck` defaults to false).

### Updating

A package installed from a URL gets no repository entry, so an update means
fetching the file again — and a newer version replaces the old one in place:

```bash
sudo dnf install \
  "https://github.com/larsn03/VeritasLocal/releases/latest/download/VeritasLocal-latest-linux-x86_64.rpm"
```

If the version number did not change (this fork republishes the same version,
see below), `dnf install` answers that it is already installed and the running
build has to be replaced with
`sudo dnf reinstall ./veritaslocal-<version>-1.x86_64.rpm`.

The package is named `veritaslocal` (rpm requires a lowercase name). The 1.9.2
build is 201 MB to download, 355 MB installed, and carries its own Java runtime,
the Compose/Skia libraries and llama.cpp — 258 files:

```
/opt/veritaslocal/bin/VeritasLocal                       launcher
/opt/veritaslocal/lib/app/                               the app and its jars
/opt/veritaslocal/lib/app/resources/libggml-cpu-*.so     one llama.cpp CPU backend per x86-64 ISA (14 of them)
/opt/veritaslocal/lib/app/resources/libggml-vulkan.so    the Vulkan backend
/opt/veritaslocal/lib/runtime/                           the jlink runtime it runs on
/opt/veritaslocal/lib/veritaslocal-VeritasLocal.desktop  menu entry (installed by xdg-desktop-menu in %post)
```

`rpm -qpl` shows unversioned library names (`libggml-base.so`, not
`libggml-base.so.1`), which looks wrong for an rpm and is exactly what upstream's
deb ships: the files carry those sonames as `SONAME`, and
`LlamaEngine.loadNativeLibraries` loads `ggml-base`, `ggml`, `llama`,
`veritas_llama` in that order by absolute path, so a dlopened backend finds its
`libggml-base.so.1` already in the process. The same payload runs on the same
machine either way; only the metadata differs from the deb.

Three things to know about the payload:

- **CPU:** llama.cpp is built with `GGML_NATIVE=OFF -DGGML_CPU_ALL_VARIANTS=ON`,
  so the package holds a separate backend for every x86-64 instruction set and
  picks one at run time. The runner's own CPU never decides what the package
  needs; that flag is the difference between a build for the build machine and a
  build for everybody else.
- **The runtime has no `bin/java`.** jpackage jlinks it with
  `--strip-native-commands`; `bin/VeritasLocal` is what starts that JVM. Do not
  “fix” the package by expecting a `java` binary inside it.
- **OCR:** scanned pages are read through `libtesseract` from the system, which
  the app loads lazily. Install it with `sudo dnf install tesseract` if you want
  to ask questions about images; the package itself does not depend on it.

### Scaling

Wayland and X11 do not hand an X11 application the scale factor of the display
the way a Wayland client is told; the desktop keeps it in `Xft.dpi`, and AWT
lays Compose out at whatever `sun.java2d.uiScale` says at the moment the toolkit
initialises. The app sets neither, so on a display scaled to 200 % the whole UI
draws at half size — text at 8 px instead of 16 px, and a window 1000 px wide
where 1000 dp were meant. Measured on a Fedora laptop (GNOME on Wayland, X screen
2880×1920, `Xft.dpi: 192`) with the settings sheet open:

| how the app starts | canvas it creates | the sheet, which is 640 dp wide | text ink |
| --- | --- | --- | --- |
| as shipped (v1.9.2) | 1000×824 px for `DpSize(1000.dp, 860.dp)` | 640 px | 8 px |
| `JAVA_TOOL_OPTIONS=-Dskiko.linux.autodpi=true` | 1000×824 px | — | — |
| `JAVA_TOOL_OPTIONS=-Dsun.java2d.uiScale=2` | 2000×1684 px | — | — |
| v1.9.2-1 | 2880×1782 px, maximized | 1280 px | 16 px |

The canvas column is the size of the `sun-awt-X11-XCanvasPeer` window the app
creates, so it is the layout rather than a screenshot; the sheet and ink columns
are edge and trim measurements of the two captures at the same row of the same
panel. Every element scales by exactly the display factor: 1280 px where it was
640 px, 16 px of ink where it was 8 — and a sheet that fills the window, which is
what made the screen unusable in the shipped build, then takes half of it.

The canvas of the last row is not 2000×1684 px because this laptop's work area is
960 dp tall and the window asks for 860 dp plus decorations: at 200 % the window
manager clamps it to the screen, and 2880×1782 px is 1440×891 dp. On a display
where 1000×860 dp does fit, the same build measures 2000×1720 px.

skiko already carries the helper that reads the factor off the display:
`Setup.init(..., autoLinuxDpi = true)` sets `sun.java2d.uiScale` from `Xft.dpi`
(here it computes 2.0). It is opt-in and Compose does not opt in — passing
`-Dskiko.linux.autodpi=true` to the shipped app changes nothing at all — so the
fork's Main.kt patch loads skiko, calls that helper before AWT starts, and puts
back a factor that was named on the command line. Every element scales by
exactly the display factor with it.

To set the factor by hand, start the app with

```bash
JAVA_TOOL_OPTIONS=-Dsun.java2d.uiScale=1 /opt/veritaslocal/bin/VeritasLocal   # 1, 1.25, 1.5, 2
```

That value wins over the display's, which is also the escape hatch if a future
desktop reports a factor the app should not use. (`JAVA_TOOL_OPTIONS` is what
was tested; the jpackage launcher's own `<APP>_JAVA_OPTIONS` variable had no
effect on this build.)

### What the package does not pull in

`rpm -qpR` on the published file answers `/bin/sh` and `xdg-utils`, and nothing
else:

```bash
rpm -qpR VeritasLocal-1.9.2-1-linux-x86_64.rpm
```

Upstream's deb has a long `Depends:` line because `dpkg-shlibdeps` writes one for
every library the payload links against. jpackage's rpm bundler has no
equivalent, and Compose cannot pass `--linux-package-deps`, so the rpm declares
no libraries at all. A Fedora with a desktop (anything with GNOME or KDE) already
has them; the release job installs the package in a bare `fedora:latest` and
prints what such an image still lacks, which right now is:

```bash
sudo dnf install libglvnd-glx libX11 fontconfig vulkan-loader   # libGL, libX11, libfontconfig, libvulkan
```

That list is evidence, not a guess: it is what `ldd` reported as unresolved after
a real install, and the package names come from `dnf repoquery --whatprovides`.
It is written into the run's job summary, and if llama.cpp or Skiko ever needs
another library, the summary shows it before a user does.

Models (Qwen3, Nemotron, LFM3 …) are downloaded inside the app on first start,
as upstream describes them.

## Publishing a release

Actions › **Publish RPM release** › Run workflow, on the commit that should
ship. The job runs on Ubuntu, because that is the platform the desktop
configuration here is built for: jpackage writes the rpm with the system
`rpmbuild`, and the Fedora container at the end is what proves the result is a
Fedora package and not an Ubuntu one. The job

1. reads the version from `vlVersion` in `desktop/build.gradle.kts` and insists
   it equals `versionName` in `app/build.gradle.kts`,
2. checks out `llama.cpp` into `app/src/main/cpp/third_party/llama.cpp` (that
   folder is gitignored upstream) and builds it with the flags the upstream
   README names, plus `GGML_NATIVE=OFF`,
3. copies the resulting libraries into `desktop/native-libs/linux-x64` and
   refuses to continue if a backend is missing or is not an ELF library,
4. switches the target format to rpm, adds the license type, and adds the
   display-scale call to `Main.kt` — all three inside the runner, then runs
   `gradle :desktop:packageRpm`,
5. checks the payload against the layout of upstream's deb — the launcher, the
   `.cfg`, Skia, `libveritas_llama`, `libllama`, `libggml`, `libggml-base`, the
   Vulkan backend, at least one CPU backend, the jlink runtime and the desktop
   entry — refuses a package that still says `License: Unknown`, and refuses a
   `MainKt` that never mentions the skiko scale helper,
6. installs the package inside `fedora:latest`, so the `%post` menu scriptlet and
   every require have to work on a real Fedora, and reports the libraries that
   install left unresolved (see “What the package does not pull in”), and
7. creates or updates the release named after the version — plus the revision if
   one was given (see “Fork revisions” below) — with

```
VeritasLocal-<version>-linux-x86_64.rpm    the package (…-1.9.2-1-… with a revision)
VeritasLocal-latest-linux-x86_64.rpm       same file, stable name for …/releases/latest/download/
```

The release notes take the changelog of the same version from
`UPSTREAM_REPOSITORY` (editable at the top of the workflow), so the fork's
release carries the original author's notes plus the install line, the license,
what this fork changed on top, and the list of libraries a minimal Fedora still
needs — the last one generated by the job, not written by hand.

jpackage names the file `veritaslocal-<version>-1.x86_64.rpm`; the workflow
renames it to the `VeritasLocal-…-linux-x86_64.rpm` shape upstream uses.

### Fork revisions

A fork-only fix that upstream has not versioned gets its number after a dash:
**Run workflow** takes a `revision` input, and `1` on version 1.9.2 publishes the
release `v1.9.2-1` with the asset `VeritasLocal-1.9.2-1-linux-x86_64.rpm`, while
the package inside stays `veritaslocal-1.9.2-1.x86_64` — the version number is
the author's, and inventing a higher one here would put this fork ahead of the
upstream tag it merges next. The job still takes the changelog from upstream's
`v1.9.2`, and it marks the new release as the latest one explicitly, because a
tag with a dash sorts *before* `v1.9.2` on GitHub.

The 1.9.2-1 release is the scaling fix described above.

### Republishing the same version

Without a revision, a fork-only fix ships as the same `veritaslocal-<version>-1`
rpm and the workflow re-uploads its assets over the existing `v<version>`
release. Move the tag to the new commit first, otherwise the release keeps
pointing at the old build:

```bash
git tag -f "v$(sed -n 's/^val vlVersion = "\(.*\)"$/\1/p' desktop/build.gradle.kts)"
git push -f origin "v$(sed -n 's/^val vlVersion = "\(.*\)"$/\1/p' desktop/build.gradle.kts)"
```

That is how the first 1.9.2 rpm was moved onto its fixed workflow. With a
revision the tag is new, so nothing has to be moved.

Either way the installed NEVRA does not change, so `dnf install` on the same
file says the package is already installed; an over-the-top update is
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
`desktop/build.gradle.kts` still has the `targetFormats` line and
`Main.kt` still has the `fun main(args: Array<String>) {` line the workflow
patches by name. If he fixes the scaling himself, the patch step says so and
can be deleted.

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
sed -i "s|^\([[:space:]]*\)packageName = \"veritaslocal\"|\1packageName = \"veritaslocal\"\n\1rpmLicenseType = \"AGPL-3.0-or-later\"|" \
  desktop/build.gradle.kts
gradle :desktop:packageRpm
git checkout desktop/build.gradle.kts      # the rpm switch is not a commit
```

Output: `desktop/build/compose/binaries/main/rpm/`.

A build from a pristine tree is missing the scaling call, so on a scaled display
it renders at half size; pass `-Dsun.java2d.uiScale=<factor>` (see “Scaling”) or
apply the Main.kt patch the workflow applies.

On Fedora, CMake's `find_package(Vulkan)` looks for a `libvulkan.so` that the
distro does not ship; point it at the loader explicitly
(`-DVulkan_INCLUDE_DIR=/usr/include -DVulkan_LIBRARY=/usr/lib64/libvulkan.so.1`)
or use the LunarG Vulkan SDK. The workflow builds on Ubuntu, where
`libvulkan-dev` provides that symlink.

The Vulkan backend is optional for the app — llama.cpp falls back to its CPU
backends — so dropping `-DGGML_VULKAN=ON` and the Vulkan and `glslc` packages
gives a smaller, CPU-only build a minute sooner. Without it, skip the
`rpmLicenseType` patch too if you do not care what `dnf info` prints.
