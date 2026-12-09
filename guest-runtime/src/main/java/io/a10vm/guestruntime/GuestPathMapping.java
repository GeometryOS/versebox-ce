package io.a10vm.guestruntime;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;

/**
 * 把宿主目录以符号链接的形式挂进实例 rootfs，链接分两跳。
 *
 * 第一跳在 rootfs 的客体目录下，目标写在实例状态根（A10VM_STATE_ROOT）里；第二跳才指向宿主目录。
 * 客体路径层（GuestPaths::guestPath）遇到宿主路径前缀会把路径原样交回宿主，
 * 遇到客体绝对路径则会重新落回 rootfs，所以第一跳的目标必须是状态根里的路径，不能直接写宿主目录，
 * 否则链接会解析成自己。第二跳由内核跟随，直接落在宿主的真实目录上。
 *
 * 调用点是每台虚拟机启动前的准备阶段与规则的新增/编辑：rootfs 可能因 ROM 自愈被重建，
 * 规则每次启动都要重新落一遍；这里只保证幂等，不保存任何状态。
 * 真实文件与真实目录永不覆盖、永不删除，删除只作用于指向预期目标的那一个符号链接。
 */
public final class GuestPathMapping {
    private GuestPathMapping() {}

    /** 第二跳的存放目录，位于实例状态根下，随实例删除一起消失。 */
    public static final String LINKS_DIRECTORY = "path-mappings";

    public static final class Spec {
        public final String guestDirectory;
        public final String linkName;
        public final String hostPath;

        public Spec(String guestDirectory, String linkName, String hostPath) {
            this.guestDirectory = guestDirectory;
            this.linkName = linkName;
            this.hostPath = hostPath;
        }
    }

    public static void applyAll(File rootfs, File stateRoot, List<Spec> specs) throws IOException {
        for (Spec spec : specs) apply(rootfs, stateRoot, spec);
    }

    public static void apply(File rootfs, File stateRoot, Spec spec) throws IOException {
        Path root = rootfs.getCanonicalFile().toPath();
        Path state = stateRoot.getCanonicalFile().toPath();
        File host = new File(spec.hostPath);
        if (!host.isDirectory()) throw new IOException("宿主目录不可访问：" + spec.hostPath);
        Path target = target(root, spec.guestDirectory, spec.linkName);
        Path bridge = bridge(state, spec);
        link(bridge, host.getCanonicalFile().toPath(), "宿主目录");
        // 第一跳的目标保持状态根前缀（不取规范路径，规范路径会跟随第二跳变成宿主目录）。
        link(target, bridge.toAbsolutePath(), "虚拟机内链接");
    }

    public static void remove(File rootfs, File stateRoot, Spec spec) throws IOException {
        Path root = rootfs.getCanonicalFile().toPath();
        Path state = stateRoot.getCanonicalFile().toPath();
        Path target = target(root, spec.guestDirectory, spec.linkName);
        if (Files.isSymbolicLink(target)) Files.delete(target);
        Path bridge = bridge(state, spec);
        if (Files.isSymbolicLink(bridge)) Files.delete(bridge);
    }

    public static boolean isApplied(File rootfs, File stateRoot, Spec spec) {
        try {
            Path root = rootfs.getCanonicalFile().toPath();
            Path target = target(root, spec.guestDirectory, spec.linkName);
            Path bridge = bridge(stateRoot.getCanonicalFile().toPath(), spec);
            if (!Files.isSymbolicLink(target) || !Files.isSymbolicLink(bridge)) return false;
            String expectedHost = new File(spec.hostPath).getCanonicalPath();
            return Files.readSymbolicLink(bridge).toString().equals(expectedHost)
                && Files.readSymbolicLink(target).toString().equals(absolute(bridge));
        } catch (IOException failure) {
            return false;
        }
    }

    /** 幂等写一条链接：不存在就建，指向同一目标就不动，指向别处就重建，真实文件或目录一律拒绝。 */
    private static void link(Path path, Path desired, String what) throws IOException {
        Path value = desired.toAbsolutePath();
        if (Files.isSymbolicLink(path)) {
            if (Files.readSymbolicLink(path).toString().equals(value.toString())) return;
            Files.delete(path);
        } else if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(what + "位置已被真实文件或目录占用：" + path.getFileName());
        }
        if (path.getParent() != null) Files.createDirectories(path.getParent());
        Files.createSymbolicLink(path, value);
    }

    /**
     * 解析到 rootfs 内的目标位置。客体目录必须是绝对路径且不含 ..，
     * 拼完之后再复核一次，防止链接把写入点带出实例目录。
     */
    private static Path target(Path root, String guestDirectory, String linkName) throws IOException {
        String directory = guestDirectory == null ? "" : guestDirectory.trim();
        if (!directory.startsWith("/")) throw new IOException("虚拟机目录必须是绝对路径");
        if (directory.contains("..")) throw new IOException("虚拟机目录不能包含上级目录");
        String name = plain(linkName);
        Path parent = directory.equals("/") ? root : root.resolve(directory.substring(1));
        Path resolvedParent = parent.normalize();
        if (!resolvedParent.startsWith(root)) throw new IOException("虚拟机目录超出实例范围");
        Path target = resolvedParent.resolve(name).normalize();
        if (!target.startsWith(root) || target.equals(root)) throw new IOException("链接位置超出实例范围");
        return target;
    }

    private static Path bridge(Path stateRoot, Spec spec) throws IOException {
        String name = plain(spec.linkName);
        // 每条规则一个第二跳，删除一条不会连坐另一条指向同一宿主目录的规则。
        String id = name + "@" + digest8(spec.guestDirectory + "\n" + name + "\n" + spec.hostPath);
        Path directory = stateRoot.resolve(LINKS_DIRECTORY).normalize();
        if (!directory.startsWith(stateRoot)) throw new IOException("链接存放目录超出实例范围");
        Path bridge = directory.resolve(id).normalize();
        if (!bridge.startsWith(directory)) throw new IOException("链接存放位置超出实例范围");
        return bridge;
    }

    private static String plain(String value) throws IOException {
        String name = value == null ? "" : value.trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.indexOf('/') >= 0) {
            throw new IOException("链接名称不合法");
        }
        for (int i = 0; i < name.length(); i++) {
            if (name.charAt(i) == '\0') throw new IOException("链接名称不合法");
        }
        return name;
    }

    private static String absolute(Path path) {
        return path.toAbsolutePath().toString();
    }

    private static String digest8(String value) throws IOException {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder text = new StringBuilder();
            for (int i = 0; i < 4; i++) text.append(String.format(Locale.ROOT, "%02x", hash[i] & 255));
            return text.toString();
        } catch (java.security.NoSuchAlgorithmException failure) {
            throw new IOException("无法计算链接标识", failure);
        }
    }
}
