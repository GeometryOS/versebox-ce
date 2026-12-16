// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
/*
 * Skyward 的虚拟设备后端。一个实例的事件循环独占 App、帧缓冲和文件根。
 * 客体绝对路径逐段解析，路径映射和系统层不作为可写分区。
 */
use anyhow::{Result, bail, ensure};
use skyward_files as files;
use skyward_info::{Boot, Cpu, DeviceInfo, Storage};
use skyward_ui::{App, Canvas, Fonts, Lang, app::*, fmt, settings::Settings};
use skyward_vab::SnapshotState;
use std::fs;
use std::os::unix::fs::MetadataExt;
use std::path::{Component, Path, PathBuf};
use std::sync::atomic::AtomicBool;
use std::time::{SystemTime, UNIX_EPOCH};

const UNSUPPORTED: &str = "此操作需要虚拟机未提供的设备或分区";
const PARTITIONS: [&str; 7] = ["data", "cache", "system", "system_ext", "product", "vendor", "odm"];

struct Volumes(PathBuf);

impl Volumes {
    fn resolve(&self, guest: &str, write: bool) -> Result<PathBuf> {
        let mut parts = Path::new(guest).components();
        ensure!(parts.next() == Some(Component::RootDir), "需要客体绝对路径");
        let mut path = self.0.clone();
        for (i, part) in parts.enumerate() {
            let Component::Normal(name) = part else { bail!("不能离开当前分区") };
            if i == 0 {
                ensure!(PARTITIONS.iter().any(|p| name == *p), "未提供此分区");
                ensure!(!write || name == "data" || name == "cache", "系统分区只读");
            }
            path.push(name);
            let meta = fs::symlink_metadata(&path)?;
            ensure!(meta.is_dir() || meta.is_file() && meta.nlink() == 1, "不跟随链接或设备节点");
        }
        ensure!(!write || path != self.0, "不能修改根目录");
        Ok(path)
    }

    fn writable_entry(&self, guest: &str) -> Result<PathBuf> {
        let path = self.resolve(guest, true)?;
        ensure!(path.parent() != Some(&self.0), "不能修改分区根目录");
        Ok(path)
    }

    fn screenshot(&self, screen: &Canvas, zone: usize) -> Result<Shot> {
        let mut at = self.resolve("/data/media/0", true)?;
        for name in ["DCIM", "Screenshots"] {
            at.push(name);
            match fs::create_dir(&at) {
                Err(e) if e.kind() == std::io::ErrorKind::AlreadyExists => {
                    ensure!(fs::symlink_metadata(&at)?.is_dir(), "相册路径异常");
                }
                result => result?,
            }
        }
        let ms = SystemTime::now().duration_since(UNIX_EPOCH)?.as_millis();
        let path = at.join(fmt::screenshot_name(ms as i64, zone));
        let file = fs::File::create_new(&path)?;
        if let Err(error) = screen.write_png(file) {
            let _ = fs::remove_file(path);
            return Err(error)
        }
        Ok(Shot::Album)
    }

    fn list(&self, guest: &str) -> Result<Vec<FileRow>> {
        let path = self.resolve(guest, false)?;
        let mut rows = Vec::new();
        for entry in fs::read_dir(&path)? {
            let entry = entry?;
            let Ok(name) = entry.file_name().into_string() else { continue };
            if path == self.0 && !PARTITIONS.contains(&name.as_str()) { continue }
            let meta = fs::symlink_metadata(entry.path())?;
            let kind = if meta.is_dir() {
                FileKind::Folder { items: fs::read_dir(entry.path()).ok().map(Iterator::count) }
            } else if meta.is_file() && meta.nlink() == 1 {
                FileKind::File
            } else {
                continue
            };
            rows.push(FileRow { name, kind, size: meta.len(), modified: meta.mtime(),
                mode: meta.mode(), uid: meta.uid(), gid: meta.gid() });
        }
        rows.sort_by_cached_key(|r| (!matches!(r.kind, FileKind::Folder { .. }), r.name.to_lowercase()));
        Ok(rows)
    }

    fn wipe(&self, part: Part) -> Result<()> {
        let paths: &[&str] = match part {
            Part::Data => &["/data"],
            Part::Cache => &["/cache"],
            Part::Media => &["/data/media"],
            Part::AppData => &["/data/data", "/data/user", "/data/user_de"],
            Part::Art => &["/data/dalvik-cache"],
            Part::Logs => &["/data/anr", "/data/tombstones", "/data/system/dropbox"],
            Part::SystemCaches => &["/data/system/package_cache", "/data/resource-cache"],
            Part::Updates => &["/data/ota_package", "/data/ota"],
            Part::AppCaches => &["/data/data", "/data/user", "/data/user_de"],
            Part::Metadata => bail!("{UNSUPPORTED}"),
        };
        let mut children = Vec::new();
        let mut found = false;
        for name in paths {
            let Ok(dir) = self.resolve(name, true) else { continue };
            found = true;
            if part == Part::AppCaches {
                let users = if *name == "/data/data" { vec![dir] } else { dirs(&dir)? };
                for user in users {
                    for app in dirs(&user)? {
                        for cache in ["cache", "code_cache"] {
                            let p = app.join(cache);
                            if fs::symlink_metadata(&p).is_ok_and(|m| m.is_dir()) {
                                children.extend(entries(&p)?);
                            }
                        }
                    }
                }
            } else {
                children.extend(entries(&dir)?);
            }
        }
        ensure!(found, "实例没有对应目录");
        files::delete(&children, &AtomicBool::new(false), &mut |_| {})
    }
}

fn entries(path: &Path) -> Result<Vec<PathBuf>> {
    fs::read_dir(path)?.map(|v| Ok(v?.path())).collect()
}

fn dirs(path: &Path) -> Result<Vec<PathBuf>> {
    Ok(entries(path)?.into_iter().filter(|p| fs::symlink_metadata(p).is_ok_and(|m| m.is_dir())).collect())
}

fn timestamp() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_secs() as i64
}

struct Recovery {
    app: App,
    fonts: Fonts,
    screen: Canvas,
    info: DeviceInfo,
    volumes: Volumes,
    settings: PathBuf,
    saved: Settings,
    clock: String,
    exit: i32,
}

impl Recovery {
    fn start(config: &str) -> Result<Box<Self>> {
        let fields: Vec<_> = config.split('\0').collect();
        let [root, resources, model, os, version, kernel, width, height, dpi, cores, ram, total, free, entry] =
            fields[..] else { bail!("恢复参数不完整") };
        let (w, h, dpi): (u32,u32,u32) = (width.parse()?, height.parse()?, dpi.parse()?);
        ensure!(w > 0 && h > 0 && dpi > 0 && u64::from(w)*u64::from(h) <= 12_000_000, "分辨率超出范围");
        let assets = Path::new(resources);
        let fonts = Fonts::load(assets.join("MiSansVF.ttf"), 0, assets.join("KirkMono-Regular.ttf"))?;
        let volumes = Volumes(PathBuf::from(root));
        ensure!(volumes.0.canonicalize()? == volumes.0 && volumes.0.is_dir(), "实例目录异常");
        let settings = volumes.0.parent().unwrap().join("skyward-settings.json");
        let kept = fs::read_to_string(&settings).ok().and_then(|s| Settings::read(&s).ok());
        let start = match entry { "home" => Screen::Home, "files" => Screen::Files, _ => bail!("未知入口") };
        let scale = (dpi as f32 / 160.0).min(w as f32 / 320.0).min(h as f32 / 480.0);
        let mut app = App::new(start, w, h, scale);
        app.take_settings(kept.as_ref(), Some(Lang::for_locale("zh-CN")?));
        match volumes.resolve("/data", false) {
            Ok(_) => app.data_waiting(None),
            Err(e) => app.data_failed(e.to_string()),
        }
        let info = DeviceInfo {
            model: model.into(), codename: "versebox".into(), soc: None,
            cpu: Cpu { cores: cores.parse()?, max_khz: None }, ram_kib: ram.parse()?,
            panel: Some((w,h)), screen: None, os_version: Some(os.into()), android: Some(version.into()),
            locale: None, security_patch: None, kernel: kernel.into(),
            storage: Storage { total: total.parse()?, free: Some(free.parse()?) }, battery: None,
            slot: None, snapshot: SnapshotState::None, boot: Boot { unlocked: None, verified: None },
        };
        let effects = app.arrive();
        let mut vm = Box::new(Self { saved: app.settings(), settings, app, fonts, info, volumes,
            screen: Canvas::new(w,h), clock: String::new(), exit: 0 });
        vm.handle(effects, 0);
        Ok(vm)
    }

    fn refresh_folder(&mut self, name: String) {
        let rows = self.volumes.list(&name).map_err(|e| e.to_string());
        self.app.set_files(name, rows, timestamp());
    }

    fn erase(&mut self, parts: Vec<Part>, now: u64) {
        self.app.erase_started(parts.contains(&Part::Data), false, parts.clone());
        for part in parts {
            self.app.erase_at(part);
            if let Err(e) = self.volumes.wipe(part) {
                self.app.erase_ended(Err(EraseStop::Failed(part, e.to_string())), now);
                return
            }
        }
        self.app.erase_ended(Ok(()), now);
    }

    fn handle(&mut self, effects: Vec<Effect>, now: u64) {
        for fx in effects {
            match fx {
                Effect::Haptic | Effect::Ticks | Effect::Cancel | Effect::Dismiss => (),
                Effect::ReadDir(name) => self.refresh_folder(name),
                Effect::ReadPlace(place, name) => {
                    let rows = if place == Place::Storage {
                        self.volumes.list(&format!("/data/media/0/{name}")).map_err(|e| e.to_string())
                    } else { Err(UNSUPPORTED.into()) };
                    self.app.set_place(place, name, rows, timestamp());
                }
                Effect::ReadMounts => {
                    let rows = PARTITIONS.iter().filter_map(|&p| {
                        let point = format!("/{p}");
                        self.volumes.resolve(&point, false).ok().map(|_| MountRow {
                            base: p.into(), point, mounted: true, holders: vec!["VerseBox".into()],
                        })
                    }).collect();
                    self.app.set_mounts(Ok(rows));
                }
                Effect::ReadSlots => self.app.set_boot_slots(Err("虚拟机使用单系统目录".into())),
                Effect::ReadFilesystems => self.app.set_filesystems(Err(UNSUPPORTED.into())),
                Effect::ReadSystems => self.app.set_systems(Err(UNSUPPORTED.into())),
                Effect::OpenText(path) => {
                    let result = self.volumes.resolve(&path, false)
                        .and_then(|p| files::read_up_to(&p, skyward_ui::editor::MAX_BYTES));
                    self.app.text_opened(&self.fonts, path, result.map_err(|e| e.to_string()), now);
                }
                Effect::SaveText { path, text } => {
                    let result = self.volumes.writable_entry(&path).and_then(|p| files::replace(&p, text.as_bytes()));
                    self.app.text_saved(result.map_err(|e| e.to_string()), now);
                    self.refresh_folder(self.app.state.files.path.clone());
                }
                Effect::SetMode { path, mode } => {
                    let result = self.volumes.writable_entry(&path).and_then(|p| files::set_mode(&p, mode & 0o777));
                    self.app.mode_set(mode, result.map_err(|e| e.to_string()), now);
                    self.refresh_folder(self.app.state.files.path.clone());
                }
                Effect::Rename { path, name } => {
                    let result = self.volumes.writable_entry(&path).and_then(|p| files::rename(&p, &name));
                    self.app.renamed(result.map(|_| ()).map_err(|e| if e.is::<files::Taken>() {
                        RenameRefused::Taken
                    } else { RenameRefused::Failed(e.to_string()) }), now);
                    self.refresh_folder(self.app.state.files.path.clone());
                }
                Effect::Delete(path) => {
                    self.app.file_job_started(FileTask::Delete { path: path.clone() });
                    let result = self.volumes.writable_entry(&path)
                        .and_then(|p| files::delete(&[p], &AtomicBool::new(false), &mut |_| {}));
                    self.finish_job(result, now);
                }
                Effect::Paste { op, path, into, clash } => {
                    let result = self.paste(op, &path, &into, clash);
                    if result.as_ref().is_err_and(|e| e.is::<files::Taken>()) {
                        self.app.file_clash(op, path.clone(), into, vec![path]);
                        continue
                    }
                    self.app.file_job_started(match op {
                        FileOp::Copy => FileTask::Copy { path, into },
                        FileOp::Move => FileTask::Move { path, into },
                    });
                    self.finish_job(result, now);
                }
                Effect::FactoryReset => self.erase(vec![Part::Data], now),
                Effect::Wipe(parts) => self.erase(parts.into_iter().map(|p| match p {
                    Wipe::All => Part::Data, Wipe::Cache => Part::Cache, Wipe::Logs => Part::Logs,
                    Wipe::Art => Part::Art, Wipe::Updates => Part::Updates, Wipe::Media => Part::Media,
                    Wipe::AppData => Part::AppData, Wipe::AppCaches => Part::AppCaches,
                    Wipe::SystemCaches => Part::SystemCaches,
                }).collect(), now),
                Effect::Reboot(Target::PowerOff) => self.exit = 2,
                Effect::Reboot(Target::System) => self.exit = 3,
                Effect::Reboot(Target::Recovery) => self.exit = 4,
                Effect::FileTransfer(on) => self.app.file_transfer_failed(on, UNSUPPORTED, now),
                Effect::Screenshot { .. } => {
                    let result = self.volumes.screenshot(&self.screen, self.app.state.time_zone);
                    self.app.screenshot_saved(result.map_err(|e| e.to_string()), now);
                }
                Effect::FindBackups { .. } => {
                    self.app.set_backups(Vec::new());
                    self.app.report(UNSUPPORTED, now);
                }
                _ => self.app.report(UNSUPPORTED, now),
            }
        }
    }

    fn finish_job(&mut self, result: Result<()>, now: u64) {
        self.app.file_job_ended(match result {
            Ok(_) => JobEnd::Done, Err(e) => JobEnd::Failed(e.to_string())
        }, now);
        self.refresh_folder(self.app.state.files.path.clone());
    }

    fn paste(&self, op: FileOp, path: &str, into: &str, clash: Option<ClashChoice>) -> Result<()> {
        let source = self.volumes.writable_entry(path)?;
        let dest = self.volumes.resolve(into, true)?;
        ensure!(!dest.starts_with(&source) && source.parent() != Some(&dest), "请选择其他目录");
        let target = dest.join(source.file_name().unwrap());
        ensure!(!source.starts_with(&target), "不能覆盖上级目录");
        let mut pending = vec![source.clone()];
        while let Some(path) = pending.pop() {
            let meta = fs::symlink_metadata(&path)?;
            if meta.is_dir() {
                pending.extend(entries(&path)?);
            } else {
                ensure!(meta.is_file() && meta.nlink() == 1, "目录包含链接或设备节点");
            }
        }
        let clash = match clash {
            Some(ClashChoice::KeepBoth) => files::Clash::KeepBoth,
            Some(ClashChoice::Replace) => files::Clash::Replace,
            Some(ClashChoice::Skip) => files::Clash::Skip,
            None => files::Clash::Refuse,
        };
        let run = match op { FileOp::Copy => files::copy, FileOp::Move => files::move_into };
        run(&[source], &dest, clash, files::Ownership::Kept, &AtomicBool::new(false), &mut |_| {})
    }

    fn step(&mut self, action: i32, x: f32, y: f32, now: u64) -> i32 {
        let event = match action {
            0 => Some(Touch::Down(x,y)), 1 => Some(Touch::Up), 2 => Some(Touch::Move(x,y)), _ => None,
        };
        if let Some(t) = event {
            let effects = self.app.touch(t, &self.fonts, now);
            self.handle(effects, now);
        }
        let effects = self.app.tick(now);
        self.handle(effects, now);
        let clock = fmt::clock(timestamp(), self.app.state.time_zone);
        if clock != self.clock { self.clock = clock; self.app.redraw(); }
        if self.exit != 0 { return self.exit }
        if !self.app.take_dirty() { return 0 }
        let settings = self.app.settings();
        if settings != self.saved {
            let temp = self.settings.with_extension("tmp");
            match fs::write(&temp, settings.text()).and_then(|_| fs::rename(temp, &self.settings)) {
                Ok(_) => self.saved = settings, Err(e) => self.app.report(&e.to_string(), now),
            }
        }
        self.app.compose(&mut self.screen, &self.fonts, &self.info, &self.clock, now);
        1
    }
}

#[cfg(target_os = "android")]
mod android {
    use super::*;
    use jni_sys::{JNIEnv, jobject};
    use std::panic::{catch_unwind, AssertUnwindSafe};

    // 缓冲区的所有权在调用线程，指针只在这次 JNI 调用内有效
    unsafe fn buffer<'a>(env: *mut JNIEnv, buf: jobject) -> &'a mut [u8] {
        unsafe {
            let api = &(**env).v1_4;
            let len = (api.GetDirectBufferCapacity)(env, buf);
            let data = (api.GetDirectBufferAddress)(env, buf);
            assert!(len > 0 && !data.is_null());
            std::slice::from_raw_parts_mut(data.cast(), len as usize)
        }
    }

    #[unsafe(no_mangle)]
    pub unsafe extern "system" fn Java_me_kanadex_geometryos_recovery_Skyward_open(
        env: *mut JNIEnv, _: jobject, buf: jobject,
    ) -> i64 {
        catch_unwind(|| {
            let data = unsafe { buffer(env, buf) };
            match std::str::from_utf8(data).map_err(anyhow::Error::from).and_then(Recovery::start) {
                Ok(vm) => Box::into_raw(vm) as i64,
                Err(e) => {
                    let message = e.to_string();
                    let n = message.len().min(data.len());
                    data[..n].copy_from_slice(&message.as_bytes()[..n]);
                    -(n as i64)
                }
            }
        }).unwrap_or(0)
    }

    #[unsafe(no_mangle)]
    pub unsafe extern "system" fn Java_me_kanadex_geometryos_recovery_Skyward_step(
        env: *mut JNIEnv, _: jobject, handle: i64, buf: jobject, action: i32, x: f32, y: f32, now: i64,
    ) -> i32 {
        catch_unwind(AssertUnwindSafe(|| {
            let vm = unsafe { &mut *(handle as *mut Recovery) };
            let result = vm.step(action, x, y, now as u64);
            if result == 1 {
                unsafe { buffer(env, buf) }.copy_from_slice(&vm.screen.data);
            }
            result
        })).unwrap_or(-1)
    }

    #[unsafe(no_mangle)]
    pub unsafe extern "system" fn Java_me_kanadex_geometryos_recovery_Skyward_close(
        _: *mut JNIEnv, _: jobject, handle: i64,
    ) {
        drop(unsafe { Box::from_raw(handle as *mut Recovery) });
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn boot_touch_and_instance_storage() -> Result<()> {
        let root = std::env::temp_dir().join(format!("versebox-rec-{}", std::process::id()));
        fs::create_dir(&root)?;
        let guest = root.join("rootfs");
        fs::create_dir_all(guest.join("data/media/0"))?;
        fs::create_dir_all(guest.join("data/dalvik-cache"))?;
        fs::create_dir_all(guest.join("system"))?;
        let other = root.join("other");
        fs::write(&other, "other")?;
        std::os::unix::fs::symlink(&root, guest.join("data/link"))?;
        fs::write(guest.join("data/dalvik-cache/a"), "art")?;
        let config = [guest.to_str().unwrap(), "../build/upstream/resources/fonts", "test", "Android", "15",
            "test", "720", "1440", "320", "4", "1024", "500", "200", "home"].join("\0");
        let mut vm = Recovery::start(&config)?;
        assert_eq!(vm.step(-1,0.,0.,0), 1);
        assert!(vm.screen.data.windows(4).any(|p| p != &vm.screen.data[..4]));
        let hit = vm.app.frame(&vm.fonts, &vm.info).hits.iter()
            .find(|h| matches!(h.action, Action::Open(Screen::Wipe))).expect("wipe control");
        let (x,y) = hit.rect.centre();
        vm.step(0,x,y,100);
        vm.step(1,x,y,170);
        vm.step(-1,x,y,600);
        assert_eq!(vm.app.screen(), Screen::Wipe);
        assert!(vm.volumes.resolve("/data/link/other", false).is_err());
        assert!(vm.volumes.resolve("/data/../other", true).is_err());
        assert!(vm.volumes.resolve("/system", true).is_err());
        assert!(vm.volumes.writable_entry("/data").is_err());
        vm.handle(vec![Effect::Screenshot { storage: true }], 660);
        let shots = entries(&guest.join("data/media/0/DCIM/Screenshots"))?;
        assert_eq!(&fs::read(&shots[0])?[..8], b"\x89PNG\r\n\x1a\n");
        fs::create_dir_all(guest.join("data/a/a"))?;
        assert!(vm.paste(FileOp::Move, "/data/a/a", "/data", Some(ClashChoice::Replace)).is_err());
        assert!(guest.join("data/a/a").is_dir());
        std::os::unix::fs::symlink(&other, guest.join("data/a/link"))?;
        assert!(vm.paste(FileOp::Copy, "/data/a", "/data/media", None).is_err());
        fs::write(guest.join("data/media/0/note"), "Skyward")?;
        vm.paste(FileOp::Copy, "/data/media/0/note", "/data", None)?;
        assert_eq!(fs::read_to_string(guest.join("data/note"))?, "Skyward");
        vm.handle(vec![Effect::Wipe(vec![Wipe::Art])], 700);
        assert!(!guest.join("data/dalvik-cache/a").exists());
        assert!(guest.join("data/media/0").exists());
        let mut imported = Recovery::start(&config.replace("\0home", "\0files"))?;
        assert_eq!(imported.app.screen(), Screen::Files);
        assert_eq!(imported.step(-1,0.,0.,0), 1);
        imported.handle(vec![Effect::Reboot(Target::System)], 100);
        assert_eq!(imported.step(-1,0.,0.,101), 3);
        assert_eq!(fs::read_to_string(other)?, "other");
        fs::remove_dir_all(root)?;
        Ok(())
    }
}
