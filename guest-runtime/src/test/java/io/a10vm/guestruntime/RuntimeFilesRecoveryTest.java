package io.a10vm.guestruntime;

import android.content.Context;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
public final class RuntimeFilesRecoveryTest {
    private static DesktopProfile profile(int sdk, boolean media, String... services) throws Exception {
        JSONArray declared = new JSONArray();
        for (String service : services)
            declared.put(new JSONObject().put("role", service).put("logical", service));
        return new DesktopProfile(new JSONObject().put("frameworkSdk", sdk)
                .put("runtimeProfile", new JSONObject().put("media", media).put("services", declared)));
    }

    @Test
    public void unrelatedMediaProfilesKeepTheirInputSurfaceDefaults() throws Exception {
        for (DesktopProfile other : Arrays.asList(
                profile(28, false, "media-codec"), profile(29, false, "media-codec"),
                profile(29, true), profile(28, true),
                profile(36, false, "media-codec"), profile(35, false, "media"),
                profile(35, true, "media-codec"), profile(35, false, "media-codec", "media-omx"),
                new DesktopProfile(new JSONObject()))) {
            List<String> lines = new ArrayList<>();
            assertFalse(GuestRuntime.configureDisplayProperties(lines, 480, other));
            assertEquals(Arrays.asList("ro.sf.lcd_density=480"), lines);
        }
    }

    private static JSONObject redroid10Inputs() throws Exception {
        return new JSONObject().put("frameworkSdk", 29).put("files", new JSONArray()
                .put(new JSONObject().put("logical", "media-omx").put("source", "project-a10"))
                .put(new JSONObject().put("logical", "media-codec").put("source", "redroid10"))
                .put(new JSONObject().put("logical", "libsfplugin_ccodec.so").put("source", "redroid10")));
    }

    @Test
    public void android10UsesLocalInputOnlyForItsFullRedroidCodecBridge() throws Exception {
        DesktopProfile q = new DesktopProfile(redroid10Inputs());
        List<String> lines = new ArrayList<>();
        assertTrue(GuestRuntime.configureDisplayProperties(lines, 420, q));
        assertFalse(GuestRuntime.configureDisplayProperties(lines, 480, q));
        assertEquals(Arrays.asList("ro.sf.lcd_density=480", "debug.stagefright.c2inputsurface=-1"), lines);

        for (int i = 0; i < 3; ++i) {
            JSONObject other = redroid10Inputs();
            other.getJSONArray("files").getJSONObject(i).put("source", "vendor");
            assertFalse(new DesktopProfile(other).needsLocalCodecInputSurface());
        }
        for (int sdk : new int[]{28, 35, 36})
            assertFalse(new DesktopProfile(redroid10Inputs().put("frameworkSdk", sdk)).needsLocalCodecInputSurface());
        JSONObject reduced = redroid10Inputs().put("runtimeProfile", new JSONObject().put("media", false));
        assertFalse(new DesktopProfile(reduced).needsLocalCodecInputSurface());

        List<String> custom = new ArrayList<>(Arrays.asList("# display", " debug.stagefright.c2inputsurface = 1"));
        assertFalse(GuestRuntime.configureDisplayProperties(custom, 420, q));
        assertEquals(Arrays.asList("# display", " debug.stagefright.c2inputsurface = 1", "ro.sf.lcd_density=420"), custom);
    }

    @Test
    public void displayPropertiesKeepRomOverridesAcrossRestoresAndRepeatedStarts() throws Exception {
        DesktopProfile software = profile(35, false, "media", "media-codec");
        List<String> original = Arrays.asList("ro.sf.lcd_density=320", "other=1");
        List<String> first = new ArrayList<>(original);
        assertTrue(GuestRuntime.configureDisplayProperties(first, 600, software));
        assertFalse(GuestRuntime.configureDisplayProperties(first, 600, software));
        assertEquals(Arrays.asList("ro.sf.lcd_density=600", "other=1",
                "debug.stagefright.c2inputsurface=-1"), first);
        List<String> restored = new ArrayList<>(original);
        assertTrue(GuestRuntime.configureDisplayProperties(restored, 600, software));
        assertEquals(first, restored);
        List<String> custom = new ArrayList<>(Arrays.asList("debug.stagefright.c2inputsurface=0"));
        assertFalse(GuestRuntime.configureDisplayProperties(custom, 420, software));
        assertEquals(Arrays.asList("debug.stagefright.c2inputsurface=0", "ro.sf.lcd_density=420"), custom);
    }

    @Test
    public void installDataRestoresMissingAndChangedFilesFromRomPayload() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File testRoot = Files.createTempDirectory(context.getCacheDir().toPath(), "instance-repair-").toFile();
        try {
            File romRoot = new File(testRoot, "rom");
            File source = new File(romRoot, "payload/rootfs/system/build.prop");
            source.getParentFile().mkdirs();
            byte[] original = "ro.build.version.release=15".getBytes(StandardCharsets.UTF_8);
            Files.write(source.toPath(), original);
            String sha = sha256(original);
            JSONObject item = new JSONObject()
                    .put("name", "payload/rootfs/system/build.prop")
                    .put("bytes", original.length)
                    .put("sha256", sha);
            JSONObject manifest = new JSONObject()
                    .put("guestSdk", 29)
                    .put("payloadRoot", "payload/")
                    .put("data", new JSONArray().put(item))
                    .put("files", new JSONArray());
            Files.write(new File(romRoot, "versebox_inputs.json").toPath(),
                    manifest.toString().getBytes(StandardCharsets.UTF_8));

            File instanceRoot = new File(testRoot, "instance/vm");
            context.getApplicationInfo().nativeLibraryDir = new File(testRoot, "native").getAbsolutePath();
            new File(context.getApplicationInfo().nativeLibraryDir).mkdirs();
            RuntimeFiles files = new RuntimeFiles(
                    context,
                    instanceRoot,
                    new StartupLog(new File(testRoot, "logs"), "CI fixture"),
                    "versebox_inputs.json",
                    29,
                    "Android 10",
                    romRoot);
            files.installData();

            File restored = new File(instanceRoot, "rootfs/system/build.prop");
            assertEquals(sha, sha256(Files.readAllBytes(restored.toPath())));
            Files.write(restored.toPath(), "corrupt".getBytes(StandardCharsets.UTF_8));
            files.installData();
            assertEquals(sha, sha256(Files.readAllBytes(restored.toPath())));
        } finally {
            deleteTree(testRoot);
        }
    }

    private static String sha256(byte[] bytes) throws Exception {
        StringBuilder result = new StringBuilder();
        for (byte value : MessageDigest.getInstance("SHA-256").digest(bytes)) {
            result.append(String.format("%02x", value & 0xff));
        }
        return result.toString();
    }

    private static void deleteTree(File root) throws Exception {
        if (!root.exists()) return;
        try (java.util.stream.Stream<java.nio.file.Path> paths = Files.walk(root.toPath())) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (java.io.IOException failure) {
                    throw new java.io.UncheckedIOException(failure);
                }
            });
        }
    }
}
