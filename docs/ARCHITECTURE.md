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

## 5. Build environment constraint (Step 1)

APKs are **not compiled on the framework dev machine**. `mpf build android`
in Step 1 only *stages* (template copy + Lua bundling into assets).
Gradle + NDK compilation and device install run on the user's machine /
CI in Step 1b. The template pins Gradle 8.10.2 / AGP 8.7.3 / Kotlin 2.0.21;
the wrapper jar is vendored in the template.
