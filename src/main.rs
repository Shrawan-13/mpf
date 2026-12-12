//! MPF CLI.
//!
//!   mpf init [name]                scaffold a project (mpf.toml + main.lua)
//!   mpf pkg add|remove|list        edit [dependencies] / [dev-dependencies]
//!   mpf doctor                     check the local toolchain
//!   mpf build android [--release] [--dry-run]
//!                                  stage the Android host, cross-compile
//!                                  LuaJIT for Android (cached), run Gradle,
//!                                  and copy the APK to .mpf/out/
//!   mpf run android                build, install via adb, launch
//!   mpf dev                        provided by the opt-in @mpf/dev-client
//!                                  package (checked here; core stays clean)
//!
//! The binary is self-contained: the Android host template and the LuaJIT
//! sources are embedded at compile time (include_dir), so a released binary
//! dropped on any machine can build apps. APK compilation is invoked by
//! end users / CI — framework development happens with `--dry-run` here.

use include_dir::{include_dir, Dir};
use std::collections::BTreeMap;
use std::env;
use std::fs;
use std::io::{BufRead, BufReader, Write};
use std::net::{TcpListener, TcpStream, UdpSocket};
use std::path::{Path, PathBuf};
use std::process::{exit, Command};
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::Duration;

const VERSION: &str = env!("CARGO_PKG_VERSION");

/// Android host template, embedded so released binaries are standalone.
static TEMPLATES: Dir<'_> = include_dir!("$CARGO_MANIFEST_DIR/templates/android");

/// Vendored LuaJIT sources (Makefile + src + dynasm), embedded likewise.
static LUAJIT: Dir<'_> = include_dir!("$CARGO_MANIFEST_DIR/third_party/luajit");

/// First-party @mpf/dev-client package, embedded in the CLI until the
/// package registry lands. Extracted into a build ONLY for dev-client
/// builds of projects that declare it under [dev-dependencies].
static DEV_CLIENT_PKG: Dir<'_> = include_dir!("$CARGO_MANIFEST_DIR/packages/dev-client");

/// Lua-side framework runtime (mpf.ui ...), bundled into every app and
/// served by the dev server under the mpf/ prefix.
static RUNTIME_LUA: Dir<'_> = include_dir!("$CARGO_MANIFEST_DIR/runtime/lua");

/// Step 1 target: single ABI / API level (matches template minSdk 26).
const ABI: &str = "arm64-v8a";
const API_LEVEL: u32 = 26;

fn main() {
    let args: Vec<String> = env::args().skip(1).collect();
    exit(run(&args));
}

fn run(args: &[String]) -> i32 {
    match args.first().map(|s| s.as_str()) {
        None | Some("--help") | Some("-h") | Some("help") => {
            print_help();
            0
        }
        Some("--version") | Some("-V") | Some("version") => {
            println!("mpf {VERSION}");
            0
        }
        Some("doctor") => cmd_doctor(),
        Some("init") => cmd_init(&args[1..]),
        Some("pkg") => cmd_pkg(&args[1..]),
        Some("build") => cmd_build(&args[1..]),
        Some("run") => cmd_run(&args[1..]),
        Some("upgrade") => cmd_upgrade(&args[1..]),
        Some("server") => cmd_server(&args[1..]),
        Some("dev") => cmd_dev(&args[1..]),
        Some(other) => {
            eprintln!("mpf: unknown command '{other}'\n");
            print_help();
            2
        }
    }
}

fn print_help() {
    println!(
        "mpf {VERSION} — LuaJIT-first cross-platform app framework\n\
         \n\
         USAGE:\n\
         \x20 mpf init [name]            create a new project\n\
         \x20 mpf pkg add <name> [--dev] [version]\n\
         \x20 mpf pkg remove <name>\n\
         \x20 mpf pkg list\n\
         \x20 mpf doctor                 check toolchain\n\
         \x20 mpf build android [--release] [--dev-client] [--dry-run]\n\
         \x20 mpf run android\n\
         \x20 mpf upgrade [--check]      upgrade this CLI to the latest release\n\
         \x20 mpf dev [--log=errors|normal|verbose]\n\
         \x20 mpf server [--port N] [--log=errors|normal|verbose]\n\
         \x20 mpf --version\n"
    );
}

// ---------- small helpers ----------

fn run_output(prog: &str, args: &[&str]) -> Option<String> {
    let out = Command::new(prog).args(args).output().ok()?;
    if out.status.success() {
        let stdout = String::from_utf8_lossy(&out.stdout).trim().to_string();
        if stdout.is_empty() {
            let err = String::from_utf8_lossy(&out.stderr).trim().to_string();
            Some(err.lines().next().unwrap_or("").to_string())
        } else {
            Some(stdout.lines().next().unwrap_or("").to_string())
        }
    } else {
        let err = String::from_utf8_lossy(&out.stderr).trim().to_string();
        if err.is_empty() {
            None
        } else {
            Some(err.lines().next().unwrap_or("").to_string())
        }
    }
}

/// Full stdout (no first-line truncation — for multi-line outputs like
/// `adb devices`, where truncating breaks device detection).
fn run_output_full(prog: &str, args: &[&str]) -> Option<String> {
    let out = Command::new(prog).args(args).output().ok()?;
    if out.status.success() {
        Some(String::from_utf8_lossy(&out.stdout).trim().to_string())
    } else {
        None
    }
}

fn find_project_root(start: &Path) -> Option<PathBuf> {
    let mut dir = Some(start.to_path_buf());
    while let Some(d) = dir {
        if d.join("mpf.toml").is_file() {
            return Some(d);
        }
        dir = d.parent().map(|p| p.to_path_buf());
    }
    None
}

fn copy_dir_recursive(src: &Path, dst: &Path) -> std::io::Result<()> {
    fs::create_dir_all(dst)?;
    for entry in fs::read_dir(src)? {
        let entry = entry?;
        let (from, to) = (entry.path(), dst.join(entry.file_name()));
        if from.is_dir() {
            copy_dir_recursive(&from, &to)?;
        } else {
            fs::copy(&from, &to)?;
        }
    }
    Ok(())
}

fn extract_embedded(dir: &Dir, dst: &Path) -> std::io::Result<()> {
    fs::create_dir_all(dst)?;
    for entry in dir.entries() {
        // include_dir subdir entry paths are relative to the root dir,
        // so join by leaf name against the current recursion destination.
        let Some(name) = entry.path().file_name() else {
            continue;
        };
        let out = dst.join(name);
        if let Some(file) = entry.as_file() {
            if let Some(parent) = out.parent() {
                fs::create_dir_all(parent)?;
            }
            fs::write(&out, file.contents())?;
        } else if let Some(sub) = entry.as_dir() {
            extract_embedded(sub, &out)?;
        }
    }
    Ok(())
}

fn template_android_dir() -> Option<PathBuf> {
    if let Ok(p) = env::var("MPF_TEMPLATE_DIR") {
        let p = PathBuf::from(p);
        if p.join("settings.gradle.kts").is_file() {
            return Some(p);
        }
    }
    let mut candidates: Vec<PathBuf> = Vec::new();
    if let Ok(exe) = env::current_exe() {
        if let Some(dir) = exe.parent() {
            candidates.push(dir.join("../templates/android"));
            candidates.push(dir.join("../../templates/android"));
            candidates.push(dir.join("../../../templates/android"));
        }
    }
    if let Ok(cwd) = env::current_dir() {
        candidates.push(cwd.join("templates/android"));
    }
    candidates
        .into_iter()
        .find(|p| p.join("settings.gradle.kts").is_file())
        .map(|p| p.canonicalize().unwrap_or(p))
}

// ---------- doctor ----------

fn cmd_doctor() -> i32 {
    let mut missing = 0;
    macro_rules! check {
        ($label:expr, $value:expr) => {
            match $value {
                Some(v) => println!("  [OK]   {}: {}", $label, v),
                None => {
                    println!("  [MISS] {}", $label);
                    missing += 1;
                }
            }
        };
    }

    println!("mpf doctor (toolchain check)\n");
    check!(
        "rustc (mpf CLI itself)",
        run_output("rustc", &["--version"])
    );
    check!("java (Android builds)", run_output("java", &["-version"]));
    check!("adb", run_output("adb", &["--version"]));
    check!(
        "make (LuaJIT cross-build)",
        run_output("make", &["--version"])
    );

    let sdk = env::var("ANDROID_HOME")
        .ok()
        .or_else(|| env::var("ANDROID_SDK_ROOT").ok());
    match &sdk {
        Some(s) if Path::new(s).is_dir() => {
            println!("  [OK]   Android SDK: {s}");
            match find_ndk_bin() {
                Ok(bin) => println!("  [OK]   Android NDK clang: {}", bin.display()),
                Err(e) => {
                    println!("  [MISS] Android NDK: {e}");
                    missing += 1;
                }
            }
        }
        _ => {
            println!("  [MISS] Android SDK (set ANDROID_HOME)");
            missing += 1;
        }
    }
    check!(
        "luajit (host, optional — runtime is vendored)",
        run_output("luajit", &["-v"])
    );
    check!(
        "android host template (embedded)",
        Some(format!("{} entries embedded", TEMPLATES.entries().len()))
    );

    println!("\nnote: APK compilation is run by `mpf build android` on the");
    println!("      user's machine / CI; the framework is developed with --dry-run.");
    if missing == 0 {
        println!("\nall required tools present. ready to build.");
        0
    } else {
        println!("\n{missing} required item(s) missing. fix the [MISS] lines above.");
        1
    }
}

// ---------- init ----------

fn cmd_init(args: &[String]) -> i32 {
    let cwd = env::current_dir().expect("cwd");
    let dir: PathBuf = match args.first() {
        Some(name) => cwd.join(name),
        None => cwd.clone(),
    };
    if dir.join("mpf.toml").is_file() {
        eprintln!(
            "mpf: {} already contains mpf.toml — nothing to do",
            dir.display()
        );
        return 1;
    }
    let name = dir
        .file_name()
        .map(|s| s.to_string_lossy().into_owned())
        .unwrap_or_else(|| "my-app".to_string());

    if let Err(e) = fs::create_dir_all(dir.join("native")) {
        eprintln!("mpf: cannot create {}: {e}", dir.display());
        return 1;
    }
    let manifest = format!(
        "[app]\nname = \"{name}\"\nid = \"dev.mpf.{name}\"\nentry = \"main.lua\"\nversion = \"0.1.0\"\n\n[dependencies]\n"
    );
    let main_lua = "-- MPF app entry. Step 1 contract: return a string to display.\n\
                    print(\"hello from LuaJIT\")\n\n\
                    return \"Hello from LuaJIT — it runs.\"\n";
    let _ = fs::write(dir.join("mpf.toml"), manifest);
    let _ = fs::write(dir.join("main.lua"), main_lua);
    let _ = fs::write(dir.join("native/.gitkeep"), "");

    println!("created MPF project in {}", dir.display());
    println!("next:");
    println!("  mpf build android   # build an APK (needs Android SDK/NDK)");
    println!("  mpf doctor          # check your toolchain");
    0
}

// ---------- manifest (mpf.toml) ----------

fn toml_line_key(line: &str) -> Option<String> {
    let t = line.trim();
    if t.is_empty() || t.starts_with('#') || t.starts_with('[') {
        return None;
    }
    if let Some(rest) = t.strip_prefix('"') {
        let end = rest.find('"')?;
        return Some(rest[..end].to_string());
    }
    let eq = t.find('=')?;
    Some(t[..eq].trim().to_string())
}

fn section_of(line: &str) -> Option<String> {
    let t = line.trim();
    if t.starts_with('[') && t.ends_with(']') {
        Some(t[1..t.len() - 1].trim().to_string())
    } else {
        None
    }
}

/// Value of a string key in a toml section (simple, sufficient for [app]).
fn toml_value(text: &str, section: &str, key: &str) -> Option<String> {
    let mut cur = String::new();
    for line in text.lines() {
        if let Some(s) = section_of(line) {
            cur = s;
            continue;
        }
        if cur == section && toml_line_key(line).as_deref() == Some(key) {
            let v = line.splitn(2, '=').nth(1)?.trim();
            return Some(v.trim_matches('"').to_string());
        }
    }
    None
}

struct AppInfo {
    name: String,
    id: String,
}

fn app_info(root: &Path) -> AppInfo {
    let text = fs::read_to_string(root.join("mpf.toml")).unwrap_or_default();
    let name = toml_value(&text, "app", "name").unwrap_or_else(|| "mpf-app".to_string());
    let id = toml_value(&text, "app", "id")
        .unwrap_or_else(|| format!("dev.mpf.{}", name.replace('-', "_")));
    AppInfo { name, id }
}

struct Manifest {
    path: PathBuf,
    text: String,
}

impl Manifest {
    fn load(root: &Path) -> Option<Self> {
        let path = root.join("mpf.toml");
        let text = fs::read_to_string(&path).ok()?;
        Some(Self { path, text })
    }
    fn save(&self) -> i32 {
        match fs::write(&self.path, &self.text) {
            Ok(()) => 0,
            Err(e) => {
                eprintln!("mpf: cannot write {}: {e}", self.path.display());
                1
            }
        }
    }
    fn entries(&self) -> Vec<(String, String)> {
        let mut out = Vec::new();
        let mut section = String::new();
        for line in self.text.lines() {
            if let Some(s) = section_of(line) {
                section = s;
                continue;
            }
            if section == "dependencies" || section == "dev-dependencies" {
                if let Some(k) = toml_line_key(line) {
                    out.push((section.clone(), k));
                }
            }
        }
        out
    }
    fn has_dev_client(&self) -> bool {
        self.entries()
            .iter()
            .any(|(s, k)| s == "dev-dependencies" && k.contains("dev-client"))
    }
    fn add(&mut self, section: &str, name: &str, version: &str) {
        let newline = format!("\"{name}\" = \"{version}\"");
        let mut lines: Vec<String> = self.text.lines().map(|s| s.to_string()).collect();
        let mut cur = String::new();
        let mut insert_at: Option<usize> = None;
        for (i, line) in lines.iter().enumerate() {
            if let Some(s) = section_of(line) {
                if cur == section && insert_at.is_none() {
                    insert_at = Some(i);
                }
                cur = s;
                continue;
            }
            if cur == section && toml_line_key(line).as_deref() == Some(name) {
                lines[i] = newline;
                self.text = lines.join("\n") + "\n";
                return;
            }
        }
        header_or_append(&mut lines, section, &newline, insert_at);
        self.text = lines.join("\n") + "\n";
    }
    fn remove(&mut self, name: &str) {
        let mut cur = String::new();
        let mut lines: Vec<String> = Vec::new();
        for line in self.text.lines() {
            if let Some(s) = section_of(line) {
                cur = s;
                lines.push(line.to_string());
                continue;
            }
            if (cur == "dependencies" || cur == "dev-dependencies")
                && toml_line_key(line).as_deref() == Some(name)
            {
                continue;
            }
            lines.push(line.to_string());
        }
        self.text = lines.join("\n") + "\n";
    }
}

fn header_or_append(
    lines: &mut Vec<String>,
    section: &str,
    newline: &str,
    insert_at: Option<usize>,
) {
    if let Some(mut at) = insert_at {
        while at > 0 && lines[at - 1].trim().is_empty() {
            at -= 1;
        }
        lines.insert(at, newline.to_string());
        return;
    }
    let has_section = lines
        .iter()
        .any(|l| section_of(l).as_deref() == Some(section));
    if has_section {
        lines.push(newline.to_string());
    } else {
        if lines.last().map(|l| !l.trim().is_empty()).unwrap_or(false) {
            lines.push(String::new());
        }
        lines.push(format!("[{section}]"));
        lines.push(newline.to_string());
    }
}

fn project_manifest() -> Option<(PathBuf, Manifest)> {
    let cwd = env::current_dir().ok()?;
    let root = find_project_root(&cwd)?;
    let m = Manifest::load(&root)?;
    Some((root, m))
}

fn cmd_pkg(args: &[String]) -> i32 {
    match args.first().map(|s| s.as_str()) {
        Some("list") => {
            let Some((_, m)) = project_manifest() else {
                eprintln!("mpf: no mpf.toml found (run inside a project)");
                return 1;
            };
            let entries = m.entries();
            if entries.is_empty() {
                println!("no dependencies declared in mpf.toml");
            } else {
                for (section, key) in &entries {
                    println!("[{section}] {key}");
                }
            }
            0
        }
        Some("add") => {
            let name = match args.get(1) {
                Some(n) => n.clone(),
                None => {
                    eprintln!("usage: mpf pkg add <name> [--dev] [version]");
                    return 2;
                }
            };
            let mut dev = false;
            let mut version = "*".to_string();
            for a in &args[2..] {
                if a == "--dev" {
                    dev = true;
                } else {
                    version = a.clone();
                }
            }
            let Some((_, mut m)) = project_manifest() else {
                eprintln!("mpf: no mpf.toml found (run inside a project)");
                return 1;
            };
            let section = if dev {
                "dev-dependencies"
            } else {
                "dependencies"
            };
            m.add(section, &name, &version);
            let code = m.save();
            if code == 0 {
                println!("added {name} = \"{version}\" to [{section}] in mpf.toml");
                println!("note: registry resolution/download lands with the package system;");
                println!("      for now this records the dependency in the manifest only.");
            }
            code
        }
        Some("remove") => {
            let name = match args.get(1) {
                Some(n) => n.clone(),
                None => {
                    eprintln!("usage: mpf pkg remove <name>");
                    return 2;
                }
            };
            let Some((_, mut m)) = project_manifest() else {
                eprintln!("mpf: no mpf.toml found (run inside a project)");
                return 1;
            };
            m.remove(&name);
            let code = m.save();
            if code == 0 {
                println!("removed {name} from mpf.toml");
            }
            code
        }
        _ => {
            eprintln!("usage: mpf pkg <add|remove|list>");
            2
        }
    }
}

// ---------- Android build ----------

fn cache_base(root: &Path) -> PathBuf {
    env::var("MPF_CACHE_DIR")
        .map(PathBuf::from)
        .unwrap_or_else(|_| root.join(".mpf/cache"))
}

fn fnv_hash_dir(dir: &Dir, state: &mut u64) {
    fn mix(state: &mut u64, bytes: &[u8]) {
        for &b in bytes {
            *state ^= b as u64;
            *state = state.wrapping_mul(0x100_0000_01b3);
        }
    }
    for entry in dir.entries() {
        mix(state, entry.path().to_string_lossy().as_bytes());
        if let Some(f) = entry.as_file() {
            mix(state, f.contents());
        } else if let Some(sub) = entry.as_dir() {
            fnv_hash_dir(sub, state);
        }
    }
}

fn find_ndk_bin() -> Result<PathBuf, String> {
    let mut roots: Vec<PathBuf> = Vec::new();
    if let Ok(p) = env::var("ANDROID_NDK_HOME") {
        roots.push(PathBuf::from(p));
    }
    if let Ok(s) = env::var("ANDROID_HOME").or_else(|_| env::var("ANDROID_SDK_ROOT")) {
        let sdk = PathBuf::from(s);
        roots.push(sdk.join("ndk-bundle"));
        if let Ok(rd) = fs::read_dir(sdk.join("ndk")) {
            let mut versions: Vec<PathBuf> = rd.filter_map(|e| e.ok()).map(|e| e.path()).collect();
            versions.sort_by(|a, b| b.cmp(a));
            roots.extend(versions);
        }
    }
    for ndk in &roots {
        let prebuilt = ndk.join("toolchains/llvm/prebuilt");
        if let Ok(rd) = fs::read_dir(&prebuilt) {
            for host in rd.filter_map(|e| e.ok()).map(|e| e.path()) {
                let bin = host.join("bin");
                if bin
                    .join(format!("aarch64-linux-android{API_LEVEL}-clang"))
                    .is_file()
                {
                    return Ok(bin);
                }
            }
        }
    }
    Err("no NDK with aarch64 clang found (set ANDROID_HOME / ANDROID_NDK_HOME)".to_string())
}

/// Cross-compile LuaJIT for arm64-v8a (API 26), using the upstream recipe.
/// Cached under <cache>/luajit/<hash>-arm64v8a-api<api>/ as libluajit.a +
/// include/: a warm cache makes repeat builds skip compilation entirely.
fn ensure_luajit(root: &Path) -> Result<(PathBuf, PathBuf), String> {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    fnv_hash_dir(&LUAJIT, &mut hash);
    let key = format!("{hash:016x}-arm64v8a-api{API_LEVEL}");
    let dir = cache_base(root).join("luajit").join(&key);
    let lib = dir.join("libluajit.a");
    let inc = dir.join("include");
    if lib.is_file() && inc.join("lua.h").is_file() {
        println!("luajit: cache hit ({key})");
        return Ok((lib, inc));
    }

    let bin = find_ndk_bin()?;
    let clang = bin.join(format!("aarch64-linux-android{API_LEVEL}-clang"));
    let cross = bin.join("aarch64-linux-android-");
    let work = dir.with_extension("work");
    if work.exists() {
        let _ = fs::remove_dir_all(&work);
    }
    extract_embedded(&LUAJIT, &work).map_err(|e| format!("extract luajit: {e}"))?;

    println!("luajit: cross-compiling for {ABI} (api {API_LEVEL}) ...");
    let out = Command::new("make")
        .arg("-C")
        .arg(work.join("src"))
        .arg(format!("CROSS={}", cross.display()))
        .arg(format!("STATIC_CC={}", clang.display()))
        .arg(format!("DYNAMIC_CC={} -fPIC", clang.display()))
        .arg(format!("TARGET_LD={}", clang.display()))
        .arg(format!("TARGET_AR={} rcus", bin.join("llvm-ar").display()))
        .arg(format!("TARGET_STRIP={}", bin.join("llvm-strip").display()))
        .output()
        .map_err(|e| format!("run make: {e}"))?;
    if !out.status.success() {
        let tail = |b: &[u8]| {
            let s = String::from_utf8_lossy(b);
            s.lines()
                .rev()
                .take(15)
                .collect::<Vec<_>>()
                .into_iter()
                .rev()
                .collect::<Vec<_>>()
                .join("\n")
        };
        return Err(format!(
            "luajit build failed:\n{}\n{}",
            tail(&out.stdout),
            tail(&out.stderr)
        ));
    }

    fs::create_dir_all(&inc).map_err(|e| e.to_string())?;
    fs::copy(work.join("src/libluajit.a"), &lib).map_err(|e| format!("copy libluajit.a: {e}"))?;
    // Headers include the ones generated by buildvm during the build.
    for entry in fs::read_dir(work.join("src")).map_err(|e| e.to_string())? {
        let entry = entry.map_err(|e| e.to_string())?;
        let p = entry.path();
        if p.extension().map(|e| e == "h").unwrap_or(false) {
            fs::copy(&p, inc.join(entry.file_name())).map_err(|e| e.to_string())?;
        }
    }
    let _ = fs::remove_dir_all(&work);
    println!("luajit: built and cached ({key})");
    Ok((lib, inc))
}

fn patch_staged(staged: &Path, info: &AppInfo) -> Result<(), String> {
    let gradle = staged.join("app/build.gradle.kts");
    let text = fs::read_to_string(&gradle).map_err(|e| e.to_string())?;
    let patched = text.replace(
        "applicationId = \"dev.mpf.host\"",
        &format!("applicationId = \"{}\"", info.id),
    );
    fs::write(&gradle, patched).map_err(|e| e.to_string())?;

    let manifest = staged.join("app/src/main/AndroidManifest.xml");
    let text = fs::read_to_string(&manifest).map_err(|e| e.to_string())?;
    let patched = text.replace(
        "android:label=\"MPF\"",
        &format!("android:label=\"{}\"", info.name),
    );
    fs::write(&manifest, patched).map_err(|e| e.to_string())?;
    Ok(())
}

fn stage_android(root: &Path) -> Result<PathBuf, String> {
    let build_dir = root.join(".mpf/build/android");
    if build_dir.exists() {
        fs::remove_dir_all(&build_dir).map_err(|e| e.to_string())?;
    }
    // Embedded template first (released binaries), filesystem fallback (dev).
    if !TEMPLATES.entries().is_empty() {
        extract_embedded(&TEMPLATES, &build_dir)
            .map_err(|e| format!("extract embedded template: {e}"))?;
    } else {
        let template = template_android_dir()
            .ok_or("could not find templates/android (set MPF_TEMPLATE_DIR)")?;
        copy_dir_recursive(&template, &build_dir).map_err(|e| e.to_string())?;
    }
    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let gradlew = build_dir.join("gradlew");
        if gradlew.is_file() {
            let _ = fs::set_permissions(&gradlew, fs::Permissions::from_mode(0o755));
        }
    }

    let info = app_info(root);
    patch_staged(&build_dir, &info)?;

    // Copy the project's Lua sources into assets/, preserving relative
    // paths (skip hidden dirs and native/).
    let assets = build_dir.join("app/src/main/assets");
    fn walk(base: &Path, dir: &Path, assets: &Path, count: &mut usize) -> Result<(), String> {
        for entry in fs::read_dir(dir).map_err(|e| e.to_string())? {
            let entry = entry.map_err(|e| e.to_string())?;
            let path = entry.path();
            let name = entry.file_name().to_string_lossy().into_owned();
            if path.is_dir() {
                if name.starts_with('.') || name == "native" {
                    continue;
                }
                walk(base, &path, assets, count)?;
            } else if path.extension().map(|e| e == "lua").unwrap_or(false) {
                let rel = path.strip_prefix(base).unwrap_or(&path);
                let dst = assets.join(rel);
                if let Some(parent) = dst.parent() {
                    let _ = fs::create_dir_all(parent);
                }
                fs::copy(&path, &dst).map_err(|e| e.to_string())?;
                *count += 1;
            }
        }
        Ok(())
    }
    let mut lua_count = 0usize;
    walk(root, root, &assets, &mut lua_count)?;
    // framework runtime lua (mpf/*) ships inside every app
    extract_embedded(&RUNTIME_LUA, &assets).map_err(|e| format!("extract runtime lua: {e}"))?;
    println!("staged Android host -> {}", build_dir.display());
    println!(
        "bundled {lua_count} .lua file(s) into assets/ (app {} / {})",
        info.name, info.id
    );
    Ok(build_dir)
}

/// Apply the @mpf/dev-client package to a staged host: copy its Kotlin
/// sources in, drop the dev-client.flag asset (MainActivity delegates to
/// the package activity when present), and merge INTERNET permission +
/// the activity declaration into the manifest. Only ever called for
/// dev-client builds of projects that declare the package.
fn apply_dev_client(staged: &Path) -> Result<(), String> {
    let src_dir = DEV_CLIENT_PKG
        .get_dir("android")
        .ok_or("embedded @mpf/dev-client package is missing its android/ sources")?;
    let dest = staged.join("app/src/main/java/dev/mpf/devclient");
    extract_embedded(src_dir, &dest).map_err(|e| format!("extract dev-client sources: {e}"))?;

    let assets = staged.join("app/src/main/assets");
    fs::create_dir_all(&assets).map_err(|e| e.to_string())?;
    fs::write(assets.join("dev-client.flag"), "mpf dev-client\n").map_err(|e| e.to_string())?;

    let manifest_path = staged.join("app/src/main/AndroidManifest.xml");
    let text = fs::read_to_string(&manifest_path).map_err(|e| e.to_string())?;
    let mut text = text.replace(
        "<application\n",
        "<uses-permission android:name=\"android.permission.INTERNET\" />\n    <uses-permission android:name=\"android.permission.CAMERA\" />\n    <uses-feature android:name=\"android.hardware.camera\" android:required=\"false\" />\n\n    <application\n",
    );
    let activity = "        <activity\n            android:name=\"dev.mpf.devclient.DevClientActivity\"\n            android:exported=\"false\" />\n        <activity\n            android:name=\"dev.mpf.devclient.QrScannerActivity\"\n            android:exported=\"false\" />\n    </application>";
    text = text.replace("</application>", activity);
    fs::write(&manifest_path, text).map_err(|e| e.to_string())?;

    // QR decoding dependency, dev-client builds only.
    let gradle_path = staged.join("app/build.gradle.kts");
    let gradle = fs::read_to_string(&gradle_path).map_err(|e| e.to_string())?;
    if !gradle.contains("com.google.zxing") {
        let patched = gradle.replacen(
            "dependencies {\n",
            "dependencies {\n    implementation(\"com.google.zxing:core:3.5.3\")\n",
            1,
        );
        fs::write(&gradle_path, patched).map_err(|e| e.to_string())?;
    }
    println!("dev-client: @mpf/dev-client package applied to staged host");
    Ok(())
}

fn install_and_launch(apk: &Path, app_id: &str) -> Result<(), String> {
    let Some(out) = run_output_full("adb", &["devices"]) else {
        return Err("adb not found — run `mpf doctor`".to_string());
    };
    if !out.lines().any(|l| l.ends_with("\tdevice")) {
        return Err("no connected Android device/emulator (adb devices)".to_string());
    }
    let status = Command::new("adb")
        .args(["install", "-r"])
        .arg(apk)
        .status()
        .map_err(|e| format!("adb install: {e}"))?;
    if !status.success() {
        return Err("adb install failed".to_string());
    }
    let activity = format!("{app_id}/dev.mpf.host.MainActivity");
    let status = Command::new("adb")
        .args(["shell", "am", "start", "-n", &activity])
        .status()
        .map_err(|e| format!("adb launch: {e}"))?;
    if !status.success() {
        return Err(format!("could not launch {activity}"));
    }
    Ok(())
}

fn require_dev_client(m: &Manifest) -> Result<(), String> {
    if m.has_dev_client() {
        Ok(())
    } else {
        Err("@mpf/dev-client is not in [dev-dependencies]. install it with:\n  mpf pkg add @mpf/dev-client --dev\nthen re-run."
            .to_string())
    }
}

fn run_gradle(staged: &Path, release: bool, lib: &Path, inc: &Path) -> Result<(), String> {
    let task = if release {
        ":app:assembleRelease"
    } else {
        ":app:assembleDebug"
    };
    let gradlew = staged.join(if cfg!(windows) {
        "gradlew.bat"
    } else {
        "gradlew"
    });
    println!("gradle: {task} ...");
    let status = Command::new(&gradlew)
        .arg(task)
        .arg(format!("-PmpfLuajitLib={}", lib.display()))
        .arg(format!("-PmpfLuajitSrc={}", inc.display()))
        .current_dir(staged)
        .status()
        .map_err(|e| format!("run gradlew: {e}"))?;
    if !status.success() {
        return Err(format!("gradle failed with status {status}"));
    }
    Ok(())
}

fn build_android_full(root: &Path, release: bool, dev_client: bool) -> Result<PathBuf, String> {
    let staged = stage_android(root)?;
    if dev_client {
        apply_dev_client(&staged)?;
    }
    let (lib, inc) = ensure_luajit(root)?;
    run_gradle(&staged, release, &lib, &inc)?;

    let (variant, apk_name) = if release {
        ("release", "app-release-unsigned.apk")
    } else {
        ("debug", "app-debug.apk")
    };
    let built = staged
        .join("app/build/outputs/apk")
        .join(variant)
        .join(apk_name);
    if !built.is_file() {
        return Err(format!("expected APK not found at {}", built.display()));
    }
    let info = app_info(root);
    let out_dir = root.join(".mpf/out");
    fs::create_dir_all(&out_dir).map_err(|e| e.to_string())?;
    let out = out_dir.join(format!("{}-{}.apk", info.name, variant));
    fs::copy(&built, &out).map_err(|e| format!("copy APK: {e}"))?;
    println!("apk: {}", out.display());
    Ok(out)
}

fn cmd_build(args: &[String]) -> i32 {
    if args.first().map(|s| s.as_str()) != Some("android") {
        eprintln!("usage: mpf build android [--release] [--dev-client] [--dry-run]");
        return 2;
    }
    let dry_run = args.iter().any(|a| a == "--dry-run");
    let release = args.iter().any(|a| a == "--release");
    let dev_client = args.iter().any(|a| a == "--dev-client");
    let Some((root, manifest)) = project_manifest() else {
        eprintln!("mpf: no mpf.toml found (run inside a project)");
        return 1;
    };
    if dev_client {
        if let Err(e) = require_dev_client(&manifest) {
            eprintln!("mpf: {e}");
            return 1;
        }
    }
    if dry_run {
        let staged = match stage_android(&root) {
            Ok(p) => p,
            Err(e) => {
                eprintln!("mpf: build failed: {e}");
                return 1;
            }
        };
        if dev_client {
            if let Err(e) = apply_dev_client(&staged) {
                eprintln!("mpf: build failed: {e}");
                return 1;
            }
        }
        println!("\n--dry-run: staging only, no LuaJIT/Gradle compile.");
        return 0;
    }
    match build_android_full(&root, release, dev_client) {
        Ok(_) => 0,
        Err(e) => {
            eprintln!("mpf: build failed: {e}");
            1
        }
    }
}

fn cmd_run(args: &[String]) -> i32 {
    if args.first().map(|s| s.as_str()) != Some("android") {
        eprintln!("usage: mpf run android [--dev-client]");
        return 2;
    }
    let dev_client = args.iter().any(|a| a == "--dev-client");
    let Some((root, manifest)) = project_manifest() else {
        eprintln!("mpf: no mpf.toml found (run inside a project)");
        return 1;
    };
    if dev_client {
        if let Err(e) = require_dev_client(&manifest) {
            eprintln!("mpf: {e}");
            return 1;
        }
    }
    let apk = match build_android_full(&root, false, dev_client) {
        Ok(p) => p,
        Err(e) => {
            eprintln!("mpf: build failed: {e}");
            return 1;
        }
    };
    let info = app_info(&root);
    match install_and_launch(&apk, &info.id) {
        Ok(()) => 0,
        Err(e) => {
            eprintln!("mpf: {e}");
            1
        }
    }
}

// ---------- upgrade (self-update from GitHub Releases) ----------

const RELEASE_REPO: &str = "Shrawan-13/mpf";

fn platform_asset_name() -> Option<&'static str> {
    match (env::consts::OS, env::consts::ARCH) {
        ("linux", "x86_64") => Some("mpf-linux-x86_64"),
        ("linux", "aarch64") => Some("mpf-linux-aarch64"),
        ("macos", "aarch64") => Some("mpf-macos-aarch64"),
        ("macos", "x86_64") => Some("mpf-macos-x86_64"),
        ("windows", "x86_64") => Some("mpf-windows-x86_64.exe"),
        _ => None,
    }
}

/// Fetch a URL as text via curl, falling back to wget (std-only CLI has no TLS stack).
fn fetch_text(url: &str, headers: &[&str]) -> Result<String, String> {
    let mut cmd = Command::new("curl");
    cmd.args(["-fsSL", "--max-time", "30"]);
    for h in headers {
        cmd.args(["-H", h]);
    }
    cmd.arg(url);
    match cmd.output() {
        Ok(out) if out.status.success() => {
            return Ok(String::from_utf8_lossy(&out.stdout).into_owned())
        }
        _ => {}
    }
    let mut cmd = Command::new("wget");
    cmd.args(["-qO-", "--timeout=30"]);
    for h in headers {
        cmd.args([format!("--header={h}").as_str()]);
    }
    cmd.arg(url);
    match cmd.output() {
        Ok(out) if out.status.success() => Ok(String::from_utf8_lossy(&out.stdout).into_owned()),
        _ => Err(format!(
            "could not fetch {url} (need curl or wget, and network)"
        )),
    }
}

fn download_to(url: &str, dest: &Path) -> Result<(), String> {
    let status = Command::new("curl")
        .args(["-fsSL", "--max-time", "600", "-o"])
        .arg(dest)
        .arg(url)
        .status();
    if matches!(status, Ok(s) if s.success()) {
        return Ok(());
    }
    let status = Command::new("wget").arg("-qO").arg(dest).arg(url).status();
    match status {
        Ok(s) if s.success() => Ok(()),
        _ => Err(format!("download failed: {url}")),
    }
}

/// First JSON string value for `key` in `json` (tiny parser; GitHub API shape is stable).
fn json_string_value(json: &str, key: &str) -> Option<String> {
    let needle = format!("\"{key}\"");
    let at = json.find(&needle)?;
    let rest = &json[at + needle.len()..];
    let colon = rest.find(':')?;
    let rest = rest[colon + 1..].trim_start();
    let rest = rest.strip_prefix('"')?;
    let end = rest.find('"')?;
    Some(rest[..end].to_string())
}

fn asset_download_url(json: &str, asset: &str) -> Option<String> {
    let at = json.find(&format!("\"{asset}\""))?;
    json_string_value(&json[at..], "browser_download_url")
}

fn parse_version(v: &str) -> Vec<u64> {
    v.trim_start_matches('v')
        .split(|c: char| c == '.' || c == '-' || c == '+')
        .map(|part| {
            let digits: String = part.chars().take_while(|c| c.is_ascii_digit()).collect();
            digits.parse().unwrap_or(0)
        })
        .collect()
}

/// -1 / 0 / 1 comparing dotted versions (missing parts count as 0).
fn compare_versions(a: &str, b: &str) -> i32 {
    let (pa, pb) = (parse_version(a), parse_version(b));
    for i in 0..pa.len().max(pb.len()) {
        let (x, y) = (
            pa.get(i).copied().unwrap_or(0),
            pb.get(i).copied().unwrap_or(0),
        );
        if x != y {
            return if x < y { -1 } else { 1 };
        }
    }
    0
}

fn sha256_of_file(path: &Path) -> Option<String> {
    for (prog, args) in [
        ("sha256sum", vec![]),
        ("shasum", vec!["-a", "256"]),
        ("openssl", vec!["dgst", "-sha256", "-r"]),
    ] {
        if let Ok(out) = Command::new(prog).args(&args).arg(path).output() {
            if out.status.success() {
                let text = String::from_utf8_lossy(&out.stdout);
                let first = text.split_whitespace().next().unwrap_or("");
                if first.len() == 64 && first.chars().all(|c| c.is_ascii_hexdigit()) {
                    return Some(first.to_lowercase());
                }
            }
        }
    }
    None
}

fn cmd_upgrade(args: &[String]) -> i32 {
    let check_only = args.iter().any(|a| a == "--check");
    let force = args.iter().any(|a| a == "--force");

    let api = format!("https://api.github.com/repos/{RELEASE_REPO}/releases/latest");
    let json = match fetch_text(
        &api,
        &[
            "Accept: application/vnd.github+json",
            &format!("User-Agent: mpf-cli/{VERSION}"),
        ],
    ) {
        Ok(j) => j,
        Err(e) => {
            eprintln!("mpf upgrade: {e}");
            return 1;
        }
    };
    let Some(tag) = json_string_value(&json, "tag_name") else {
        eprintln!("mpf upgrade: could not parse latest release from GitHub");
        return 1;
    };
    let latest = tag.trim_start_matches('v').to_string();
    let newer = compare_versions(&latest, VERSION) > 0;

    if !newer && !force {
        println!("mpf {VERSION} is already the latest ({}).", tag);
        return 0;
    }
    if check_only {
        if newer {
            println!("update available: {VERSION} -> {latest} (run `mpf upgrade`)");
        } else {
            println!("mpf {VERSION} is the latest version.");
        }
        return 0;
    }
    if !newer {
        println!("--force: reinstalling mpf {VERSION} ...");
    } else {
        println!("upgrading mpf {VERSION} -> {latest} ...");
    }

    let Some(asset) = platform_asset_name() else {
        eprintln!(
            "mpf upgrade: no binary asset for {}/{} yet (published: linux x86_64)",
            env::consts::OS,
            env::consts::ARCH
        );
        return 1;
    };
    let Some(url) = asset_download_url(&json, asset) else {
        eprintln!("mpf upgrade: release {tag} has no asset named {asset}");
        return 1;
    };

    let exe = match env::current_exe().and_then(|p| p.canonicalize()) {
        Ok(p) => p,
        Err(e) => {
            eprintln!("mpf upgrade: cannot locate current executable: {e}");
            return 1;
        }
    };
    let tmp = exe.with_file_name(format!(".mpf-upgrade-{}-{}", std::process::id(), latest));
    if let Err(e) = download_to(&url, &tmp) {
        eprintln!("mpf upgrade: {e}");
        let _ = fs::remove_file(&tmp);
        return 1;
    }

    // Verify sha256 if the release ships a checksum asset and a tool exists.
    if let Some(sum_url) = asset_download_url(&json, &format!("{asset}.sha256")) {
        match fetch_text(&sum_url, &[]) {
            Ok(text) => {
                let expected = text.split_whitespace().next().unwrap_or("").to_lowercase();
                match sha256_of_file(&tmp) {
                    Some(actual) if actual == expected => {
                        println!("checksum OK ({expected:.16}...)");
                    }
                    Some(actual) => {
                        eprintln!("mpf upgrade: CHECKSUM MISMATCH (expected {expected}, got {actual}); aborting");
                        let _ = fs::remove_file(&tmp);
                        return 1;
                    }
                    None => {
                        eprintln!(
                            "mpf upgrade: warning: no sha256 tool found, skipping verification"
                        );
                    }
                }
            }
            Err(_) => eprintln!("mpf upgrade: warning: could not fetch checksum asset"),
        }
    }

    #[cfg(unix)]
    {
        use std::os::unix::fs::PermissionsExt;
        let _ = fs::set_permissions(&tmp, fs::Permissions::from_mode(0o755));
    }
    // Same-directory rename: atomic on unix, replaces the running binary.
    if let Err(e) = fs::rename(&tmp, &exe) {
        eprintln!("mpf upgrade: could not replace {}: {e}", exe.display());
        let _ = fs::remove_file(&tmp);
        return 1;
    }
    println!("mpf upgraded to {latest}. run `mpf --version` to confirm.");
    0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn version_compare() {
        assert_eq!(compare_versions("0.2.0", "0.1.3"), 1);
        assert_eq!(compare_versions("0.1.3", "v0.1.3"), 0);
        assert_eq!(compare_versions("1.0", "1.0.0"), 0);
        assert_eq!(compare_versions("0.9.9", "0.10.0"), -1);
    }

    #[test]
    fn json_parse() {
        let j = r#"{"tag_name":"v1.2.3","assets":[{"name":"mpf-linux-x86_64","browser_download_url":"https://example.com/mpf-linux-x86_64"}]}"#;
        assert_eq!(json_string_value(j, "tag_name").unwrap(), "v1.2.3");
        assert_eq!(
            asset_download_url(j, "mpf-linux-x86_64").unwrap(),
            "https://example.com/mpf-linux-x86_64"
        );
    }
}

// ---------- dev server (@mpf/dev-client package behaviour, gated) ----------
//
// Protocol v1: newline-delimited JSON over TCP (see
// packages/dev-client/android/DevClientActivity.kt for the client side).
// The server only ever serves projects that declare @mpf/dev-client.

const DEV_DEFAULT_PORT: u16 = 8765;

/// Dev-server log verbosity. Default Normal: device logs + errors, no
/// bundle spam. Errors: only errors. Verbose: everything incl. bundles.
#[derive(Clone, Copy, PartialEq)]
enum LogMode {
    Errors,
    Normal,
    Verbose,
}

fn parse_log_value(v: &str) -> LogMode {
    match v {
        "errors" | "error" => LogMode::Errors,
        "verbose" | "debug" => LogMode::Verbose,
        _ => LogMode::Normal,
    }
}

fn parse_log_mode(args: &[String]) -> LogMode {
    let mut mode = LogMode::Normal;
    let mut i = 0;
    while i < args.len() {
        let a = &args[i];
        if a == "--verbose" {
            mode = LogMode::Verbose;
        } else if a == "--quiet" {
            mode = LogMode::Errors;
        } else if a == "--log" {
            if let Some(v) = args.get(i + 1) {
                mode = parse_log_value(v);
                i += 1;
            }
        } else if let Some(v) = a.strip_prefix("--log=") {
            mode = parse_log_value(v);
        }
        i += 1;
    }
    mode
}

fn log_enabled(mode: LogMode, level: &str) -> bool {
    match mode {
        LogMode::Errors => level == "error",
        LogMode::Normal => level != "debug",
        LogMode::Verbose => true,
    }
}

fn log_mode_name(mode: LogMode) -> &'static str {
    match mode {
        LogMode::Errors => "errors",
        LogMode::Normal => "normal",
        LogMode::Verbose => "verbose",
    }
}

/// Embedded runtime lua files keyed by bundle path ("mpf/ui.lua", ...).
fn embedded_runtime_files() -> BTreeMap<String, String> {
    fn walk(dir: &Dir, prefix: &str, out: &mut BTreeMap<String, String>) {
        for entry in dir.entries() {
            let Some(name) = entry.path().file_name() else {
                continue;
            };
            let rel = if prefix.is_empty() {
                name.to_string_lossy().into_owned()
            } else {
                format!("{prefix}/{}", name.to_string_lossy())
            };
            if let Some(f) = entry.as_file() {
                out.insert(rel, String::from_utf8_lossy(f.contents()).into_owned());
            } else if let Some(d) = entry.as_dir() {
                walk(d, &rel, out);
            }
        }
    }
    let mut out = BTreeMap::new();
    walk(&RUNTIME_LUA, "", &mut out);
    out
}

fn collect_lua_files(root: &Path) -> BTreeMap<String, String> {
    fn walk(base: &Path, dir: &Path, out: &mut BTreeMap<String, String>) {
        let Ok(rd) = fs::read_dir(dir) else { return };
        for entry in rd.filter_map(|e| e.ok()) {
            let path = entry.path();
            let name = entry.file_name().to_string_lossy().into_owned();
            if path.is_dir() {
                if name.starts_with('.') || name == "native" || name == "target" {
                    continue;
                }
                walk(base, &path, out);
            } else if path.extension().map(|e| e == "lua").unwrap_or(false) {
                if let Ok(rel) = path.strip_prefix(base) {
                    let rel = rel.to_string_lossy().replace('\\', "/");
                    let text = fs::read(&path)
                        .map(|b| String::from_utf8_lossy(&b).into_owned())
                        .unwrap_or_default();
                    out.insert(rel, text);
                }
            }
        }
    }
    // runtime files first (mpf/*), user files overlay/extend them
    let mut out = embedded_runtime_files();
    walk(root, root, &mut out);
    out
}

fn json_escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len() + 8);
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out
}

fn files_json(files: &BTreeMap<String, String>) -> String {
    let parts: Vec<String> = files
        .iter()
        .map(|(k, v)| format!("\"{}\":\"{}\"", json_escape(k), json_escape(v)))
        .collect();
    format!("{{{}}}", parts.join(","))
}

fn bundle_message(
    kind: &str,
    bundle_id: u64,
    entry: &str,
    files: &BTreeMap<String, String>,
    deleted: &[String],
    app_name: &str,
    app_id: &str,
) -> String {
    let deleted_json: Vec<String> = deleted
        .iter()
        .map(|d| format!("\"{}\"", json_escape(d)))
        .collect();
    format!(
        "{{\"type\":\"{kind}\",\"bundleId\":{bundle_id},\"appName\":\"{}\",\"appId\":\"{}\",\"entry\":\"{}\",\"files\":{},\"deleted\":[{}]}}",
        json_escape(app_name),
        json_escape(app_id),
        json_escape(entry),
        files_json(files),
        deleted_json.join(",")
    )
}

fn broadcast(clients: &Arc<Mutex<Vec<TcpStream>>>, msg: &str) {
    let mut guard = clients.lock().unwrap();
    guard.retain_mut(|stream| {
        let _ = stream.set_write_timeout(Some(Duration::from_secs(5)));
        stream.write_all(msg.as_bytes()).is_ok() && stream.write_all(b"\n").is_ok()
    });
}

fn json_u64_value(json: &str, key: &str) -> Option<u64> {
    let needle = format!("\"{key}\"");
    let at = json.find(&needle)?;
    let rest = &json[at + needle.len()..];
    let colon = rest.find(':')?;
    let rest = rest[colon + 1..].trim_start();
    let digits: String = rest.chars().take_while(|c| c.is_ascii_digit()).collect();
    digits.parse().ok()
}

fn lan_ip() -> String {
    // UDP "connect" reveals the primary LAN address without sending traffic.
    if let Ok(sock) = UdpSocket::bind("0.0.0.0:0") {
        if sock.connect("8.8.8.8:80").is_ok() {
            if let Ok(addr) = sock.local_addr() {
                return addr.ip().to_string();
            }
        }
    }
    "127.0.0.1".to_string()
}

/// All plausible LAN IPv4 addresses of this machine. The single
/// UDP-route guess (lan_ip) is often a VPN/docker interface the phone
/// cannot reach, so we list every interface address from `hostname -I`.
fn lan_ips() -> Vec<String> {
    let mut ips: Vec<String> = Vec::new();
    if let Some(out) = run_output_full("hostname", &["-I"]) {
        for tok in out.split_whitespace() {
            if tok.contains('.')
                && tok.chars().all(|c| c.is_ascii_digit() || c == '.')
                && !ips.iter().any(|x| x == tok)
            {
                ips.push(tok.to_string());
            }
        }
    }
    let primary = lan_ip();
    if !ips.iter().any(|x| *x == primary) {
        ips.insert(0, primary);
    }
    ips
}

/// `adb reverse` for every connected device/emulator, run AFTER the
/// server is listening. Without this, the phone dialing 127.0.0.1:<port>
/// reaches its own loopback where nothing listens (ECONNREFUSED).
fn setup_adb_reverse(port: u16) {
    let Some(out) = run_output_full("adb", &["devices"]) else {
        println!("[dev] adb not found — USB reverse skipped (Wi-Fi still works)");
        return;
    };
    let serials: Vec<String> = out
        .lines()
        .filter_map(|l| {
            let mut p = l.split_whitespace();
            let serial = p.next()?;
            let state = p.next()?;
            (state == "device").then(|| serial.to_string())
        })
        .collect();
    if serials.is_empty() {
        println!(
            "[dev] no adb device/emulator found — USB reverse skipped (connect one, or use Wi-Fi)"
        );
        return;
    }
    for serial in &serials {
        let st = Command::new("adb")
            .args([
                "-s",
                serial,
                "reverse",
                &format!("tcp:{port}"),
                &format!("tcp:{port}"),
            ])
            .status();
        match st {
            Ok(s) if s.success() => println!(
                "[dev] adb reverse tcp:{port} set for {serial} (USB: dial 127.0.0.1:{port})"
            ),
            _ => println!("[dev] adb reverse failed for {serial}"),
        }
    }
}

fn dev_client_thread(
    stream: TcpStream,
    clients: Arc<Mutex<Vec<TcpStream>>>,
    files: Arc<Mutex<BTreeMap<String, String>>>,
    bundle_id: Arc<AtomicU64>,
    entry: String,
    app_name: String,
    app_id: String,
    log_mode: LogMode,
) {
    let peer = stream
        .peer_addr()
        .map(|a| a.to_string())
        .unwrap_or_else(|_| "?".into());
    let _ = stream.set_nodelay(true);
    let Ok(mut write_half) = stream.try_clone() else {
        return;
    };
    {
        let mut guard = clients.lock().unwrap();
        guard.push(write_half.try_clone().unwrap_or_else(|_| {
            // fall back: a disconnected placeholder is filtered by broadcast
            stream.try_clone().expect("clone stream")
        }));
    }
    let reader = BufReader::new(stream);
    for line in reader.lines() {
        let Ok(line) = line else { break };
        let Some(kind) = json_string_value(&line, "type") else {
            continue;
        };
        match kind.as_str() {
            "hello" => {
                let project = json_string_value(&line, "project").unwrap_or_else(|| "?".into());
                let proto = json_u64_value(&line, "protocol").unwrap_or(0);
                if log_enabled(log_mode, "info") {
                    println!("[dev] {peer} connected (project: {project}, protocol: {proto})");
                }
                if proto != 1 && log_enabled(log_mode, "warn") {
                    println!("[dev] warning: unexpected protocol {proto}, expected 1");
                }
                let snapshot = files.lock().unwrap().clone();
                let msg = bundle_message(
                    "welcome",
                    bundle_id.load(Ordering::SeqCst),
                    &entry,
                    &snapshot,
                    &[],
                    &app_name,
                    &app_id,
                );
                if write_half.write_all(msg.as_bytes()).is_err()
                    || write_half.write_all(b"\n").is_err()
                {
                    break;
                }
                if log_enabled(log_mode, "debug") {
                    println!(
                        "[dev] sent welcome bundle #{} ({} lua file(s))",
                        bundle_id.load(Ordering::SeqCst),
                        snapshot.len()
                    );
                }
            }
            "applied" => {
                let id = json_u64_value(&line, "bundleId").unwrap_or(0);
                let ok = line.contains("\"ok\":true") || line.contains("\"ok\": true");
                if ok {
                    if log_enabled(log_mode, "debug") {
                        println!("[dev] device applied bundle #{id} OK");
                    }
                } else {
                    let err = json_string_value(&line, "error")
                        .unwrap_or_else(|| "(no error detail)".into());
                    println!("[error] bundle #{id} failed: {err}");
                }
            }
            "log" => {
                let level = json_string_value(&line, "level").unwrap_or_else(|| "info".into());
                let tag = json_string_value(&line, "tag").unwrap_or_else(|| "app".into());
                let message = json_string_value(&line, "message").unwrap_or_else(|| line.clone());
                if log_enabled(log_mode, &level) {
                    match level.as_str() {
                        "error" => println!("[error][{tag}] {message}"),
                        "warn" => println!("[warn][{tag}] {message}"),
                        _ => println!("[{tag}] {message}"),
                    }
                }
            }
            other => {
                if log_enabled(log_mode, "debug") {
                    println!("[dev] {peer} sent unknown message type '{other}'");
                }
            }
        }
    }
    if log_enabled(log_mode, "info") {
        println!("[dev] {peer} disconnected");
    }
}

fn dev_watcher_thread(
    root: PathBuf,
    files: Arc<Mutex<BTreeMap<String, String>>>,
    clients: Arc<Mutex<Vec<TcpStream>>>,
    bundle_id: Arc<AtomicU64>,
    entry: String,
    app_name: String,
    app_id: String,
    log_mode: LogMode,
) {
    loop {
        thread::sleep(Duration::from_millis(400));
        let current = collect_lua_files(&root);
        let changed: bool = {
            let guard = files.lock().unwrap();
            *guard != current
        };
        if !changed {
            continue;
        }
        // debounce until stable: editors often write in bursts/renames,
        // and re-sending half-written states spams bundle increments.
        let mut current = collect_lua_files(&root);
        for _ in 0..8 {
            thread::sleep(Duration::from_millis(250));
            let next = collect_lua_files(&root);
            if next == current {
                break;
            }
            current = next;
        }

        let (diff, deleted): (BTreeMap<String, String>, Vec<String>) = {
            let guard = files.lock().unwrap();
            let diff: BTreeMap<String, String> = current
                .iter()
                .filter(|(k, v)| guard.get(*k) != Some(*v))
                .map(|(k, v)| (k.clone(), v.clone()))
                .collect();
            let deleted: Vec<String> = guard
                .keys()
                .filter(|k| !current.contains_key(*k))
                .cloned()
                .collect();
            (diff, deleted)
        };
        if diff.is_empty() && deleted.is_empty() {
            continue;
        }
        {
            let mut guard = files.lock().unwrap();
            *guard = current.clone();
        }
        let id = bundle_id.fetch_add(1, Ordering::SeqCst) + 1;
        if log_enabled(log_mode, "debug") {
            println!(
                "[dev] bundle #{id}: {} changed, {} deleted -> reloading connected device(s)",
                diff.len(),
                deleted.len()
            );
        }
        let msg = bundle_message("reload", id, &entry, &diff, &deleted, &app_name, &app_id);
        broadcast(&clients, &msg);
    }
}

fn cmd_dev(args: &[String]) -> i32 {
    let Some((root, manifest)) = project_manifest() else {
        eprintln!("mpf: no mpf.toml found (run inside a project)");
        return 1;
    };
    if let Err(e) = require_dev_client(&manifest) {
        eprintln!("mpf: the dev server is provided by the @mpf/dev-client package,");
        eprintln!("     which is not installed in this project.\n");
        eprintln!("{e}");
        return 1;
    }

    let skip_build = args.iter().any(|a| a == "--skip-build");
    let log_mode = parse_log_mode(args);
    let mut port: u16 = DEV_DEFAULT_PORT;
    let mut i = 0;
    while i < args.len() {
        if args[i] == "--port" {
            if let Some(v) = args.get(i + 1) {
                port = v.parse().unwrap_or(DEV_DEFAULT_PORT);
                i += 1;
            }
        }
        i += 1;
    }

    let info = app_info(&root);
    let entry =
        toml_value(&manifest.text, "app", "entry").unwrap_or_else(|| "main.lua".to_string());

    if skip_build {
        println!("[dev] --skip-build: serving Lua only (no client build/install)");
    } else {
        println!(
            "[dev] building custom dev client for {} (+ @mpf/dev-client) ...",
            info.name
        );
        let apk = match build_android_full(&root, false, true) {
            Ok(p) => p,
            Err(e) => {
                eprintln!("mpf dev: build failed: {e}");
                return 1;
            }
        };
        if let Err(e) = install_and_launch(&apk, &info.id) {
            eprintln!("mpf dev: {e}");
            eprintln!("[dev] continuing anyway: server will wait for a connection.");
            eprintln!("[dev] install manually: adb install -r {}", apk.display());
        } else {
            println!("[dev] dev client installed and launched");
        }
    }

    run_dev_server(&root, &info, &entry, port, log_mode)
}

/// Parse `--port N` from dev/server args.
fn parse_dev_port(args: &[String]) -> u16 {
    let mut port = DEV_DEFAULT_PORT;
    let mut i = 0;
    while i < args.len() {
        if args[i] == "--port" {
            if let Some(v) = args.get(i + 1) {
                port = v.parse().unwrap_or(DEV_DEFAULT_PORT);
                i += 1;
            }
        }
        i += 1;
    }
    port
}

/// `mpf server` — just the dev server. No build, no install. Always sets
/// up `adb reverse` for connected devices once listening.
fn cmd_server(args: &[String]) -> i32 {
    let Some((root, manifest)) = project_manifest() else {
        eprintln!("mpf: no mpf.toml found (run inside a project)");
        return 1;
    };
    if let Err(e) = require_dev_client(&manifest) {
        eprintln!("mpf: the dev server is provided by the @mpf/dev-client package,");
        eprintln!("     which is not installed in this project.\n");
        eprintln!("{e}");
        return 1;
    }
    let port = parse_dev_port(args);
    let log_mode = parse_log_mode(args);
    let info = app_info(&root);
    let entry =
        toml_value(&manifest.text, "app", "entry").unwrap_or_else(|| "main.lua".to_string());
    println!("[server] dev server only (no build/install). Ctrl-C to stop.\n");
    run_dev_server(&root, &info, &entry, port, log_mode)
}

fn run_dev_server(root: &Path, info: &AppInfo, entry: &str, port: u16, log_mode: LogMode) -> i32 {
    let files = Arc::new(Mutex::new(collect_lua_files(root)));
    let clients: Arc<Mutex<Vec<TcpStream>>> = Arc::new(Mutex::new(Vec::new()));
    let bundle_id = Arc::new(AtomicU64::new(1));

    let watcher_files = files.clone();
    let watcher_clients = clients.clone();
    let watcher_bundle = bundle_id.clone();
    let watcher_entry = entry.to_string();
    let watcher_root = root.to_path_buf();
    let watcher_app_name = info.name.clone();
    let watcher_app_id = info.id.clone();
    thread::spawn(move || {
        dev_watcher_thread(
            watcher_root,
            watcher_files,
            watcher_clients,
            watcher_bundle,
            watcher_entry,
            watcher_app_name,
            watcher_app_id,
            log_mode,
        )
    });

    let listener = match TcpListener::bind(("0.0.0.0", port)) {
        Ok(l) => l,
        Err(e) => {
            eprintln!("mpf dev: cannot bind port {port}: {e}");
            return 1;
        }
    };

    // AFTER listening: USB forwarding must exist whenever the user taps
    // Connect, including for `mpf dev --skip-build` and `mpf server`.
    setup_adb_reverse(port);

    println!(
        "\n[dev] MPF dev server for '{}' listening on port {port} (log mode: {})",
        info.name,
        log_mode_name(log_mode)
    );
    println!("[dev] USB/emulator: in the dev client dial 127.0.0.1:{port} (adb reverse)");
    println!(
        "[dev] Wi-Fi: phone must be on the SAME network; dial one of: {}",
        lan_ips()
            .iter()
            .map(|ip| format!("{ip}:{port}"))
            .collect::<Vec<_>>()
            .join(", ")
    );
    println!(
        "[dev] if Wi-Fi says unreachable: allow inbound TCP {port} in your OS firewall, \
         and check the router has no AP/guest client isolation."
    );
    println!(
        "[dev] watching {} ({} lua file(s)); edit a .lua file and save.",
        root.display(),
        files.lock().unwrap().len()
    );
    println!("[dev] Ctrl-C to stop.\n");

    for stream in listener.incoming() {
        match stream {
            Ok(s) => {
                let c = clients.clone();
                let f = files.clone();
                let b = bundle_id.clone();
                let e = entry.to_string();
                let an = info.name.clone();
                let ai = info.id.clone();
                thread::spawn(move || dev_client_thread(s, c, f, b, e, an, ai, log_mode));
            }
            Err(e) => eprintln!("[dev] accept error: {e}"),
        }
    }
    0
}
