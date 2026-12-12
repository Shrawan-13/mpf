# MPF

A React-Native-like app framework where the app language is **LuaJIT**, and
native code in **Rust / Go / C / C++** is a first-class citizen: your native
modules live in the same project, get compiled by the `mpf` CLI, are baked
into your app, and are callable from Lua through one C-ABI contract.

Targets, in order: **Android first**, then Linux, macOS, Windows.

## Status: Step 1 — the spine

What's in the tree right now:

- `src/main.rs` — the `mpf` CLI (Rust, zero dependencies):
  `init`, `pkg add|remove|list`, `doctor`, `build android` (staging),
  `run android`, `dev` (delegates to the dev-client package, see below)
- `templates/android/` — minimal Android host template: Kotlin activity +
  JNI bridge (`cpp/mpf_runtime.c`) into vendored LuaJIT (`third_party/luajit/`)
- `examples/hello/` — smallest possible app: entry chunk returns a string,
  host displays it

APKs are built **by the `mpf` CLI in GitHub Actions**, never on the
framework dev machine (use `--dry-run` there). Flow:
`.github/workflows/release-cli.yml` publishes the CLI binary to GitHub
Releases; `.github/workflows/build-rawkit-apk.yml` (manual) downloads that
binary and runs `mpf build android` on the `rawkit/` test app — LuaJIT
cross-compile (cached), Gradle, APK out. Caches are latest-only: each run
saves fresh keys and prunes all older `mpf-*` caches at the end.

## Install (Linux)

```sh
curl -fsSL https://github.com/Shrawan-13/mpf/releases/latest/download/mpf-linux-x86_64 -o ~/.local/bin/mpf && chmod +x ~/.local/bin/mpf
# make sure ~/.local/bin is in your PATH, then:
mpf doctor
mpf upgrade        # later: upgrade in place to the latest release
```

## Quick start (Step 1)

```sh
cargo build --release          # or build from source
export PATH="$PWD/target/release:$PATH"

mpf doctor                     # toolchain check
mpf init my-app                # or work inside examples/hello
cd my-app
mpf pkg add @mpf/dev-client --dev   # opt-in dev tooling (later step)
mpf build android --dry-run    # stage host + bundle Lua
```

An app is just:

```lua
-- main.lua  (Step 1 contract: return a string)
print("hello from LuaJIT")
return "Hello from LuaJIT — it runs."
```

## Design decisions (locked in discussion)

Full detail in [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md). The short version:

1. **LuaJIT is the framework language.** Its FFI calls C ABI directly — that
   is the bridge for every native language.
2. **One C ABI contract for all native modules**, whatever language
   (Rust `cdylib`, C/C++ shared lib, Go `c-shared`). The CLI compiles each
   module per target and bakes it into the app.
3. **Custom dev clients, via a package.** Dev behaviour (home screen,
   hot reload, logs, overlay) is **not** in the core runtime and not in
   every debug build. It is the opt-in `@mpf/dev-client` **package**,
   installed as a dev-dependency. `mpf dev` builds *your* client — your app
   + your native modules + that package — and streams Lua hot-reloads to it.
4. **Package system is foundational.** Packages can contribute Lua modules,
   native modules, Android platform glue, CLI plugins and lifecycle hooks.
   Dev-only packages are stripped from release builds.
5. **Android host first**: native Views + Yoga layout (a11y, IME, text
   input for free). Desktop hosts come later behind the same Lua/natives.
