package io.a10vm.guestruntime;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.Test;

public class PackageInstallGateTest {
    @Test public void cancelIsVisibleUntilReset() {
        PackageInstallGate gate = new PackageInstallGate();
        assertFalse(gate.isCancelled());
        gate.cancel();
        assertTrue(gate.isCancelled());
        gate.reset();
        assertFalse(gate.isCancelled());
    }

    @Test public void destroysOnlyInstallRoles() {
        PackageInstallGate gate = new PackageInstallGate();
        Map<String, Process> children = new LinkedHashMap<>();
        StubProcess install = new StubProcess();
        StubProcess server = new StubProcess();
        children.put("install-commit", install);
        children.put("server", server);
        assertEquals(1, gate.cancelChildren(children));
        assertTrue(install.destroyed);
        assertFalse(server.destroyed);
    }

    private static final class StubProcess extends Process {
        boolean destroyed;
        @Override public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public InputStream getErrorStream() { return new ByteArrayInputStream(new byte[0]); }
        @Override public int waitFor() { return 0; }
        @Override public int exitValue() { return 0; }
        @Override public void destroy() { destroyed = true; }
        @Override public Process destroyForcibly() { destroyed = true; return this; }
    }
}
