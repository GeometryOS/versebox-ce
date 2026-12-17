// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
/*
 * Skyward 的 data 卷归档排除内部媒体。摘要保存在实例私有目录，
 * 恢复只接受本实例写出的归档，完整展开并保留媒体后才原子交换目录。
 */
use super::*;
use sha2::{Digest, Sha256};
use std::io::{Read, Write};
use std::os::unix::fs::{FileTypeExt, PermissionsExt};
use std::sync::{Arc, atomic::{AtomicU64, Ordering}};
use std::thread::{self, JoinHandle};
use zip::{ZipArchive, ZipWriter, CompressionMethod, write::SimpleFileOptions};

const STORE: &str = "/data/media/0/Skyward/backups";
pub(super) const DATA: [bool; 4] = [false, false, true, false];

#[derive(Default)]
struct Progress {
    stop: AtomicBool,
    done: AtomicU64,
    of: AtomicU64,
    checking: AtomicBool,
}

impl Progress {
    fn check(&self) -> Result<()> {
        ensure!(!self.stop.load(Ordering::Relaxed), "已取消");
        Ok(())
    }

    fn copy(&self, mut from: impl Read, mut to: impl Write) -> Result<()> {
        let mut buf = [0; 65536];
        loop {
            self.check()?;
            let n = from.read(&mut buf)?;
            if n == 0 { return Ok(()) }
            to.write_all(&buf[..n])?;
            self.done.fetch_add(n as u64, Ordering::Relaxed);
        }
    }

    fn hash(&self, file: &Path) -> Result<String> {
        let mut sha = Sha256::new();
        let mut source = fs::File::open(file)?;
        let mut buf = [0; 65536];
        loop {
            self.check()?;
            let n = source.read(&mut buf)?;
            if n == 0 { return Ok(format!("{:x}", sha.finalize())) }
            sha.update(&buf[..n]);
        }
    }
}

pub(super) struct Job {
    progress: Arc<Progress>,
    worker: Option<JoinHandle<Result<BackupEnd>>>,
}

impl Job {
    pub fn start(volumes: &Volumes, name: String, restore: bool, compress: bool, verify: bool) -> Result<Self> {
        let paths = Snapshot::paths(volumes, &name, restore)?;
        let progress = Arc::new(Progress::default());
        let p = progress.clone();
        let worker = thread::Builder::new().name("recovery-data".into()).spawn(move || {
            if restore { paths.restore(&p) } else { paths.save(&p, compress, verify) }
        })?;
        Ok(Self { progress, worker: Some(worker) })
    }

    pub fn cancel(&self) { self.progress.stop.store(true, Ordering::Relaxed); }

    pub fn poll(&mut self, app: &mut App, now: u64) -> bool {
        let p = &self.progress;
        if !self.worker.as_ref().unwrap().is_finished() {
            let of = p.of.load(Ordering::Relaxed);
            if of > 0 {
                let at = BackupAt { item: 0, of, done: p.done.load(Ordering::Relaxed).min(of),
                    checking: p.checking.load(Ordering::Relaxed) };
                if app.state.backup_job.as_ref().is_some_and(|job| job.at != Some(at)) {
                    app.backup_plan(vec![("data".into(), of)]);
                    app.backup_at(at);
                }
            }
            return false
        }
        let end = match self.worker.take().unwrap().join() {
            Ok(Ok(end)) => end,
            Ok(Err(_)) if p.stop.load(Ordering::Relaxed) => BackupEnd::Stopped,
            Ok(Err(e)) => BackupEnd::Failed(e.to_string()),
            Err(_) => BackupEnd::Failed("归档线程异常退出".into()),
        };
        app.backup_ended(end, now);
        true
    }
}

impl Drop for Job {
    fn drop(&mut self) {
        self.cancel();
        if let Some(worker) = self.worker.take() { let _ = worker.join(); }
    }
}

struct Snapshot {
    data: PathBuf,
    folder: PathBuf,
    seal: PathBuf,
    name: String,
}

impl Snapshot {
    fn paths(volumes: &Volumes, name: &str, existing: bool) -> Result<Self> {
        ensure!(name.len() == 15 && name.bytes().enumerate().all(|(i, b)|
            if i == 8 { b == b'-' } else { b.is_ascii_digit() }), "备份名称无效");
        let folder = if existing {
            volumes.resolve(&format!("{STORE}/{name}"), true)?
        } else {
            volumes.directory(STORE)?.join(name)
        };
        let seal = volumes.session().join(format!("skyward-{name}.sha256"));
        Ok(Self { data: volumes.resolve("/data", true)?, folder, seal, name: name.into() })
    }

    fn inspect(&self) -> Result<(Held, String)> {
        let meta = fs::symlink_metadata(&self.seal)?;
        ensure!(meta.is_file() && meta.nlink() == 1 && meta.len() <= 96, "备份索引异常");
        let seal = fs::read_to_string(&self.seal)?;
        let (made, digest) = seal.split_once(' ').ok_or_else(|| anyhow::anyhow!("备份索引不完整"))?;
        let file = fs::symlink_metadata(self.folder.join("data.zip"))?;
        ensure!(file.is_file() && file.nlink() == 1, "备份文件异常");
        Ok((Held { made: made.parse()?, size: file.len(), device: "versebox".into(),
            system: None, parts: DATA, slot: None }, digest.into()))
    }

    fn save(&self, p: &Progress, compress: bool, verify: bool) -> Result<BackupEnd> {
        ensure!(!self.seal.try_exists()?, "同名备份已存在");
        fs::create_dir(&self.folder)?;
        let file = self.folder.join("data.zip");
        let result = (|| {
            let mut out = ZipWriter::new(fs::File::create_new(&file)?);
            let mut pending = entries(&self.data)?;
            let mut paths = Vec::new();
            let mut bytes = 0u64;
            while let Some(path) = pending.pop() {
                p.check()?;
                if path == self.data.join("media") { continue }
                let meta = fs::symlink_metadata(&path)?;
                if meta.is_dir() {
                    pending.extend(entries(&path)?);
                } else if meta.is_file() {
                    ensure!(meta.nlink() == 1, "数据包含多链接文件");
                    bytes += meta.len();
                } else if meta.file_type().is_socket() {
                    continue
                } else {
                    ensure!(meta.is_symlink(), "数据包含无法备份的特殊文件");
                }
                paths.push((path, meta));
            }
            p.of.store(bytes, Ordering::Relaxed);
            for (path, meta) in paths {
                p.check()?;
                let rel = path.strip_prefix(&self.data)?.to_str().ok_or_else(|| anyhow::anyhow!("文件名编码不支持"))?;
                let options = SimpleFileOptions::default().unix_permissions(meta.mode() & 0o777)
                    .compression_method(if compress { CompressionMethod::Deflated } else { CompressionMethod::Stored });
                if meta.is_dir() {
                    out.add_directory(rel, options)?;
                } else if meta.is_symlink() {
                    let target = fs::read_link(&path)?;
                    out.add_symlink(rel, target.to_str().ok_or_else(|| anyhow::anyhow!("链接编码不支持"))?, options)?;
                } else {
                    out.start_file(rel, options.large_file(meta.len() >= u32::MAX as u64))?;
                    p.copy(fs::File::open(path)?, &mut out)?;
                }
            }
            out.finish()?.sync_all()?;
            let digest = p.hash(&file)?;
            if verify {
                p.checking.store(true, Ordering::Relaxed);
                p.done.store(0, Ordering::Relaxed);
                let mut zip = ZipArchive::new(fs::File::open(&file)?)?;
                for i in 0..zip.len() { p.copy(zip.by_index(i)?, std::io::sink())?; }
            }
            let mut seal = fs::File::create_new(&self.seal)?;
            if let Err(e) = write!(seal, "{} {digest}", timestamp()).and_then(|_| seal.sync_all()) {
                let _ = fs::remove_file(&self.seal);
                return Err(e.into())
            }
            Ok(BackupEnd::Saved(self.name.clone()))
        })();
        if result.is_err() {
            let _ = fs::remove_file(file);
            let _ = fs::remove_dir(&self.folder);
        }
        result
    }

    fn restore(&self, p: &Progress) -> Result<BackupEnd> {
        let (_, digest) = self.inspect()?;
        let file = self.folder.join("data.zip");
        p.checking.store(true, Ordering::Relaxed);
        ensure!(p.hash(&file)? == digest, "备份摘要不匹配");
        let mut zip = ZipArchive::new(fs::File::open(&file)?)?;
        let mut size = 0;
        for i in 0..zip.len() { size += zip.by_index(i)?.size(); }
        p.of.store(size, Ordering::Relaxed);
        p.checking.store(false, Ordering::Relaxed);
        let stage = self.seal.with_extension("restore");
        fs::create_dir(&stage)?;
        let result = (|| -> Result<()> {
            let mut dirs = Vec::new();
            let mut links = Vec::new();
            for i in 0..zip.len() {
                p.check()?;
                let mut entry = zip.by_index(i)?;
                let name = entry.enclosed_name().ok_or_else(|| anyhow::anyhow!("归档路径越界"))?;
                ensure!(name.components().all(|c| matches!(c, std::path::Component::Normal(_)))
                    && !name.starts_with("media"), "无效归档路径");
                let path = stage.join(name);
                let mode = entry.unix_mode().ok_or_else(|| anyhow::anyhow!("缺少权限信息"))?;
                if entry.is_dir() {
                    fs::create_dir(&path)?;
                    dirs.push((path, mode));
                } else if entry.is_symlink() {
                    let mut target = String::new();
                    entry.read_to_string(&mut target)?;
                    links.push((path, target));
                } else {
                    let mut out = fs::File::create_new(&path)?;
                    p.copy(entry, &mut out)?;
                    out.set_permissions(fs::Permissions::from_mode(mode & 0o777))?;
                    out.sync_all()?;
                }
            }
            // 链接最后创建，解包时不会借链接离开暂存目录
            for (path, target) in links { std::os::unix::fs::symlink(target, path)?; }
            for (path, mode) in dirs.into_iter().rev() {
                fs::set_permissions(path, fs::Permissions::from_mode(mode & 0o777))?;
            }
            let mut media_dirs = Vec::new();
            let mut stack = vec![(self.data.join("media"), stage.join("media"))];
            while let Some((src, dest)) = stack.pop() {
                p.check()?;
                let meta = fs::symlink_metadata(&src)?;
                if meta.is_dir() {
                    fs::create_dir(&dest)?;
                    for child in entries(&src)? {
                        let to = dest.join(child.file_name().unwrap());
                        stack.push((child, to));
                    }
                    media_dirs.push((dest, meta.permissions()));
                } else {
                    ensure!(meta.is_file() && meta.nlink() == 1, "媒体路径含链接或特殊文件");
                    let mut out = fs::File::create_new(&dest)?;
                    p.copy(fs::File::open(src)?, &mut out)?;
                    out.set_permissions(meta.permissions())?;
                    out.sync_all()?;
                }
            }
            for (path, mode) in media_dirs.into_iter().rev() { fs::set_permissions(path, mode)?; }
            fs::set_permissions(&stage, fs::metadata(&self.data)?.permissions())?;
            p.check()?;
            exchange(&stage, &self.data)
        })();
        let cleanup = fs::remove_dir_all(&stage);
        result?;
        cleanup.map_err(|e| anyhow::anyhow!("数据已切换，旧目录清理失败，{e}"))?;
        Ok(BackupEnd::Restored { unmade: Vec::new() })
    }
}

fn exchange(stage: &Path, data: &Path) -> Result<()> {
    use std::ffi::CString;
    use std::os::unix::ffi::OsStrExt;
    let a = CString::new(stage.as_os_str().as_bytes())?;
    let b = CString::new(data.as_os_str().as_bytes())?;
    // RENAME_EXCHANGE 失败时两个目录保留原位
    const RENAME_EXCHANGE: libc::c_uint = 2;
    let rc = unsafe { libc::syscall(libc::SYS_renameat2, libc::AT_FDCWD, a.as_ptr(),
        libc::AT_FDCWD, b.as_ptr(), RENAME_EXCHANGE) };
    if rc != 0 { return Err(std::io::Error::last_os_error().into()) }
    Ok(())
}

pub(super) fn list(volumes: &Volumes) -> Result<Vec<BackupEntry>> {
    let mut found = Vec::new();
    for dir in entries(&volumes.directory(STORE)?)? {
        let Some(name) = dir.file_name().and_then(|n| n.to_str()) else { continue };
        let Ok(item) = Snapshot::paths(volumes, name, true) else { continue };
        if !item.seal.is_file() { continue }
        found.push(BackupEntry { name: name.into(), place: Place::Storage,
            held: item.inspect().map(|(held, _)| held).map_err(|e| e.to_string()) });
    }
    Ok(found)
}

pub(super) fn delete(volumes: &Volumes, name: &str) -> Result<()> {
    let item = Snapshot::paths(volumes, name, true)?;
    ensure!(item.seal.is_file(), "找不到本实例的备份索引");
    let archive = item.folder.join("data.zip");
    if archive.try_exists()? { fs::remove_file(archive)?; }
    fs::remove_file(item.seal)?;
    if entries(&item.folder)?.is_empty() { fs::remove_dir(item.folder)?; }
    Ok(())
}

#[test]
fn verified_restore_preserves_media_and_rejects_modified_archives() -> Result<()> {
    let dir = std::env::temp_dir().join(format!("vb-backup-{}", std::process::id()));
    fs::create_dir(&dir)?;
    let root = dir.join("rootfs");
    fs::create_dir_all(root.join("data/user/0"))?;
    let volumes = Volumes::open(&root)?;
    let item = Snapshot::paths(&volumes, "20261217-080000", false)?;
    let note = root.join("data/user/0/note");
    let media = root.join("data/media/0/photo");
    fs::write(&note, "before")?;
    std::os::unix::fs::symlink("/data/user/0", root.join("data/data"))?;
    let p = Progress::default();
    item.save(&p, true, true)?;
    assert_eq!(list(&volumes)?.len(), 1);
    let other_root = dir.join("other/rootfs");
    fs::create_dir_all(other_root.join("data"))?;
    let other = Volumes::open(&other_root)?;
    let copied = Snapshot::paths(&other, &item.name, false)?;
    fs::create_dir(&copied.folder)?;
    fs::copy(item.folder.join("data.zip"), copied.folder.join("data.zip"))?;
    assert!(list(&other)?.is_empty());
    assert!(copied.restore(&p).is_err());
    fs::write(&media, "photo")?;
    fs::write(&note, "after")?;
    item.restore(&p)?;
    assert_eq!(fs::read_to_string(&note)?, "before");
    assert_eq!(fs::read_to_string(&media)?, "photo");
    assert_eq!(fs::read_link(root.join("data/data"))?, Path::new("/data/user/0"));
    fs::write(item.folder.join("data.zip"), "corrupt")?;
    fs::write(&note, "keep")?;
    assert!(item.restore(&p).is_err());
    assert_eq!(fs::read_to_string(&note)?, "keep");
    delete(&volumes, &item.name)?;
    assert!(list(&volumes)?.is_empty());
    p.stop.store(true, Ordering::Relaxed);
    assert!(item.save(&p, false, false).is_err());
    assert!(!item.folder.exists());
    fs::remove_dir_all(dir)?;
    Ok(())
}
