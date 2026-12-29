#ifndef UINPUT_DEVICE_H
#define UINPUT_DEVICE_H

#include <stdbool.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct {
    int mouse_fd;
    int key_fd;
} uinput_ctx_t;

/* Initialize virtual mouse + virtual TV remote keyboard via /dev/uinput */
bool uinput_init(uinput_ctx_t *ctx);

/* Destroy virtual devices and close fds */
void uinput_destroy(uinput_ctx_t *ctx);

/* Emit relative mouse movement and/or wheel scroll */
void uinput_mouse_move(uinput_ctx_t *ctx, int dx, int dy, int wheel);

/* Emit mouse button (BTN_LEFT / BTN_RIGHT) press/release */
void uinput_mouse_button(uinput_ctx_t *ctx, uint16_t btn_code, bool down);

/* Emit TV remote key press/release */
void uinput_key_event(uinput_ctx_t *ctx, uint16_t key_code, bool down);

/* Emit quick press + release pulse for a key */
void uinput_key_pulse(uinput_ctx_t *ctx, uint16_t key_code);

#ifdef __cplusplus
}
#endif

#endif /* UINPUT_DEVICE_H */
