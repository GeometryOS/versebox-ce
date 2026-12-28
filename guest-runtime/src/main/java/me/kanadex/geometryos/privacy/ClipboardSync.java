// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 VerseBox contributors
package me.kanadex.geometryos.privacy;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.os.PersistableBundle;
import android.util.Base64;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;

/*
 * 宿主和客体各在自己的主线程使用一份。窗口代次隔离迟到的帧，宿主版本解决双向同时复制。
 * 系统通知可能因文本分类重复到达。只记复制时间，不保留剪贴板正文。
 */
public final class ClipboardSync implements AutoCloseable {
    private static final int MAX_BYTES = 64 * 1024;
    private static final String MARK = "me.kanadex.versebox.clipboard.MIRRORED";
    private static final String LABEL = "VerseBox/clipboard";
    private final ClipboardManager clipboard;
    private final boolean host;
    private final Port port;
    private ClipboardManager.OnPrimaryClipChangedListener listener;
    private long epoch;
    private long version;
    private long lastStamp;
    private long confirmedStamp;
    private boolean writable;

    public interface Port {
        boolean allowed(boolean read);
        void send(String frame);
        void event(String state);
    }

    public ClipboardSync(ClipboardManager clipboard, boolean host, Port port) {
        this.clipboard = clipboard;
        this.host = host;
        this.port = port;
    }

    public void open(long session, boolean toGuest, boolean toHost) {
        close();
        if (session <= 0 || (!toGuest && !toHost)) return;
        epoch = session;
        version = 0;
        writable = host ? toHost : toGuest;
        if (host) port.send("C " + epoch + " " + (toGuest ? (toHost ? "BOTH" : "TO_GUEST") : "TO_HOST"));
        if (!(host ? toGuest : toHost) || !port.allowed(true)) return;
        ClipboardManager.OnPrimaryClipChangedListener next = () -> publish(session);
        try {
            clipboard.addPrimaryClipChangedListener(next);
            listener = next;
            if (host) {
                lastStamp = confirmedStamp;
                publish(session);
            } else {
                // 只转发本次聚焦后的客体复制。失焦时的内容不能在恢复时写回实体机。
                ClipDescription current = clipboard.getPrimaryClipDescription();
                lastStamp = current == null ? 0 : current.getTimestamp();
            }
        } catch (RuntimeException denied) {
            port.event("listen_failed");
        }
    }

    public void publish(long session) {
        if (listener == null || session != epoch || !port.allowed(true)) return;
        try {
            ClipDescription description = clipboard.getPrimaryClipDescription();
            if (!eligible(description) || seen(description)) return;
            ClipData clip = clipboard.getPrimaryClip();
            if (clip == null || clip.getItemCount() != 1) return;
            // 查描述和取内容是两次 Binder 调用，期间可能已换成敏感内容。
            description = clip.getDescription();
            if (!eligible(description) || seen(description)) return;
            ClipData.Item item = clip.getItemAt(0);
            CharSequence value = item.getText();
            if (item.getUri() != null || item.getIntent() != null ||
                    value == null || value.length() == 0 || value.length() > MAX_BYTES) return;
            byte[] data = value.toString().getBytes(StandardCharsets.UTF_8);
            if (data.length > MAX_BYTES || !port.allowed(true)) return;
            if (host) version++;
            lastStamp = description.getTimestamp();
            port.send("T " + epoch + " " + version + " " + Base64.encodeToString(data, Base64.NO_WRAP));
        } catch (RuntimeException denied) {
            port.event("read_failed");
        }
    }

    private boolean seen(ClipDescription description) {
        return lastStamp != 0 && lastStamp == description.getTimestamp();
    }

    private boolean eligible(ClipDescription description) {
        if (description == null || !description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN)) return false;
        PersistableBundle extras = description.getExtras();
        if (extras != null && (extras.getBoolean(MARK) || extras.getBoolean("android.content.extra.IS_SENSITIVE")))
            return false;
        CharSequence label = description.getLabel();
        return label == null || !(LABEL.contentEquals(label) || (host && label.toString().startsWith("VerseBox/")));
    }

    public void receive(String frame) {
        if (frame.length() > 90000) return;
        try {
            if (!host && frame.equals("C 0")) {
                close();
                return;
            }
            String[] fields = frame.split(" ", 4);
            if (host && fields.length == 3 && fields[0].equals("ACK")) {
                if (epoch != 0 && Long.parseLong(fields[1]) == epoch && Long.parseLong(fields[2]) == version)
                    confirmedStamp = lastStamp;
                return;
            }
            if (!host && fields.length == 3 && fields[0].equals("C")) {
                String mode = fields[2];
                open(Long.parseLong(fields[1]), mode.equals("BOTH") || mode.equals("TO_GUEST"),
                        mode.equals("BOTH") || mode.equals("TO_HOST"));
                return;
            }
            if (!writable || fields.length != 4 || !fields[0].equals("T") || Long.parseLong(fields[1]) != epoch)
                return;
            long base = Long.parseLong(fields[2]);
            // 实体机可能已经复制，系统的变更回调仍在主线程排队。
            if (host) publish(epoch);
            if ((host ? base != version : base <= version) || !port.allowed(false)) return;
            byte[] data = Base64.decode(fields[3], Base64.NO_WRAP);
            if (data.length == 0 || data.length > MAX_BYTES) return;
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
            ClipData clip = ClipData.newPlainText(LABEL, text);
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(MARK, true);
            clip.getDescription().setExtras(extras);
            clipboard.setPrimaryClip(clip);
            version = base;
            if (!host) port.send("ACK " + epoch + " " + version);
            port.event("submitted");
        } catch (IllegalArgumentException | CharacterCodingException invalid) {
            port.event("invalid_frame");
        } catch (RuntimeException denied) {
            port.event("write_failed");
        }
    }

    @Override public void close() {
        long old = epoch;
        epoch = 0;
        writable = false;
        if (listener != null) {
            try {
                clipboard.removePrimaryClipChangedListener(listener);
            } catch (RuntimeException denied) {
                port.event("detach_failed");
            }
            listener = null;
        }
        if (host && old != 0) port.send("C 0");
    }
}
