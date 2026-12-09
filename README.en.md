# dsh-pocket

A pocket base app for the dsh core: it reuses the generic Linux sandbox base (Android / PRoot + Ubuntu), swaps the default core to dsh, and offers a workbench web UI / file manager / terminal.

[![CI](https://github.com/zengxu7766-hub/dsh-pocket/actions/workflows/android.yml/badge.svg)](https://github.com/zengxu7766-hub/dsh-pocket/actions/workflows/android.yml)
[![License](https://img.shields.io/github/license/zengxu7766-hub/dsh-pocket)](https://github.com/zengxu7766-hub/dsh-pocket/blob/main/LICENSE)
[![Platform](https://img.shields.io/badge/platform-Android%2011%2B%20%C2%B7%20arm64-3DDC84)](https://github.com/zengxu7766-hub/dsh-pocket)

Runs [DeepSeek Harness](https://www.npmjs.com/package/@deepseek-ai/dsh) (`dsh`) inside a "pocket Ubuntu" —
a native Android app with a bundled proot runtime. No root, no Termux, no PC.

The base comes from [universal-agent-base](https://github.com/Zen-1212/universal-agent-base)
(container layer, install pipeline, downloader and device bridge reused as-is); the core is swapped to dsh.
The base does not know about any specific core: it reads a single
[`CoreRecipe`](app/src/main/java/com/dshpocket/agent/core/CoreRecipe.kt) table,
so swapping cores means adding a recipe, not rewriting the app.

---

## The core recipe: three key constraints of dsh

dsh differs from the generic base's default assumptions in three ways, all folded into the recipe table:

| Constraint | dsh's actual behaviour | Expressed as |
| --- | --- | --- |
| Install shape | **npm global package only** (600+ deps), no single-file binary | `InstallType.NPM_GLOBAL` + `requiresNode = true` |
| Health check | no public health endpoint; unauthenticated requests get 401 | `HealthMode.PORT_OPEN` |
| Auth | **launch-token** generated at startup, printed to the log | `AuthMode.LAUNCH_TOKEN` + `launchUrlPattern` |

Because dsh cannot run without Node, `requiresNode = true` turns the "Node.js" install step from
optional into **required**, even if the user disabled it in settings.

### How the launch-token is wired in

`dsh web` prints this line once it starts:

```
dsh web: http://127.0.0.1:4096/?token=xxxxxxxx
```

The token is regenerated on every start, so it cannot be pre-written into config. Therefore:

1. `ServerController.pump()` mirrors container output into the log and matches that line with the recipe regex;
2. the captured URL is stored in `ServerStatus.launchUrl`;
3. The workbench page (`WebActivity`) and "Open in browser" both use `status.webUrl` (token when available, plain URL otherwise).

### Why the health check can only look at the port

dsh returns 401 on its root path without a token, and has no public health endpoint.
Judging readiness by a JSON field would report "never healthy", so the recipe uses TCP reachability —
**a 401 is itself evidence that the server is listening**.

---

## Features

| Area | Notes |
| --- | --- |
| One-tap install | 6-step pipeline: runtime → Ubuntu rootfs → base tools (apt) → Node.js → agent core → container config; every step retryable and resumable |
| Mirror speed test | Ubuntu / Node / npm mirrors, tested with **real files** via Range requests (latency + bandwidth); apt uses the system source |
| Service management | Foreground service with notification status and a stop action; health check driven by the recipe |
| Workbench | A standalone native WebView page (`WebActivity`) opens the dsh Web UI; models, keys and chats are configured in the web UI |
| File manager | Browse the workspace directory and view file contents (container `/root/workspace` maps to a phone folder) |
| Terminal | Shell-like command execution with preserved cwd; separate install and runtime logs |
| Settings | Port, permission policy, workspace, accessibility bridge, device shell, appearance, maintenance (models and keys are managed in the dsh web UI) |
| UI | **Chinese / English** switchable in-app; light / dark / follow-system themes |
| Workspace | A real phone directory (default `/sdcard/DSH`) mounted at `/root/workspace`; shared storage is **not** mounted wholesale by default |
| Doctor | Read-only checks (arch / runtime / rootfs / git / core / DNS / space / port / keys / permissions) with a copyable report |
| Device shell bridge | Optional: via **Shizuku**, the container agent can run `dexec` on the phone itself, with dangerous-command guards and an audit log |
| Secure defaults | Keys stay in the app's private directory, `share: disabled`, `autoupdate: false`, permission policy defaults to `ask`, no telemetry |

---

## Install

### Option 1: grab the APK

1. Download `app-release.apk` from [Releases](../../releases) (or build it yourself, below).
2. Requires **ARM64** and Android **11 (API 30)** or newer.
3. Open the app → "Start install" → pick mirrors → wait a few minutes.

> The dsh dependency tree is large (**about 1.3 GB**, 600+ packages).
> Keep **3 GB** free on the volume that holds the container.

### Option 2: build it yourself

```bash
git clone https://github.com/zengxu7766-hub/dsh-pocket.git && cd dsh-pocket

# 1) fetch the bundled proot runtime (official Termux build, ~400 KB)
node tools/fetch-boot-runtime.mjs

# 2) unit tests + build
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug        # app/build/outputs/apk/debug/app-debug.apk (.debug suffix, installable)
./gradlew :app:assembleRelease      # requires a real signing key — see below

# optional: R8-shrunk build (rewrites code — regression-test on a real device)
./gradlew :app:assembleRelease "-Ppocket.minify=true"
```

### Signing (public-repo standard)

**Release builds refuse to use the debug key.** A missing keystore fails the build, because:

- the debug keystore's password and alias are public knowledge (`android` / `androiddebugkey`),
  so anyone can sign an APK with the same package name;
- it is machine-specific, so builds made elsewhere cannot be installed over your releases.

Locally:

```bash
export POCKET_KEYSTORE_PATH=/absolute/path/pocket.jks
export POCKET_KEYSTORE_PASSWORD=***
export POCKET_KEY_ALIAS=pocket          # optional, defaults to pocket
export POCKET_KEY_PASSWORD=***          # optional, defaults to storePassword
./gradlew :app:assembleRelease
```

Generate a keystore once and keep it forever (losing it means you can never update the app):

```bash
keytool -genkeypair -v -keystore pocket.jks -alias pocket \
  -keyalg RSA -keysize 4096 -validity 10000
```

In CI, inject it through repository secrets (`Settings → Secrets and variables → Actions`):

| Secret | Required | Meaning |
| --- | --- | --- |
| `POCKET_KEYSTORE_BASE64` | yes | output of `base64 -w0 pocket.jks` |
| `POCKET_KEYSTORE_PASSWORD` | yes | keystore password |
| `POCKET_KEY_ALIAS` | no | defaults to `pocket` |
| `POCKET_KEY_PASSWORD` | no | defaults to the keystore password |

The keystore file itself must **never** be committed (`.gitignore` already covers
`*.jks` / `*.keystore` / `key.properties`). CI verifies the APK's signing certificate and
fails outright if it sees `CN=Android Debug`.

Requirements: JDK 21+, Android SDK (platform 37 + build-tools 36.0.0), Node 20+ (only for the fetch script).

After building, run the packaging self-check (bundled ELFs unmodified, arm64-only ABI, container scripts present):

```bash
node tools/verify-apk.mjs app/build/outputs/apk/release/app-release.apk
```

---

## First run

1. **Install the environment** (Setup tab)
   - Run "Test all mirrors" to pick the fastest mirrors;
   - Tap "Install everything" and keep the app in the foreground;
   - Both the rootfs (~30 MB) and the dsh dependencies (~1.3 GB) support resuming.
2. **Start the service**: on Home tap "Start service"; once green, the notification reads "DeepSeek Harness running".
3. **Open the workbench**: on Home tap "Open workbench" and configure models, API keys and chats in the dsh Web UI —
   the app has no model/key settings of its own.
4. **Workspace**: `/sdcard/DSH` is mounted into the container by default. Tap "Grant" on Home on first use,
   or change the folder in Settings → Workspace.

---

## How it works

```
┌─────────────────────────── Android app (Kotlin + Compose) ────────────────────────────┐
│  Home / Files / Terminal / Settings      workbench web UI ←→ 127.0.0.1:4096            │
│  ServerService (foreground service, notification status + stop action, WakeLock)       │
│  Installer (step pipeline)  Repos (mirrors/versions)  Downloader  TarExtract            │
│  CoreRegistry (in CoreRecipe.kt) ← swapping cores changes only this                     │
└───────────────┬───────────────────────────────────────────────────────────────────────┘
                │ ProcessBuilder (LD_LIBRARY_PATH / PROOT_LOADER / PROOT_TMP_DIR)
        ┌───────▼────────┐        nativeLibraryDir (the only executable location)
        │  proot + loader │◄────── libproot.so / libprootloader.so (bundled in the APK)
        └───────┬────────┘
                │ fake root(-0) + bind(/dev /proc /sys /system /apex /vendor /sdcard + workspace ↔ /root/workspace)
     ┌──────────▼──────────┐
     │ files/linux/ubuntu  │  Ubuntu 24.04 arm64 (rootfs downloaded and extracted)
     │  /usr/local/bin/dsh  ← npm global package @deepseek-ai/dsh
     └──────────┬──────────┘
                │ dsh web --host 127.0.0.1 --port 4096 --no-open
     ┌──────────▼──────────┐
     │ HTTP + Web UI       │  standalone native WebView page (WebActivity), launch-token auth
     └─────────────────────┘
```

Notable pitfalls encoded in the code:

- **Android 10+ W^X**: app-private directories cannot execute code, so proot and its loader ship as
  `lib*.so` in `jniLibs`, get extracted to `nativeLibraryDir`, and guest programs go through
  `PROOT_LOADER` userland exec.
- **SONAME mismatch**: `libtalloc.so.2` cannot go into an APK (AGP only accepts `*.so`), so
  `libtalloc.so` → `files/linux/lib/libtalloc.so.2` and `libandroidshmem.so` → `libandroid-shmem.so`
  are copied before launch.
- **DNS**: Android has no `/etc/resolv.conf`; the resolver from `ConnectivityManager` is written into the rootfs.
- **apt inside proot**: `APT::Sandbox::User=root`, otherwise apt tries to switch to `_apt` and fails.
- **No collateral damage**: `--kill-on-exit` tears down the whole process tree; stopping the service kills
  by the recorded pid after verifying `/proc/<pid>/cmdline` (**never** a broad `pkill -f dsh` — the app's
  own process name contains `dsh`).
- **Long-form proot options only**: builds differ in which options they accept, so `--sysvipc` / `--bind=`
  are used consistently.
- **Device shell bridge**: ordinary apps have no shell identity, so a Shizuku "user service" hosts
  `DeviceShellUserService`; the container reaches it through `dexec` against a loopback HTTP bridge on
  port 3090.
- **File safety**: tar entries are validated against real parent paths (no symlink escape), hard-link
  sources are sanitized, and delete/size walks never follow symlinks.

---

## What CI verifies

`.github/workflows/android.yml` runs on `ubuntu-latest`:

- checks the bundled runtime (`tools/fetch-boot-runtime.mjs --check`);
- runs the **unit test suite** (parsers, config, version comparison, upstream files, tar safety,
  command guard, workspace policy, Markdown parsing, proot args, i18n, **core recipe constraints**);
- builds the release APK and self-checks it with `tools/verify-apk.mjs` (bundled ELFs byte-identical,
  arm64-v8a only, container scripts present, Shizuku classes in the dex);
- publishes the artifact to the rolling `ci-latest` release.

Only a real device can verify: the container actually booting on Android (W^X, phantom process killer,
OEM power policies), the Shizuku user service, apt over a mobile network,
**unpacking the ~1.3 GB dsh dependency tree and its first start**, and the R8 build's behaviour.

> Note: the upstream base README describes a CI `smoke` job that boots the container under proot.
> The current workflow only has `build`. This repository claims only what actually runs.

---

## FAQ

**The service times out or exits immediately.**
Check Terminal → runtime log. The usual causes are low memory or an incomplete core install
(a failed agent-core step). API keys are configured in the dsh workbench web UI and do not affect
service startup. Try the battery-saving switches in Settings.

**The web UI shows 401 or stays blank.**
dsh authenticates with a launch-token. The app scrapes the tokenized URL from the startup log;
if you still see 401 the line has probably not been printed yet — wait a moment and tap Refresh,
or restart the service.

**Can I use a different core?**
Yes — register a `CoreRecipe` in `CoreRegistry`. The container layer, downloader and install pipeline
stay untouched.

---

## Third-party components

- [DeepSeek Harness](https://www.npmjs.com/package/@deepseek-ai/dsh) (MIT): installed from npm at runtime, not redistributed.
- Termux `proot` / `libtalloc` / `libandroid-shmem` (GPL-2.0 / LGPL-3.0 / MIT, redistributed;
  fetched and sha256-pinned by `tools/fetch-boot-runtime.mjs`).
- Ubuntu base rootfs: downloaded on first run, under Ubuntu's own licenses.
- AndroidX, OkHttp, commons-compress, xz: see their respective licenses.

This project: MIT.
