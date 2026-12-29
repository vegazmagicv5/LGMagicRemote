#include "uinput_device.h"

#include <errno.h>
#include <fcntl.h>
#include <linux/input.h>
#include <linux/uinput.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

static int open_uinput(void) {
    int fd = open("/dev/uinput", O_WRONLY | O_NONBLOCK);
    if (fd < 0) {
        fd = open("/dev/input/uinput", O_WRONLY | O_NONBLOCK);
    }
    return fd;
}

static bool create_uinput_device(int fd, const char *name, uint16_t vendor, uint16_t product) {
#ifdef UI_DEV_SETUP
    struct uinput_setup usetup;
    memset(&usetup, 0, sizeof(usetup));
    usetup.id.bustype = BUS_VIRTUAL;
    usetup.id.vendor  = vendor;
    usetup.id.product = product;
    usetup.id.version = 1;
    snprintf(usetup.name, sizeof(usetup.name), "%s", name);

    if (ioctl(fd, UI_DEV_SETUP, &usetup) == 0 && ioctl(fd, UI_DEV_CREATE) == 0) {
        return true;
    }
#endif
    /* Legacy fallback for older Amlogic/Android kernels or 32-bit compat layer */
    struct uinput_user_dev udev;
    memset(&udev, 0, sizeof(udev));
    snprintf(udev.name, sizeof(udev.name), "%s", name);
    udev.id.bustype = BUS_VIRTUAL;
    udev.id.vendor  = vendor;
    udev.id.product = product;
    udev.id.version = 1;

    if (write(fd, &udev, sizeof(udev)) != (ssize_t)sizeof(udev)) {
        return false;
    }
    return ioctl(fd, UI_DEV_CREATE) == 0;
}

static void emit_event(int fd, uint16_t type, uint16_t code, int32_t value) {
    if (fd < 0) return;
    struct input_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.type  = type;
    ev.code  = code;
    ev.value = value;
    ssize_t unused = write(fd, &ev, sizeof(ev));
    (void)unused;
}

static int init_virtual_mouse(void) {
    int fd = open_uinput();
    if (fd < 0) return -1;

    ioctl(fd, UI_SET_EVBIT, EV_KEY);
    ioctl(fd, UI_SET_KEYBIT, BTN_LEFT);
    ioctl(fd, UI_SET_KEYBIT, BTN_RIGHT);
    ioctl(fd, UI_SET_KEYBIT, BTN_MIDDLE);

    ioctl(fd, UI_SET_EVBIT, EV_REL);
    ioctl(fd, UI_SET_RELBIT, REL_X);
    ioctl(fd, UI_SET_RELBIT, REL_Y);
    ioctl(fd, UI_SET_RELBIT, REL_WHEEL);
#ifdef REL_HWHEEL
    ioctl(fd, UI_SET_RELBIT, REL_HWHEEL);
#endif
    ioctl(fd, UI_SET_EVBIT, EV_SYN);

    if (!create_uinput_device(fd, "LG Magic Pointer Mouse", 0x043E, 0x9A01)) {
        close(fd);
        return -1;
    }
    return fd;
}

static int init_virtual_keyboard(void) {
    int fd = open_uinput();
    if (fd < 0) return -1;

    ioctl(fd, UI_SET_EVBIT, EV_KEY);
    ioctl(fd, UI_SET_EVBIT, EV_SYN);

    static const uint16_t keys[] = {
        KEY_0, KEY_1, KEY_2, KEY_3, KEY_4, KEY_5, KEY_6, KEY_7, KEY_8, KEY_9,
        KEY_ENTER, KEY_UP, KEY_DOWN, KEY_LEFT, KEY_RIGHT,
        KEY_BACK, KEY_HOMEPAGE, KEY_MENU, KEY_SETUP,
        KEY_VOLUMEUP, KEY_VOLUMEDOWN, KEY_MUTE,
        KEY_CHANNELUP, KEY_CHANNELDOWN,
        KEY_PLAY, KEY_PAUSE, KEY_PLAYPAUSE,
        KEY_POWER, KEY_SLEEP,
        KEY_RED, KEY_GREEN, KEY_YELLOW, KEY_BLUE,
        KEY_LIST, KEY_PROGRAM, KEY_CHANNEL, KEY_FAVORITES,
        KEY_SWITCHVIDEOMODE, KEY_CONTEXT_MENU,
        KEY_PROG1, KEY_PROG2, KEY_PROG3, KEY_PROG4,
#ifdef KEY_VOICECOMMAND
        KEY_VOICECOMMAND,
#endif
    };

    for (size_t i = 0; i < sizeof(keys) / sizeof(keys[0]); i++) {
        ioctl(fd, UI_SET_KEYBIT, keys[i]);
    }

    if (!create_uinput_device(fd, "LG Magic Pointer Remote", 0x043E, 0x9A02)) {
        close(fd);
        return -1;
    }
    return fd;
}

bool uinput_init(uinput_ctx_t *ctx) {
    if (!ctx) return false;
    ctx->mouse_fd = init_virtual_mouse();
    ctx->key_fd   = init_virtual_keyboard();
    if (ctx->mouse_fd < 0 || ctx->key_fd < 0) {
        uinput_destroy(ctx);
        return false;
    }
    return true;
}

void uinput_destroy(uinput_ctx_t *ctx) {
    if (!ctx) return;
    if (ctx->mouse_fd >= 0) {
        ioctl(ctx->mouse_fd, UI_DEV_DESTROY);
        close(ctx->mouse_fd);
        ctx->mouse_fd = -1;
    }
    if (ctx->key_fd >= 0) {
        ioctl(ctx->key_fd, UI_DEV_DESTROY);
        close(ctx->key_fd);
        ctx->key_fd = -1;
    }
}

void uinput_mouse_move(uinput_ctx_t *ctx, int dx, int dy, int wheel) {
    if (!ctx || ctx->mouse_fd < 0) return;
    if (dx == 0 && dy == 0 && wheel == 0) return;

    struct input_event evs[4];
    int n = 0;
    memset(evs, 0, sizeof(evs));

    if (dx != 0) {
        evs[n].type = EV_REL;
        evs[n].code = REL_X;
        evs[n].value = dx;
        n++;
    }
    if (dy != 0) {
        evs[n].type = EV_REL;
        evs[n].code = REL_Y;
        evs[n].value = dy;
        n++;
    }
    if (wheel != 0) {
        evs[n].type = EV_REL;
        evs[n].code = REL_WHEEL;
        evs[n].value = wheel;
        n++;
    }
    evs[n].type = EV_SYN;
    evs[n].code = SYN_REPORT;
    evs[n].value = 0;
    n++;

    ssize_t unused = write(ctx->mouse_fd, evs, (size_t)n * sizeof(evs[0]));
    (void)unused;
}

void uinput_mouse_button(uinput_ctx_t *ctx, uint16_t btn_code, bool down) {
    if (!ctx || ctx->mouse_fd < 0) return;
    emit_event(ctx->mouse_fd, EV_KEY, btn_code, down ? 1 : 0);
    emit_event(ctx->mouse_fd, EV_SYN, SYN_REPORT, 0);
}

void uinput_key_event(uinput_ctx_t *ctx, uint16_t key_code, bool down) {
    if (!ctx || ctx->key_fd < 0 || key_code == 0) return;
    emit_event(ctx->key_fd, EV_KEY, key_code, down ? 1 : 0);
    emit_event(ctx->key_fd, EV_SYN, SYN_REPORT, 0);
}

void uinput_key_pulse(uinput_ctx_t *ctx, uint16_t key_code) {
    if (!ctx || ctx->key_fd < 0 || key_code == 0) return;
    uinput_key_event(ctx, key_code, true);
    uinput_key_event(ctx, key_code, false);
}
