package io.a10vm.guestruntime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class GuestPathMappingTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private File rootfs;
    private File stateRoot;
    private File host;

    @Before public void setUp() throws IOException {
        rootfs = temporary.newFolder("rootfs");
        stateRoot = temporary.newFolder("state");
        host = temporary.newFolder("host-folder");
        Files.createDirectories(new File(rootfs, "storage/emulated/0").toPath());
        Assume.assumeTrue("当前文件系统不允许创建符号链接", supportsSymlinks());
    }

    private boolean supportsSymlinks() {
        try {
            Path probe = new File(temporary.getRoot(), "probe-link").toPath();
            Files.createSymbolicLink(probe, host.toPath());
            Files.delete(probe);
            return true;
        } catch (IOException | UnsupportedOperationException failure) {
            return false;
        }
    }

    private GuestPathMapping.Spec spec() {
        return new GuestPathMapping.Spec("/storage/emulated/0", "DCIM", host.getPath());
    }

    @Test public void applyCreatesTwoHopsThroughTheStateRoot() throws IOException {
        GuestPathMapping.apply(rootfs, stateRoot, spec());
        Path link = new File(rootfs, "storage/emulated/0/DCIM").toPath();
        assertTrue(Files.isSymbolicLink(link));

        // 第一跳必须指向状态根：客体路径层只对宿主前缀直接放行，指向宿主目录会被重新落回 rootfs。
        String firstHop = Files.readSymbolicLink(link).toString();
        assertTrue(firstHop.startsWith(stateRoot.getCanonicalPath()));

        Path bridge = new File(firstHop).toPath();
        assertTrue(Files.isSymbolicLink(bridge));
        assertEquals(host.getCanonicalPath(), Files.readSymbolicLink(bridge).toString());
        assertTrue(GuestPathMapping.isApplied(rootfs, stateRoot, spec()));
    }

    @Test public void applyIsIdempotent() throws IOException {
        GuestPathMapping.apply(rootfs, stateRoot, spec());
        GuestPathMapping.apply(rootfs, stateRoot, spec());
        assertTrue(GuestPathMapping.isApplied(rootfs, stateRoot, spec()));
    }

    @Test public void applyRefusesToOverwriteRealDirectory() throws IOException {
        Files.createDirectories(new File(rootfs, "storage/emulated/0/DCIM").toPath());
        boolean failed = false;
        try {
            GuestPathMapping.apply(rootfs, stateRoot, spec());
        } catch (IOException expected) {
            failed = true;
        }
        assertTrue(failed);
        assertFalse(Files.isSymbolicLink(new File(rootfs, "storage/emulated/0/DCIM").toPath()));
    }

    @Test public void removeDeletesBothHopsAndKeepsHostData() throws IOException {
        GuestPathMapping.apply(rootfs, stateRoot, spec());
        GuestPathMapping.remove(rootfs, stateRoot, spec());
        assertFalse(Files.exists(new File(rootfs, "storage/emulated/0/DCIM").toPath(), LinkOption.NOFOLLOW_LINKS));
        assertTrue(host.isDirectory());
        assertFalse(GuestPathMapping.isApplied(rootfs, stateRoot, spec()));
    }

    @Test public void differentGuestDirectoriesGetDifferentBridges() throws IOException {
        Files.createDirectories(new File(rootfs, "storage/emulated/0/Download").toPath());
        GuestPathMapping.Spec first = spec();
        GuestPathMapping.Spec second = new GuestPathMapping.Spec("/storage/emulated/0/Download", "DCIM", host.getPath());
        GuestPathMapping.apply(rootfs, stateRoot, first);
        GuestPathMapping.apply(rootfs, stateRoot, second);
        String link = Files.readSymbolicLink(new File(rootfs, "storage/emulated/0/Download/DCIM").toPath()).toString();
        assertTrue(Files.isSymbolicLink(new File(link).toPath()));
        GuestPathMapping.remove(rootfs, stateRoot, first);
        assertTrue(Files.isSymbolicLink(new File(link).toPath()));
    }

    @Test public void rejectsTraversalOutsideInstance() {
        boolean failed = false;
        try {
            GuestPathMapping.apply(rootfs, stateRoot, new GuestPathMapping.Spec("/../escape", "x", host.getPath()));
        } catch (IOException expected) {
            failed = true;
        }
        assertTrue(failed);
    }

    @Test public void rejectsMissingHostDirectory() {
        boolean failed = false;
        try {
            GuestPathMapping.apply(rootfs, stateRoot,
                new GuestPathMapping.Spec("/storage/emulated/0", "gone", new File(host, "missing").getPath()));
        } catch (IOException expected) {
            failed = true;
        }
        assertTrue(failed);
    }
}
