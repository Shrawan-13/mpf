# MPF architecture & decisions

Status: Step 1 (spine). This doc records the decisions made in discussion so
future steps don't re-litigate them.

## 1. Language & runtime

- **LuaJIT** is the main framework language (app code, UI, glue).
  Rationale: tiny runtime, fast startup, and C FFI with zero binding layer.
- LuaJIT is vendored under `third_party/luajit/` and cross-compiled per
  target ABI by the CLI (its own Makefile, `TARGET_SYS=Android`), producing
  a static lib the host links. Its CMake-external generated headers
  (`lj_bcdef.h` etc.) make direct-source CMake builds awkward; the
  Makefile route is the supported one.
- Step 1 runtime contract (`templates/android/.../mpf_runtime.c`):
  the entry chunk returns a string; `print` goes to logcat. The UI
  reconciler replaces this in Step 2 — same JNI boundary.

## 2. Native modules (Rust / Go / C / C++)

- Every native module compiles to a shared library exporting a **C ABI**.
  Lua calls it through LuaJIT FFI. One contract, four languages.
- Modules live in the project (`native/<name>/`, detected by marker file:
  `Cargo.toml` → Rust, `go.mod` → Go, `CMakeLists.txt` → C/C++) and are
  declared in `mpf.toml`. The CLI cross-compiles them per target
  (cargo-ndk, NDK/CMake, `GOOS=android` c-shared) and bakes the outputs
  into the app; `require("native.<name>")` loads them lazily.
- Threading rule (from day one): Lua runs on the main/UI thread. Native
  modules do async work on their own threads and marshal callbacks back
  through a runtime queue (`mpf_post`). Memory rule: strings crossing to
  Lua are copied; native code owns/frees its own buffers.
- Go on Android (`c-shared`) is the riskiest piece — prototype early,
  ship when stable; fallback is gomobile/sidecar per platform.

## 3. App model

- Project = `mpf.toml` + `main.lua` (+ `native/`, assets, optional
  `android/` after `mpf prebuild`).
- UI: declarative, React-like (`useState` etc. implemented in Lua over a
  reconciler). Native Android Views + **Yoga** layout for Android
  (accessibility/IME/text for free). Desktop hosts reuse the same Lua and
  native modules behind per-platform renderers later.
- Optional generated project: the CLI builds from a hidden template
  (`.mpf/build/android/`); `mpf prebuild` ejects an editable `android/`
  when users need their own SDKs/plugins.

## 4. Packages — and the dev client as a package

- The framework has a real package system: manifest (`mpf.toml`
  `[dependencies]` / `[dev-dependencies]`) + lockfile to come, registry
  later. A package may contribute Lua modules, native modules, Android
  glue (manifest/permissions/Kotlin/resources), CLI commands (plugins the
  core CLI dispatches to), and lifecycle hooks.
- **`@mpf/dev-client` is a package, not core behaviour.** Nothing
  dev-facing (home screen, socket connector, hot-reload receiver, overlay,
  REPL) exists in apps that don't install it. It is installed as a
  **dev-dependency** and stripped from release builds — normal debug and
  release apps have no socket and no home screen.
- `mpf dev` is that package's CLI plugin. With the package installed,
  `mpf dev` builds a **custom dev client** for the user's project:
  their app + their native modules baked in + the dev-client package,
  installed via adb, auto-connecting to the package's dev server.
  The server streams Lua/assets for **hot reload** (tiered: Lua <200ms
  with state preserved by component-path + hook-index; assets fast;
  native changes → CLI rebuilds+reinstalls the custom client).
  A missing package makes `mpf dev` fail with install instructions —
  no silent injection.
- Handshake: client reports project id + native module hashes; server
  verifies against expected and triggers a client rebuild on mismatch.
- **Status (0.3.0): implemented.** `mpf dev` (gated on the dev-dependency;
  `--skip-build` for server-only) builds/installs the custom client,
  sets `adb reverse`, and serves newline-JSON over TCP (8765): `hello` →
  `welcome` (full Lua bundle) → `reload` (changed files, watcher polled
  at 400ms + debounce) → client `applied` ack. The package activity
  writes bundles to `filesDir/bundle`, runs the entry via
  `NativeBridge.runLuaFile` (with `package.path` so multi-file `require`
  works), and keeps the last good screen on Lua errors. First-party
  package sources are embedded in the CLI until the registry lands.
  Not yet: native-change rebuild loop inside `mpf dev`, asset push,
  QR/mDNS discovery (manual IP), debugger/REPL channels.

## 4b. UI layer (Step 2, slice 1 — 0.5.x)

- `runtime/lua/mpf/ui.lua` (bundled into every app; served by the dev
  server): elements via `ui.h`, function components, `useState` /
  `useEffect` hooks keyed by tree path + `key`, and a reconciler that
  diffs and only calls the host for real changes. Host-side tests in
  `tests/ui_test.lua` (mock host, plain LuaJIT).
- Native side: persistent LuaJIT state + `MPF_HOST` C bridge
  (`createView/setProp/setHandler/appendChild/removeChild/destroyView/
  applyLayout/requestFrame`) into Kotlin `UiHost`, which builds real
  Android views laid out by **Yoga** (vendored AAR in the template;
  leaf views provide Yoga measure functions). Events return via
  `nativeEvent`; frames via Choreographer → `__mpf_frame_tick`.
- Host types: View, Text, Button, TextInput, ScrollView, Image,
  Modal, Sheet (overlays with slide/fade). Styles are Yoga flexbox
  props (% supported) + visual props (bg/border/opacity/font/color).
- Navigation: `ui.Navigator` Lua stack component (push/pop/replace,
  screens get `navigation` prop); transitions are instant swaps for
  now — animated transitions ride the frame clock next.
- Animation: `ui.animate` / `ui.timing` with easing, driven by the
  host frame clock, updating state (re-renders diffs). Springs and
  native-side interpolation later.
- State survives hot reload: persistent Lua state + path-keyed hooks.
- Not yet: on-device visual tuning, animated screen transitions,
  SafeAreaView, virtualized lists, transforms, gestures, a11y props.

## 5. Builds happen in CI, driven by the released CLI

APKs are **not compiled on the framework dev machine** (`--dry-run` is the
local mode). The pipeline is:

1. `release-cli.yml` (manual) builds the Rust CLI and publishes it as a
   GitHub Release asset (`mpf-linux-x86_64` + sha256). The binary is
   self-contained: the Android template and LuaJIT sources are embedded
   via `include_dir` at compile time.
2. `build-rawkit-apk.yml` (manual) downloads the CLI from Releases and
   runs `mpf build android` inside `rawkit/` — nothing else builds the APK.
   The CLI stages the template (patching applicationId/label from
   `mpf.toml`), cross-compiles LuaJIT for arm64-v8a/API 26 with the NDK
   clang (upstream Makefile recipe), runs the vendored Gradle wrapper
   (Gradle 8.10.2 / AGP 8.7.3 / Kotlin 2.0.21), and copies the APK to
   `.mpf/out/`.
3. `rust.yml` runs fmt+build+test on every push/PR.

Caching (all latest-only): cache keys embed `github.run_id` with
restore-keys prefixes, so each run restores the previous job's entry and
saves a fresh one; a final step deletes every older `mpf-*` cache, leaving
exactly the newest. Cached: Cargo registry+target, Gradle caches, the NDK
tree, and the CLI's LuaJIT cross-build output (`.mpf/cache`, keyed inside
the CLI by a hash of the LuaJIT sources + ABI/API).
