// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
/*
 * 每次启动从实例目录发现卷。系统别名只认已知的客体布局，
 * 同一物理目录的所有入口都受当前会话的挂载状态约束。
 */
use super::*;
use std::io::{Read, Write};
use std::path::Component;

struct Volume {
    name: &'static str,
    path: PathBuf,
    mounted: bool,
    writable: bool,
}

pub(super) struct Volumes {
    root: PathBuf,
    table: Vec<Volume>,
}

impl Volumes {
    pub fn open(root: &Path) -> Result<Self> {
        ensure!(root.is_dir() && root.parent().is_some() && root.canonicalize()? == root, "实例目录异常");
        let mut table = Vec::new();
        for name in ["data", "cache", "system", "vendor", "product", "system_ext", "odm", "metadata"] {
            let mut path = root.join(name);
            let meta = match fs::symlink_metadata(&path) {
                Err(e) if e.kind() == std::io::ErrorKind::NotFound => continue,
                result => result?,
            };
            if meta.is_symlink() && matches!(name, "product" | "system_ext" | "vendor" | "odm") {
                let target = fs::read_link(&path)?;
                let relative = target.strip_prefix("/").unwrap_or(&target);
                if relative != Path::new("system").join(name) { continue }
                path = root.join(relative);
            }
            if !fs::symlink_metadata(&path).is_ok_and(|m| m.is_dir()) || path.canonicalize()? != path {
                continue
            }
            table.push(Volume { name, path, mounted: true, writable: matches!(name, "data" | "cache") });
        }
        Ok(Self { root: root.to_owned(), table })
    }

    pub fn session(&self) -> &Path { self.root.parent().unwrap() }

    pub fn mounts(&self) -> Vec<MountRow> {
        self.table.iter().map(|v| MountRow {
            base: v.name.into(), point: format!("/{}", v.name), mounted: v.mounted,
            holders: self.table.iter().filter(|child| child.mounted && child.path != v.path
                && child.path.starts_with(&v.path)).map(|child| format!("/{}", child.name)).collect(),
        }).collect()
    }

    pub fn set_mounted(&mut self, name: &str, on: bool) -> Result<()> {
        let index = self.table.iter().position(|v| v.name == name).ok_or_else(|| anyhow::anyhow!("未知分区"))?;
        let path = &self.table[index].path;
        if on {
            ensure!(fs::symlink_metadata(path)?.is_dir() && path.canonicalize()? == *path, "分区根目录异常");
            ensure!(!self.table.iter().any(|v| !v.mounted && path != &v.path && path.starts_with(&v.path)), "请先挂载上级卷");
        } else {
            ensure!(!self.table.iter().any(|v| v.mounted && path != &v.path && v.path.starts_with(path)), "请先卸载子卷");
        }
        self.table[index].mounted = on;
        Ok(())
    }

    pub fn resolve(&self, guest: &str, write: bool) -> Result<PathBuf> {
        let mut components = Path::new(guest).components();
        ensure!(components.next() == Some(Component::RootDir), "需要客体绝对路径");
        let Some(first) = components.next() else {
            ensure!(!write, "根目录只读");
            return Ok(self.root.clone())
        };
        let Component::Normal(name) = first else { bail!("路径越界") };
        let volume = self.table.iter().find(|v| name == v.name).ok_or_else(|| anyhow::anyhow!("未提供此分区"))?;
        ensure!(volume.mounted, "分区未挂载");
        ensure!(!write || volume.writable, "系统分区只读");
        let mut path = volume.path.clone();
        ensure!(fs::symlink_metadata(&path)?.is_dir() && path.canonicalize()? == path, "分区根目录异常");
        for component in components {
            let Component::Normal(name) = component else { bail!("路径越界") };
            path.push(name);
            ensure!(!self.table.iter().any(|v| !v.mounted && path == v.path), "分区未挂载");
            let meta = fs::symlink_metadata(&path)?;
            ensure!(meta.is_dir() || meta.is_file() && meta.nlink() == 1, "不跟随链接或设备节点");
        }
        Ok(path)
    }

    pub fn writable_entry(&self, guest: &str) -> Result<PathBuf> {
        let path = self.resolve(guest, true)?;
        ensure!(path.parent() != Some(&self.root), "不能修改分区根目录");
        Ok(path)
    }

    pub fn directory(&self, guest: &str) -> Result<PathBuf> {
        let mut parts = guest.strip_prefix('/').ok_or_else(|| anyhow::anyhow!("需要客体绝对路径"))?.split('/');
        let mut path = self.resolve(&format!("/{}", parts.next().unwrap()), true)?;
        for part in parts {
            ensure!(!matches!(part, "" | "." | ".."), "目录名异常");
            path.push(part);
            match fs::create_dir(&path) {
                Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => {
                    ensure!(fs::symlink_metadata(&path)?.is_dir(), "目录包含链接或普通文件");
                }
                result => result?,
            }
        }
        Ok(path)
    }

    pub fn filesystems(&self, shared_bytes: u64) -> Vec<FsRow> {
        self.table.iter().map(|v| FsRow {
            name: v.name.into(), mount_point: format!("/{}", v.name),
            filesystem: Some(if !v.mounted { "共享容量 · 未挂载" } else if v.writable { "共享容量 · 读写" }
                else { "共享容量 · 只读" }.into()),
            size: shared_bytes, others: Vec::new(),
        }).collect()
    }

    pub fn export_logs(&self, recovery: bool, kernel: bool, storage: bool) -> Result<String> {
        ensure!(recovery, "当前实例没有独立的内核日志");
        let dir = if storage { "/data/media/0/Skyward/logs" } else { "/cache/recovery" };
        let folder = self.directory(dir)?;
        let source = self.session().join("startup-events.log");
        let meta = fs::symlink_metadata(&source)?;
        ensure!(meta.is_file() && meta.nlink() == 1, "会话日志异常");
        let mut input = fs::File::open(source)?;
        let name = format!("recovery-{}.log", SystemTime::now().duration_since(UNIX_EPOCH)?.as_millis());
        let path = folder.join(&name);
        let mut file = fs::File::create_new(&path)?;
        let result = (|| -> Result<()> {
            std::io::copy(&mut input, &mut file)?;
            writeln!(file, "\n{}", self.mount_table())?;
            file.sync_all()?;
            Ok(())
        })();
        if result.is_err() { let _ = fs::remove_file(&path); }
        result?;
        let missing = if kernel { "，无独立内核日志" } else { "" };
        Ok(format!("已导出到 {dir}/{name}{missing}"))
    }

    fn mount_table(&self) -> String {
        self.table.iter().filter(|v| v.mounted).map(|v| format!("{} /{} dir {} 0 0",
            v.name, v.name, if v.writable { "rw" } else { "ro" })).collect::<Vec<_>>().join("\n")
    }
}

// 维护终端只解释卷命令，不把用户输入交给宿主 shell
#[derive(Default)]
pub(super) struct Console {
    cwd: String,
    line: String,
}

impl Console {
    fn prompt(&self, app: &mut App) {
        app.term_output(format!("{} $ ", self.cwd).as_bytes());
    }

    pub fn start(&mut self, path: &str, volumes: &Volumes, app: &mut App) {
        self.cwd = "/".into();
        app.term_output("VerseBox 目录卷终端，输入 help 查看命令\r\n".as_bytes());
        self.change(path, volumes, app);
    }

    pub fn change(&mut self, path: &str, volumes: &Volumes, app: &mut App) {
        self.line.clear();
        if volumes.resolve(path, false).is_ok_and(|p| p.is_dir()) { self.cwd = path.to_owned() }
        self.prompt(app);
    }

    pub fn input(&mut self, bytes: &[u8], volumes: &mut Volumes, app: &mut App) {
        for ch in String::from_utf8_lossy(bytes).chars() {
            match ch {
                '\r' | '\n' => {
                    app.term_output(b"\r\n");
                    let line = std::mem::take(&mut self.line);
                    if line.trim() == "exit" { app.term_ended(TermEnd::Exited(0)); return }
                    let text = self.execute(line.trim(), volumes).unwrap_or_else(|e| e.to_string());
                    if !text.is_empty() {
                        app.term_output(text.replace('\n', "\r\n").as_bytes());
                        app.term_output(b"\r\n");
                    }
                    self.prompt(app);
                }
                '\x03' => { self.line.clear(); app.term_output(b"^C\r\n"); self.prompt(app); }
                '\x08' | '\x7f' if self.line.pop().is_some() => app.term_output(b"\x08 \x08"),
                _ if !ch.is_control() && self.line.len() < 4096 => {
                    self.line.push(ch);
                    app.term_output(ch.encode_utf8(&mut [0; 4]).as_bytes());
                }
                _ => {}
            }
        }
    }

    pub(super) fn execute(&mut self, line: &str, volumes: &mut Volumes) -> Result<String> {
        let (command, arg) = line.split_once(' ').unwrap_or((line, ""));
        let arg = arg.trim();
        let mut guest = if arg.starts_with('/') { PathBuf::from("/") } else { PathBuf::from(&self.cwd) };
        for part in arg.split('/') {
            match part { "" | "." => (), ".." => { guest.pop(); }, name => guest.push(name) }
        }
        let path = guest.to_str().unwrap();
        Ok(match command {
            "" => String::new(),
            "help" => "pwd  cd  ls  cat  stat  mount  umount  exit".into(),
            "pwd" => self.cwd.clone(),
            "cd" => {
                ensure!(volumes.resolve(path, false)?.is_dir(), "需要目录");
                self.cwd = path.into();
                String::new()
            }
            "ls" => volumes.list(path)?.into_iter().map(|r| r.name).collect::<Vec<_>>().join("\n"),
            "cat" if matches!(path, "/proc/mounts" | "/proc/self/mounts") => volumes.mount_table(),
            "cat" => {
                let file = fs::File::open(volumes.resolve(path, false)?)?;
                ensure!(file.metadata()?.len() <= 65536, "请用文件管理器打开大文件");
                let mut text = String::new();
                file.take(65536).read_to_string(&mut text)?;
                text.retain(|c| !c.is_control() || c == '\n' || c == '\t');
                text
            }
            "stat" => {
                let meta = fs::metadata(volumes.resolve(path, false)?)?;
                format!("{} bytes  {:o}", meta.len(), meta.mode() & 0o777)
            }
            "mount" if arg.is_empty() => volumes.mount_table(),
            "mount" | "umount" => {
                volumes.set_mounted(arg.trim_start_matches('/'), command == "mount")?;
                volumes.mount_table()
            }
            _ => bail!("未知命令，输入 help 查看支持的操作"),
        })
    }
}

#[test]
fn mounts_resolve_guest_aliases_and_isolate_sessions() -> Result<()> {
    let dir = std::env::temp_dir().join(format!("vb-mount-{}", std::process::id()));
    fs::create_dir(&dir)?;
    let mut roots = Vec::new();
    for id in ["a9", "a10", "a15", "a15-other"] {
        let root = dir.join(id).join("rootfs");
        fs::create_dir_all(root.join("system/product"))?;
        fs::create_dir_all(root.join("data"))?;
        fs::write(root.join("system/product/version"), id)?;
        fs::write(root.parent().unwrap().join("startup-events.log"), id)?;
        std::os::unix::fs::symlink("/system/product", root.join("product"))?;
        std::os::unix::fs::symlink(&dir, root.join("vendor"))?;
        roots.push(Volumes::open(&root)?);
    }
    let mut console = Console { cwd: "/".into(), line: String::new() };
    let v = &mut roots[2];
    assert!(v.resolve("/vendor", false).is_err());
    assert!(v.resolve("/product/version", true).is_err());
    assert!(v.resolve("/data/../system", true).is_err());
    assert!(v.set_mounted("system", false).is_err());
    assert_eq!(console.execute("cat /product/version", v)?, "a15");
    assert!(console.execute("cat /proc/mounts", v)?.contains("product /product dir ro"));
    console.execute("umount /product", v)?;
    assert!(v.resolve("/system/product/version", false).is_err());
    assert!(console.execute("cat /product/version", v).is_err());
    console.execute("mount /product", v)?;
    assert_eq!(console.execute("cat /system/product/version", v)?, "a15");
    v.export_logs(true, true, true)?;
    let logs = entries(&v.resolve("/data/media/0/Skyward/logs", false)?)?;
    assert!(fs::read_to_string(&logs[0])?.starts_with("a15\n"));
    v.set_mounted("data", false)?;
    assert!(v.export_logs(true, false, true).is_err());
    assert!(roots[3].resolve("/data", true).is_ok());
    assert!(roots[3].resolve("/data/media", false).is_err());
    fs::remove_dir_all(dir)?;
    Ok(())
}
