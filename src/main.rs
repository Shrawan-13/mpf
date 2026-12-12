//! MPF CLI — Step 1 spine.
//!
//! Implemented now (all verifiable without building an APK):
//!   mpf init [name]         scaffold a project (mpf.toml + main.lua)
//!   mpf pkg add|remove|list edit [dependencies] / [dev-dependencies] in mpf.toml
//!   mpf doctor              check the local toolchain
//!   mpf build android [--dry-run]
//!                           stage the Android host template + copy the
//!                           project's Lua into assets (APK compilation is
//!                           deliberately NOT invoked in Step 1: it needs a
//!                           build machine/CI, see docs/ARCHITECTURE.md)
//!   mpf run android         stage, then report connected devices
//!   mpf dev                 dev server entry point — provided by the opt-in
//!                           @mpf/dev-client package, checked here
//!
//! Deliberately NOT in the core CLI: dev-client behaviour (home screen,
//! hot reload, overlay). That arrives as the @mpf/dev-client package.

use std::env;
use std::fs;
use std::path::{Path, PathBuf};
use std::process::{exit, Command};

const VERSION: &str = "0.1.0";

fn main() {
    let args: Vec<String> = env::args().skip(1).collect();
    let code = run(&args);
    exit(code);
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
         \x20 mpf build android [--dry-run]\n\
         \x20 mpf run android\n\
         \x20 mpf dev                    hot-reload dev session (@mpf/dev-client pkg)\n\
         \x20 mpf --version\n"
    );
}

// ---------- small helpers ----------

fn run_output(prog: &str, args: &[&str]) -> Option<String> {
    let out = Command::new(prog).args(args).output().ok()?;
    if out.status.success() {
        let stdout = String::from_utf8_lossy(&out.stdout).trim().to_string();
        if stdout.is_empty() {
            // e.g. `java -version` writes to stderr.
            let err = String::from_utf8_lossy(&out.stderr).trim().to_string();
            Some(err.lines().next().unwrap_or("").to_string())
        } else {
            Some(stdout)
        }
    } else {
        // java -version writes to stderr; accept either stream on failure.
        let err = String::from_utf8_lossy(&out.stderr).trim().to_string();
        if err.is_empty() {
            None
        } else {
            Some(err.lines().next().unwrap_or("").to_string())
        }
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
    check!("rustc (mpf CLI itself)", run_output("rustc", &["--version"]));
    check!("java (Android builds)", run_output("java", &["-version"]));
    check!("adb", run_output("adb", &["--version"]).map(|s| s.lines().next().unwrap_or("").to_string()));

    let sdk = env::var("ANDROID_HOME").ok().or_else(|| env::var("ANDROID_SDK_ROOT").ok());
    match &sdk {
        Some(s) if Path::new(s).is_dir() => {
            let ndk = Path::new(s).join("ndk");
            let ndk_list: Vec<String> = fs::read_dir(&ndk)
                .map(|rd| rd.filter_map(|e| e.ok()).map(|e| e.file_name().to_string_lossy().into_owned()).collect())
                .unwrap_or_default();
            println!("  [OK]   Android SDK: {s}");
            if ndk_list.is_empty() {
                println!("  [MISS] Android NDK (looked in {s}/ndk)");
                missing += 1;
            } else {
                println!("  [OK]   Android NDK: {}", ndk_list.join(", "));
            }
        }
        _ => {
            println!("  [MISS] Android SDK (set ANDROID_HOME)");
            missing += 1;
        }
    }
    check!("luajit (host, optional — runtime is vendored)", run_output("luajit", &["-v"]));
    check!(
        "android host template",
        template_android_dir().map(|p| p.display().to_string())
    );

    println!("\nnote: APK compilation happens on the user's build machine / CI,");
    println!("      it is not required (or run) on every dev machine.");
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
        eprintln!("mpf: {} already contains mpf.toml — nothing to do", dir.display());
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
        "[app]\nname = \"{name}\"\nentry = \"main.lua\"\n\n[dependencies]\n"
    );
    let main_lua = "-- MPF app entry. Step 1 contract: return a string to display.\n\
                    print(\"hello from LuaJIT\")\n\n\
                    return \"Hello from LuaJIT — it runs.\"\n";
    let _ = fs::write(dir.join("mpf.toml"), manifest);
    let _ = fs::write(dir.join("main.lua"), main_lua);
    let _ = fs::write(dir.join("native/.gitkeep"), "");

    println!("created MPF project in {}", dir.display());
    println!("next:");
    println!("  cd {}", dir.file_name().unwrap_or_default().to_string_lossy());
    println!("  mpf build android --dry-run   # stage the Android host");
    println!("  mpf doctor                    # check your toolchain");
    0
}

// ---------- pkg (mpf.toml dependency editing, no registry yet) ----------

/// Key of a toml `key = value` line, handling quoted keys ("@mpf/dev-client").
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
    fn entries(&self) -> Vec<(String, String, String)> {
        // (section, key, value-line)
        let mut out = Vec::new();
        let mut section = String::new();
        for line in self.text.lines() {
            if let Some(s) = section_of(line) {
                section = s;
                continue;
            }
            if section == "dependencies" || section == "dev-dependencies" {
                if let Some(k) = toml_line_key(line) {
                    out.push((section.clone(), k, line.trim().to_string()));
                }
            }
        }
        out
    }
    fn has_dev_client(&self) -> bool {
        self.entries()
            .iter()
            .any(|(s, k, _)| s == "dev-dependencies" && k.contains("dev-client"))
    }
    fn add(&mut self, section: &str, name: &str, version: &str) {
        let newline = format!("\"{name}\" = \"{version}\"");
        let mut lines: Vec<String> = self.text.lines().map(|s| s.to_string()).collect();
        let mut cur = String::new();
        let mut insert_at: Option<usize> = None;
        for (i, line) in lines.iter().enumerate() {
            if let Some(s) = section_of(line) {
                if cur == section && insert_at.is_none() {
                    // insert before the next section header, skipping trailing blanks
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

fn header_or_append(lines: &mut Vec<String>, section: &str, newline: &str, insert_at: Option<usize>) {
    if let Some(mut at) = insert_at {
        while at > 0 && lines[at - 1].trim().is_empty() {
            at -= 1;
        }
        lines.insert(at, newline.to_string());
        return;
    }
    // No such section yet: append it (unless it existed but empty/at EOF).
    let has_section = lines.iter().any(|l| section_of(l).as_deref() == Some(section));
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
                for (section, key, _) in &entries {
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
            let section = if dev { "dev-dependencies" } else { "dependencies" };
            m.add(section, &name, &version);
            let code = m.save();
            if code == 0 {
                println!("added {name} = \"{version}\" to [{section}] in mpf.toml");
                println!("note: registry resolution/download lands with the package system;");
                println!("      Step 1 records the dependency in the manifest only.");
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

// ---------- build / run / dev ----------

fn stage_android(root: &Path) -> Result<PathBuf, String> {
    let template = template_android_dir()
        .ok_or("could not find templates/android (set MPF_TEMPLATE_DIR)")?;
    let build_dir = root.join(".mpf/build/android");
    if build_dir.exists() {
        fs::remove_dir_all(&build_dir).map_err(|e| e.to_string())?;
    }
    copy_dir_recursive(&template, &build_dir).map_err(|e| e.to_string())?;

    // Copy the project's Lua sources into the staged host's assets/,
    // preserving paths relative to the project root (skip hidden dirs & native/).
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
    println!("staged Android host -> {}", build_dir.display());
    println!("bundled {lua_count} .lua file(s) into assets/");
    Ok(build_dir)
}

fn cmd_build(args: &[String]) -> i32 {
    if args.first().map(|s| s.as_str()) != Some("android") {
        eprintln!("usage: mpf build android [--dry-run]");
        return 2;
    }
    let Some((root, _)) = project_manifest() else {
        eprintln!("mpf: no mpf.toml found (run inside a project)");
        return 1;
    };
    match stage_android(&root) {
        Ok(_) => {
            println!("\nStep 1 stops here: staging only.");
            println!("APK compilation (Gradle + NDK cross-build of LuaJIT) is wired");
            println!("in when we build on a proper build machine / CI — it is not run");
            println!("from this dev environment. See docs/ARCHITECTURE.md.");
            0
        }
        Err(e) => {
            eprintln!("mpf: build failed: {e}");
            1
        }
    }
}

fn cmd_run(args: &[String]) -> i32 {
    if args.first().map(|s| s.as_str()) != Some("android") {
        eprintln!("usage: mpf run android");
        return 2;
    }
    let Some((root, _)) = project_manifest() else {
        eprintln!("mpf: no mpf.toml found (run inside a project)");
        return 1;
    };
    if let Err(e) = stage_android(&root) {
        eprintln!("mpf: run failed: {e}");
        return 1;
    }
    match run_output("adb", &["devices"]) {
        Some(out) => {
            let devices: Vec<&str> = out
                .lines()
                .filter(|l| l.ends_with("\tdevice") || l.ends_with("\tunauthorized"))
                .collect();
            if devices.is_empty() {
                println!("\nno Android device/emulator connected (adb devices is empty).");
                println!("connect a device or start an emulator, then re-run.");
            } else {
                for d in &devices {
                    println!("device: {d}");
                }
                println!("\ndevice found. APK install/launch wiring lands with the");
                println!("Gradle build step (Step 1b, on a build machine).");
            }
            0
        }
        None => {
            eprintln!("mpf: adb not found — run `mpf doctor`");
            1
        }
    }
}

fn cmd_dev(_args: &[String]) -> i32 {
    let Some((_, m)) = project_manifest() else {
        eprintln!("mpf: no mpf.toml found (run inside a project)");
        return 1;
    };
    if !m.has_dev_client() {
        eprintln!("mpf: the dev server is provided by the @mpf/dev-client package,");
        eprintln!("     which is not installed in this project.");
        eprintln!();
        eprintln!("install it (dev-only, excluded from release builds):");
        eprintln!("  mpf pkg add @mpf/dev-client --dev");
        eprintln!("then run: mpf dev");
        return 1;
    }
    println!("mpf dev: @mpf/dev-client package detected.");
    println!("custom dev client build + hot-reload server arrive with that package");
    println!("(Step 3). The core CLI stays out of dev-client behaviour by design.");
    0
}
