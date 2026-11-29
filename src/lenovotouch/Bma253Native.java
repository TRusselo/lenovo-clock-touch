// SPDX-License-Identifier: MIT
package lenovotouch;

/**
 * JNI bridge to {@code libbma253.so}. Used only inside the root helper ({@link Bma253Cli}),
 * because {@code /dev/i2c-0} and {@code /dev/input/*} are not readable by Kiosk Satellite itself.
 */
public final class Bma253Native {
    private static volatile boolean loaded;

    private Bma253Native() {}

    public static synchronized void load(String libraryPath) {
        if (!loaded) {
            System.load(libraryPath);
            loaded = true;
        }
    }

    /** Returns {@code (rangeReg << 8) | int9Reg}, or negative {@code -errno} on failure. */
    public static int readConfig() {
        return nativeReadConfig();
    }

    /** Always writes REG_PMU_RANGE (0x0F) and REG_INT_9 (0x2B), returning 0 on success or {@code -errno}. */
    public static int writeConfig(int rangeReg, int int9Reg) {
        return nativeWriteConfig(rangeReg, int9Reg);
    }

    /** Writes only if the chip differs. Returns 1 if written, 0 if it already matched, or {@code -errno}. */
    public static int applyConfig(int rangeReg, int int9Reg) {
        return nativeApplyConfig(rangeReg, int9Reg);
    }

    /** Opens the touchscreen input device read only. Returns its fd or {@code -errno}. */
    public static int openTouch() {
        return nativeOpenTouch();
    }

    /** Returns 1 (finger down), 0 (all fingers up), 2 (timeout) or {@code -errno}. */
    public static int waitTouch(int fd, int timeoutMs) {
        return nativeWaitTouch(fd, timeoutMs);
    }

    public static void close(int fd) {
        nativeClose(fd);
    }

    private static native int nativeReadConfig();
    private static native int nativeWriteConfig(int rangeReg, int int9Reg);
    private static native int nativeApplyConfig(int rangeReg, int int9Reg);
    private static native int nativeOpenTouch();
    private static native int nativeWaitTouch(int fd, int timeoutMs);
    private static native void nativeClose(int fd);
}
