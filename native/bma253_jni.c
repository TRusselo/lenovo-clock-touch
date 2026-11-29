/* SPDX-License-Identifier: MIT
 * JNI helper for the Bosch BMA253 on /dev/i2c-0 (0x18) and the clock's touchscreen.
 *
 * Registers used:
 *   0x00 REG_BGW_CHIPID (expected 0xFA)
 *   0x0F REG_PMU_RANGE  (0x03 = +/-2g -> 62.5 mg/LSB, 0x05 = +/-4g -> 125 mg/LSB)
 *   0x2B REG_INT_9      (bits 7:6 tap_samp, bits 4:0 tap_th)
 *
 * Lenovo's peripheralman keeps /dev/i2c-0 open and polls the chip, so every
 * register read is a single I2C_RDWR transfer (pointer write + read with a
 * repeated start). Two separate write()/read() calls could be split by its
 * traffic and return the wrong register.
 */
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <linux/i2c-dev.h>
#include <linux/i2c.h>
#include <linux/input.h>
#include <poll.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>

#define BMA253_BUS_PATH "/dev/i2c-0"
#define BMA253_I2C_ADDR 0x18
#define BMA253_REG_CHIPID 0x00
#define BMA253_EXPECTED_CHIPID 0xFA
#define BMA253_REG_PMU_RANGE 0x0F
#define BMA253_REG_INT_9 0x2B
#define BMA253_REG_ACCD_X_LSB 0x02
#define RANGE_MASK 0x0F
#define INT9_MASK 0xDF /* bit 5 is reserved */

#define BITS_PER_LONG_ (sizeof(unsigned long) * 8)
#define NLONGS(x) (((x) + BITS_PER_LONG_ - 1) / BITS_PER_LONG_)
#define TEST_BIT(bit, array) (((array)[(bit) / BITS_PER_LONG_] >> ((bit) % BITS_PER_LONG_)) & 1UL)

static int i2c_read_reg(int fd, uint8_t reg) {
    uint8_t val = 0;
    struct i2c_msg msgs[2] = {
        { .addr = BMA253_I2C_ADDR, .flags = 0, .len = 1, .buf = &reg },
        { .addr = BMA253_I2C_ADDR, .flags = I2C_M_RD, .len = 1, .buf = &val },
    };
    struct i2c_rdwr_ioctl_data xfer = { .msgs = msgs, .nmsgs = 2 };
    if (ioctl(fd, I2C_RDWR, &xfer) != 2) {
        return -errno;
    }
    return (int)val;
}

static int i2c_write_reg(int fd, uint8_t reg, uint8_t val) {
    uint8_t buf[2] = {reg, val};
    struct i2c_msg msg = { .addr = BMA253_I2C_ADDR, .flags = 0, .len = 2, .buf = buf };
    struct i2c_rdwr_ioctl_data xfer = { .msgs = &msg, .nmsgs = 1 };
    if (ioctl(fd, I2C_RDWR, &xfer) != 1) {
        return -errno;
    }
    return 0;
}

static int open_bma253(void) {
    int fd = open(BMA253_BUS_PATH, O_RDWR | O_CLOEXEC);
    if (fd < 0) {
        return -errno;
    }
    int chip = i2c_read_reg(fd, BMA253_REG_CHIPID);
    if (chip < 0) {
        close(fd);
        return chip;
    }
    if (chip != BMA253_EXPECTED_CHIPID) {
        close(fd);
        return -ENODEV;
    }
    return fd;
}

/* Returns (range << 8) | int9, or -errno. */
static int read_config(int fd) {
    int range = i2c_read_reg(fd, BMA253_REG_PMU_RANGE);
    if (range < 0) return range;
    int int9 = i2c_read_reg(fd, BMA253_REG_INT_9);
    if (int9 < 0) return int9;
    return ((range & 0xFF) << 8) | (int9 & 0xFF);
}

static int matches(int packed, int range, int int9) {
    return (((packed >> 8) & RANGE_MASK) == (range & RANGE_MASK))
        && ((packed & INT9_MASK) == (int9 & INT9_MASK));
}

/* Returns 1 if it wrote, 0 if the chip already matched, or -errno. */
static int apply_config(int range, int int9, int force) {
    int fd = open_bma253();
    if (fd < 0) return fd;
    int packed = read_config(fd);
    if (packed < 0) {
        close(fd);
        return packed;
    }
    if (!force && matches(packed, range, int9)) {
        close(fd);
        return 0;
    }
    int rc = i2c_write_reg(fd, BMA253_REG_PMU_RANGE, (uint8_t)(range & 0xFF));
    if (rc == 0) rc = i2c_write_reg(fd, BMA253_REG_INT_9, (uint8_t)(int9 & 0xFF));
    if (rc < 0) {
        close(fd);
        return rc;
    }
    packed = read_config(fd);
    close(fd);
    if (packed < 0) return packed;
    return matches(packed, range, int9) ? 1 : -EIO;
}

JNIEXPORT jint JNICALL
Java_lenovotouch_Bma253Native_nativeReadConfig(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    int fd = open_bma253();
    if (fd < 0) return (jint)fd;
    int packed = read_config(fd);
    close(fd);
    return (jint)packed;
}

JNIEXPORT jint JNICALL
Java_lenovotouch_Bma253Native_nativeWriteConfig(JNIEnv *env, jclass clazz, jint range, jint int9) {
    (void)env;
    (void)clazz;
    int rc = apply_config(range, int9, 1);
    return (jint)(rc < 0 ? rc : 0);
}

JNIEXPORT jint JNICALL
Java_lenovotouch_Bma253Native_nativeApplyConfig(JNIEnv *env, jclass clazz, jint range, jint int9) {
    (void)env;
    (void)clazz;
    return (jint)apply_config(range, int9, 0);
}

/* --- Acceleration (read only) --- */

/* Opens the bus for repeated sample reads, after checking the chip ID. Returns the fd or -errno. */
JNIEXPORT jint JNICALL
Java_lenovotouch_Bma253Native_nativeOpenAccel(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return (jint)open_bma253();
}

/* Reads REG_PMU_RANGE through an fd from nativeOpenAccel. Returns the value or -errno. */
JNIEXPORT jint JNICALL
Java_lenovotouch_Bma253Native_nativeReadRange(JNIEnv *env, jclass clazz, jint fd) {
    (void)env;
    (void)clazz;
    return (jint)i2c_read_reg(fd, BMA253_REG_PMU_RANGE);
}

/*
 * Reads X, Y and Z in one transfer (0x02..0x07), so the three axes come from the same chip
 * update. Data is 12-bit, left-justified, two's complement. Fills out[0..2] with the signed
 * 12-bit counts and returns 0, or -errno.
 */
JNIEXPORT jint JNICALL
Java_lenovotouch_Bma253Native_nativeReadAccel(JNIEnv *env, jclass clazz, jint fd, jintArray out) {
    (void)clazz;
    uint8_t reg = BMA253_REG_ACCD_X_LSB;
    uint8_t buf[6] = {0};
    struct i2c_msg msgs[2] = {
        { .addr = BMA253_I2C_ADDR, .flags = 0, .len = 1, .buf = &reg },
        { .addr = BMA253_I2C_ADDR, .flags = I2C_M_RD, .len = 6, .buf = buf },
    };
    struct i2c_rdwr_ioctl_data xfer = { .msgs = msgs, .nmsgs = 2 };
    if (ioctl(fd, I2C_RDWR, &xfer) != 2) {
        return (jint)-errno;
    }
    jint v[3];
    for (int i = 0; i < 3; i++) {
        int16_t word = (int16_t)(((uint16_t)buf[2 * i + 1] << 8) | (buf[2 * i] & 0xF0));
        v[i] = (jint)(word >> 4);
    }
    (*env)->SetIntArrayRegion(env, out, 0, 3, v);
    return 0;
}

/* --- Touchscreen (read only) --- */

static int is_touchscreen(int fd) {
    unsigned long props[NLONGS(INPUT_PROP_CNT)];
    unsigned long abs_bits[NLONGS(ABS_CNT)];
    unsigned long key_bits[NLONGS(KEY_CNT)];
    memset(props, 0, sizeof(props));
    memset(abs_bits, 0, sizeof(abs_bits));
    memset(key_bits, 0, sizeof(key_bits));
    if (ioctl(fd, EVIOCGBIT(EV_ABS, sizeof(abs_bits)), abs_bits) < 0) return 0;
    if (ioctl(fd, EVIOCGBIT(EV_KEY, sizeof(key_bits)), key_bits) < 0) return 0;
    int direct = ioctl(fd, EVIOCGPROP(sizeof(props)), props) >= 0 && TEST_BIT(INPUT_PROP_DIRECT, props);
    int has_xy = TEST_BIT(ABS_MT_POSITION_X, abs_bits) || TEST_BIT(ABS_X, abs_bits);
    return direct && has_xy && TEST_BIT(BTN_TOUCH, key_bits);
}

/* Opens the first direct-touch input device, returning its fd or -errno. */
JNIEXPORT jint JNICALL
Java_lenovotouch_Bma253Native_nativeOpenTouch(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    int last_err = -ENOENT;
    for (int i = 0; i < 32; i++) {
        char path[32];
        snprintf(path, sizeof(path), "/dev/input/event%d", i);
        int fd = open(path, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
        if (fd < 0) {
            if (errno != ENOENT) last_err = -errno;
            continue;
        }
        if (is_touchscreen(fd)) return (jint)fd;
        close(fd);
    }
    return (jint)last_err;
}

static long long now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (long long)ts.tv_sec * 1000LL + ts.tv_nsec / 1000000LL;
}

/* Waits up to timeoutMs for a touch change. Returns 1 (finger down), 0 (all fingers up),
 * 2 (timeout) or -errno. */
JNIEXPORT jint JNICALL
Java_lenovotouch_Bma253Native_nativeWaitTouch(JNIEnv *env, jclass clazz, jint fd, jint timeoutMs) {
    (void)env;
    (void)clazz;
    long long deadline = now_ms() + timeoutMs;
    for (;;) {
        struct input_event ev;
        ssize_t n = read(fd, &ev, sizeof(ev));
        if (n == (ssize_t)sizeof(ev)) {
            if (ev.type == EV_KEY && ev.code == BTN_TOUCH) {
                return ev.value ? 1 : 0;
            }
            /* A finger moving sends a steady stream of other events: keep to the deadline. */
            if (now_ms() >= deadline) return 2;
            continue;
        }
        if (n < 0 && errno != EAGAIN && errno != EINTR) {
            return (jint)-errno;
        }
        long long left = deadline - now_ms();
        if (left <= 0) return 2;
        struct pollfd pfd = { .fd = fd, .events = POLLIN };
        int pr = poll(&pfd, 1, (int)left);
        if (pr == 0) return 2;
        if (pr < 0 && errno != EINTR) return (jint)-errno;
        if (pr > 0 && (pfd.revents & (POLLERR | POLLHUP | POLLNVAL))) return (jint)-EIO;
    }
}

JNIEXPORT void JNICALL
Java_lenovotouch_Bma253Native_nativeClose(JNIEnv *env, jclass clazz, jint fd) {
    (void)env;
    (void)clazz;
    if (fd >= 0) close(fd);
}
