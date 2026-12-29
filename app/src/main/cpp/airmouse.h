#ifndef AIRMOUSE_H
#define AIRMOUSE_H

#include "lg_protocol.h"

#include <stdbool.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct {
    float sensitivity_x;      /* px per rad (default 1400.0) */
    float sensitivity_y;      /* px per rad (default 1400.0) */
    float shake_threshold;    /* deg/s angular speed to wake pointer (default 260.0) */
    float deadzone_dps;       /* deg/s micro-jitter deadzone (default 0.7) */
    float auto_hide_sec;      /* seconds of stillness before hiding pointer (0 = never) */
    bool  always_pointer;     /* stay in pointer mode even after D-pad or timeout */
    bool  invert_x;
    bool  invert_y;
    bool  invert_wheel;
    bool  swap_axes;
} airmouse_config_t;

typedef struct {
    bool  initialized;
    float x_prev;
    float dx_prev;
} airmouse_one_euro_t;

typedef struct {
    int   dx;                 /* relative mouse X pixels */
    int   dy;                 /* relative mouse Y pixels */
    int   wheel;              /* mouse scroll wheel (pointer mode) */
    bool  pointer_mode;       /* current pointer mode state */
    bool  pointer_mode_changed;

    /* Keyboard/button outputs */
    bool     has_button_change;
    bool     btn_left_down;   /* true while wheel-click held in pointer mode */
    bool     btn_left_changed;
    uint16_t key_released;    /* Linux KEY_* code released, or 0 */
    uint16_t key_pressed;     /* Linux KEY_* code pressed, or 0 */
    uint16_t wheel_key_pulse; /* KEY_UP or KEY_DOWN pulse in button mode, or 0 */
} airmouse_output_t;

typedef struct {
    airmouse_config_t    cfg;
    lg_scd_calibration_t cal;

    bool  pointer_mode;
    float gyro_bias[3];       /* learned raw gyro bias counts */
    bool  bias_seeded;
    int   still_frames;

    /* Gravity (up) vector estimate in device frame */
    float up[3];
    bool  gravity_ready;
    bool  gravity_confirmed;

    /* Sub-pixel fractional accumulators */
    float accum_x;
    float accum_y;

    /* One-Euro adaptive low-pass filter state for cursor velocity */
    airmouse_one_euro_t euro_x;
    airmouse_one_euro_t euro_y;

    /* Inactivity tracking for auto-hide */
    float idle_sec;

    /* Shake hysteresis */
    int   shake_frames;

    /* Button state tracking */
    uint16_t active_button;
    uint16_t active_linux_key;
    bool     left_click_held;

    /* Diagnostics */
    float last_omega_dps;
} airmouse_state_t;

void airmouse_config_default(airmouse_config_t *cfg);
void airmouse_init(airmouse_state_t *st, const airmouse_config_t *cfg);
void airmouse_set_calibration(airmouse_state_t *st, const lg_scd_calibration_t *cal);
void airmouse_set_config(airmouse_state_t *st, const airmouse_config_t *cfg);
void airmouse_recalibrate_bias(airmouse_state_t *st);
void airmouse_set_pointer_mode(airmouse_state_t *st, bool enabled);

/* Process a parsed 0xFD report and produce mouse + button events */
void airmouse_process(airmouse_state_t *st, const lg_motion_report_t *rep, airmouse_output_t *out);

#ifdef __cplusplus
}
#endif

#endif /* AIRMOUSE_H */
