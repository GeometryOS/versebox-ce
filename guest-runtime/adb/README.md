# VerseBox network adbd

The host runtime builds one TCP daemon for each guest ABI level. The source snapshot in `aosp/` comes from Android `platform/system/core` at `1dea9a052b7f214c10a77d5ed6ffd3602722a817`. It includes the portable adb transport, fdevent, shell, sync, forwarding and the required base and libcutils support sources. Retain upstream headers and [NOTICE](aosp/adb/NOTICE). A release build requires neither an AOSP checkout nor a ROM source tree.

VerseBox changes the daemon entry point, transport lifecycle hooks, key approval and Linux/NDK build dependencies. The shell calls execve directly so the guest filesystem can select its linker. USB, init, root, remount, reboot and Android system service management are outside this target. No global JDWP control socket is opened. Per-app Java debugging still requires guest-side registration.

The parent starts the executable through the selected guest linker. Standard input accepts transport decisions from the parent. Standard output reports listener readiness, errno, authentication exchanges and peer lifetimes. Keep logs on stderr. EOF on the control pipe terminates the daemon. The Android build uses NDK 29, static libc++, PIE and 16 KiB alignment. The Linux build exercises the same transport with the SDK client on loopback.

SYNC v1 receives a path and mode. File and directory creation keep the owner assigned by the guest filesystem. Requesting an ownership change with both IDs unset can still write an ownership attribute and fail on Android. The build checks the sync object for ownership calls.

The unframed exec service carries binary stdout. It keeps the raw PTY for disconnect handling and discards the separate diagnostic stream. Use shell v2 for stderr and exit codes. The legacy shell continues to use its combined stream.

See [build and test contracts](../../doc/NETWORK-ADB.md).
