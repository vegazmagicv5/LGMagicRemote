#include "airmouse.h"

#include <math.h>
#include <string.h>

#ifdef __linux__
#include <linux/input-event-codes.h>
#else
#define KEY_UP   103
#define KEY_DOWN 108
#endif

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

static const float RAD_TO_DEG = (float)(180.0 / M_PI);
static const float GRAVITY_MS2 = 9.80665f;

static const float ONE_EURO_MIN_CUTOFF = 3.5f;
static const float ONE_EURO_BETA = 0.025f;
static const float ONE_EURO_D_CUTOFF = 1.5f;
static const float DEADZONE_RAMP_WIDTH_DPS = 1.2f;

static float clampf_01(float v) {
    if (v < 0.0f) return 0.0f;
    if (v > 1.0f) return 1.0f;
    return v;
}

static float one_euro_alpha(float cutoff, float dt) {
    float tau = 1.0f / (2.0f * (float)M_PI * cutoff);
    return 1.0f / (1.0f + tau / dt);
}

static float one_euro_filter(airmouse_one_euro_t *f, float x, float dt,
                             float min_cutoff, float beta, float d_cutoff) {
    if (!f->initialized) {
        f->initialized = true;
        f->x_prev = x;
        f->dx_prev = 0.0f;
        return x;
    }

    float dx = (x - f->x_prev) / dt;
    float a_d = one_euro_alpha(d_cutoff, dt);
    float dx_hat = a_d * dx + (1.0f - a_d) * f->dx_prev;

    float cutoff = min_cutoff + beta * fabsf(dx_hat);
    float a = one_euro_alpha(cutoff, dt);
    float x_hat = a * x + (1.0f - a) * f->x_prev;

    f->x_prev = x_hat;
    f->dx_prev = dx_hat;
    return x_hat;
}

static void reset_pointer_filters(airmouse_state_t *st) {
    st->accum_x = 0.0f;
    st->accum_y = 0.0f;
    memset(&st->euro_x, 0, sizeof(st->euro_x));
    memset(&st->euro_y, 0, sizeof(st->euro_y));
}

static void mat3_mul_vec3(const float m[9], const float v[3], float out[3]) {
    out[0] = m[0] * v[0] + m[1] * v[1] + m[2] * v[2];
    out[1] = m[3] * v[0] + m[4] * v[1] + m[5] * v[2];
    out[2] = m[6] * v[0] + m[7] * v[1] + m[8] * v[2];
}

static float vec3_norm(const float v[3]) {
    return sqrtf(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
}

static bool vec3_normalize(float v[3]) {
    float n = vec3_norm(v);
    if (!isfinite(n) || n < 1e-6f) return false;
    v[0] /= n;
    v[1] /= n;
    v[2] /= n;
    return true;
}

static void vec3_cross(const float a[3], const float b[3], float out[3]) {
    out[0] = a[1] * b[2] - a[2] * b[1];
    out[1] = a[2] * b[0] - a[0] * b[2];
    out[2] = a[0] * b[1] - a[1] * b[0];
}

static float vec3_dot(const float a[3], const float b[3]) {
    return a[0] * b[0] + a[1] * b[1] + a[2] * b[2];
}

void airmouse_config_default(airmouse_config_t *cfg) {
    if (!cfg) return;
    cfg->sensitivity_x   = 1500.0f;
    cfg->sensitivity_y   = 1500.0f;
    cfg->shake_threshold = 220.0f;
    cfg->deadzone_dps    = 0.4f;
    cfg->auto_hide_sec   = 6.0f;
    cfg->always_pointer  = false;
    cfg->invert_x        = false;
    cfg->invert_y        = false;
    cfg->invert_wheel    = false;
    cfg->swap_axes       = false;
}

void airmouse_init(airmouse_state_t *st, const airmouse_config_t *cfg) {
    if (!st) return;
    memset(st, 0, sizeof(*st));
    if (cfg) {
        st->cfg = *cfg;
    } else {
        airmouse_config_default(&st->cfg);
    }
    lg_scd_init_default(&st->cal);
    st->pointer_mode = true; /* start active for immediate feedback on connect */
    st->up[0] = 0.0f;
    st->up[1] = 0.0f;
    st->up[2] = 1.0f;
}

void airmouse_set_calibration(airmouse_state_t *st, const lg_scd_calibration_t *cal) {
    if (!st || !cal) return;
    st->cal = *cal;
    st->gravity_ready = false;
    st->gravity_confirmed = false;
    reset_pointer_filters(st);
}

void airmouse_set_config(airmouse_state_t *st, const airmouse_config_t *cfg) {
    if (!st || !cfg) return;
    st->cfg = *cfg;
    if (st->cfg.always_pointer) {
        st->pointer_mode = true;
        st->idle_sec = 0.0f;
    }
}

void airmouse_recalibrate_bias(airmouse_state_t *st) {
    if (!st) return;
    st->bias_seeded = false;
    st->still_frames = 0;
    st->gyro_bias[0] = 0.0f;
    st->gyro_bias[1] = 0.0f;
    st->gyro_bias[2] = 0.0f;
    st->gravity_ready = false;
    st->gravity_confirmed = false;
    reset_pointer_filters(st);
}

void airmouse_set_pointer_mode(airmouse_state_t *st, bool enabled) {
    if (!st) return;
    st->pointer_mode = enabled;
    st->idle_sec = 0.0f;
    reset_pointer_filters(st);
}

static bool is_dpad_or_mode_exit_button(uint16_t code) {
    if (code == LG_BTN_NONE || code == LG_BTN_WHEEL_CLICK || lg_is_stream_marker(code)) {
        return false;
    }
    /* Match webOS: directional keys and navigation buttons dismiss pointer mode */
    return code == LG_BTN_UP ||
           code == LG_BTN_DOWN ||
           code == LG_BTN_LEFT ||
           code == LG_BTN_RIGHT;
}

void airmouse_process(airmouse_state_t *st, const lg_motion_report_t *rep, airmouse_output_t *out) {
    if (!st || !rep || !out) return;
    memset(out, 0, sizeof(*out));

    bool prev_pointer_mode = st->pointer_mode;
    const float dt = (st->cal.sample_dt >= 0.001f && st->cal.sample_dt <= 0.1f)
                         ? st->cal.sample_dt
                         : 0.01f;

    /* 1. Handle button changes (even during voice mode frames) */
    uint16_t btn = rep->button_code;
    if (lg_is_stream_marker(btn)) {
        /* Stream markers don't change physical key state */
        btn = st->active_button;
    }

    if (btn != st->active_button) {
        out->has_button_change = true;

        /* Release previous key or left click */
        if (st->left_click_held) {
            st->left_click_held = false;
            out->btn_left_changed = true;
            out->btn_left_down = false;
        }
        if (st->active_linux_key != 0) {
            out->key_released = st->active_linux_key;
            st->active_linux_key = 0;
        }

        st->active_button = btn;

        if (btn != LG_BTN_NONE) {
            if (is_dpad_or_mode_exit_button(btn) && !st->cfg.always_pointer) {
                st->pointer_mode = false;
                reset_pointer_filters(st);
            }

            if (btn == LG_BTN_WHEEL_CLICK && st->pointer_mode) {
                st->left_click_held = true;
                out->btn_left_changed = true;
                out->btn_left_down = true;
                st->idle_sec = 0.0f;
            } else {
                uint16_t key = lg_button_to_linux_key(btn);
                if (key != 0) {
                    st->active_linux_key = key;
                    out->key_pressed = key;
                }
            }
        }
    }

    /* 2. Handle scroll wheel */
    if (rep->wheel_delta != 0) {
        /* Rolling the scroll wheel wakes pointer mode (just like webOS!) */
        if (!st->pointer_mode && st->cfg.always_pointer) {
            st->pointer_mode = true;
        }
        int delta = (int)rep->wheel_delta;
        if (st->cfg.invert_wheel) delta = -delta;

        if (st->pointer_mode) {
            out->wheel = delta;
            st->idle_sec = 0.0f;
        } else {
            /* In button mode, wheel scrolls UP/DOWN or wakes pointer if user scrolls */
            out->wheel_key_pulse = (delta > 0) ? KEY_UP : KEY_DOWN;
        }
    }

    /* 3. Process IMU only during active motion stream (state 1, or state 0 on clones/MR22) */
    if (rep->stream_state != LG_STREAM_STATE_VOICE) {
        float raw_g[3] = { (float)rep->gyro_x, (float)rep->gyro_y, (float)rep->gyro_z };
        float raw_a[3] = { (float)rep->accel_x, (float)rep->accel_y, (float)rep->accel_z };

        /* Subtract learned gyro zero-rate bias */
        float corr_g[3] = {
            raw_g[0] - st->gyro_bias[0],
            raw_g[1] - st->gyro_bias[1],
            raw_g[2] - st->gyro_bias[2]
        };

        /* Map raw counts into device frame: omega (rad/s), accel (m/s^2 or unit) */
        float omega[3];
        float accel[3];
        mat3_mul_vec3(st->cal.gyro_matrix, corr_g, omega);
        mat3_mul_vec3(st->cal.accel_matrix, raw_a, accel);

        float omega_mag_rad = vec3_norm(omega);
        float omega_mag_dps = omega_mag_rad * RAD_TO_DEG;
        st->last_omega_dps = omega_mag_dps;

        /* Stillness detection for runtime gyro auto-bias & gravity confirmation */
        bool is_still = (omega_mag_dps < 4.5f);
        if (is_still) {
            st->still_frames++;
            /* Learn gyro bias smoothly once still for >= 15 frames (~150ms) */
            if (!st->bias_seeded && st->still_frames >= 10) {
                st->gyro_bias[0] = raw_g[0];
                st->gyro_bias[1] = raw_g[1];
                st->gyro_bias[2] = raw_g[2];
                st->bias_seeded = true;
            } else if (st->still_frames >= 15) {
                const float alpha = 0.03f;
                st->gyro_bias[0] += alpha * (raw_g[0] - st->gyro_bias[0]);
                st->gyro_bias[1] += alpha * (raw_g[1] - st->gyro_bias[1]);
                st->gyro_bias[2] += alpha * (raw_g[2] - st->gyro_bias[2]);
            }
        } else {
            st->still_frames = 0;
        }

        /* Gravity / Up vector tracking (specific force points UP when stationary) */
        float accel_norm = vec3_norm(accel);
        bool accel_trustworthy = (accel_norm > 1e-4f);
        if (accel_trustworthy && st->cal.accel_scale_valid) {
            /* Reject samples > 0.15g away from 1g */
            float diff_g = fabsf(accel_norm - GRAVITY_MS2) / GRAVITY_MS2;
            if (diff_g > 0.15f) {
                accel_trustworthy = false;
            }
        }

        if (st->gravity_ready) {
            /* Propagate up vector by gyro: du/dt = -omega x u */
            float oxu[3];
            vec3_cross(omega, st->up, oxu);
            st->up[0] -= oxu[0] * dt;
            st->up[1] -= oxu[1] * dt;
            st->up[2] -= oxu[2] * dt;
            vec3_normalize(st->up);
        }

        if (accel_trustworthy) {
            float acc_up[3] = { accel[0], accel[1], accel[2] };
            if (vec3_normalize(acc_up)) {
                if (!st->gravity_ready) {
                    st->up[0] = acc_up[0];
                    st->up[1] = acc_up[1];
                    st->up[2] = acc_up[2];
                    st->gravity_ready = true;
                } else if (is_still && st->still_frames >= 8) {
                    st->up[0] = acc_up[0];
                    st->up[1] = acc_up[1];
                    st->up[2] = acc_up[2];
                    st->gravity_confirmed = true;
                } else {
                    float gain = st->gravity_confirmed ? 0.02f : 0.12f;
                    st->up[0] += gain * (acc_up[0] - st->up[0]);
                    st->up[1] += gain * (acc_up[1] - st->up[1]);
                    st->up[2] += gain * (acc_up[2] - st->up[2]);
                    vec3_normalize(st->up);
                }
            }
        }

        /* Shake detection to wake pointer mode */
        if (!st->pointer_mode) {
            if (omega_mag_dps >= st->cfg.shake_threshold) {
                st->shake_frames++;
                if (st->shake_frames >= 3) {
                    st->pointer_mode = true;
                    st->shake_frames = 0;
                    st->idle_sec = 0.0f;
                    reset_pointer_filters(st);
                }
            } else {
                st->shake_frames = 0;
            }
        }

        /* Compute pointer delta if in pointer mode */
        if (st->pointer_mode) {
            float vx_rad = 0.0f;
            float vy_rad = 0.0f;

            /*
             * Pointing axis p = (0, 1, 0) in device frame.
             * Tip velocity direction from angular velocity omega is: v = omega x p = (-omega_z, 0, omega_x).
             * Projecting onto screen basis (right = normalize(p x up), screen_up = right x p)
             * cancels roll around p and keeps left/right horizontal even when wrist is tilted!
             */
            const float p[3] = { 0.0f, 1.0f, 0.0f };
            float v[3];
            vec3_cross(omega, p, v); /* v = (-omega[2], 0, omega[0]) */

            if (st->gravity_ready) {
                float right[3];
                vec3_cross(p, st->up, right); /* right = (up_z, 0, -up_x) */
                if (vec3_normalize(right)) {
                    float screen_up[3];
                    vec3_cross(right, p, screen_up);
                    vec3_normalize(screen_up);

                    /* Screen +X is right, Screen +Y is down (negative screen_up) */
                    vx_rad = vec3_dot(v, right);
                    vy_rad = -vec3_dot(v, screen_up);
                } else {
                    /* Remote pointing straight up/down: fall back to raw Z / X */
                    vx_rad = -omega[2];
                    vy_rad = -omega[0];
                }
            } else {
                /* Pre-gravity fallback for immediate feedback */
                vx_rad = -omega[2];
                vy_rad = -omega[0];
            }

            if (st->cfg.swap_axes) {
                float tmp = vx_rad;
                vx_rad = vy_rad;
                vy_rad = tmp;
            }
            if (st->cfg.invert_x) vx_rad = -vx_rad;
            if (st->cfg.invert_y) vy_rad = -vy_rad;

            /* One-Euro adaptive low-pass filter on angular cursor velocity (rad/s) */
            float filt_vx = one_euro_filter(&st->euro_x, vx_rad, dt,
                                            ONE_EURO_MIN_CUTOFF, ONE_EURO_BETA, ONE_EURO_D_CUTOFF);
            float filt_vy = one_euro_filter(&st->euro_y, vy_rad, dt,
                                            ONE_EURO_MIN_CUTOFF, ONE_EURO_BETA, ONE_EURO_D_CUTOFF);

            /* Smoothstep micro-tremor deadzone (default 0.7..2.0 deg/s ramp) */
            float speed_rad = sqrtf(filt_vx * filt_vx + filt_vy * filt_vy);
            float speed_dps = speed_rad * RAD_TO_DEG;
            float dz_lo = st->cfg.deadzone_dps;

            if (dz_lo > 0.0f) {
                float dz_hi = dz_lo + DEADZONE_RAMP_WIDTH_DPS;
                if (speed_dps <= dz_lo) {
                    filt_vx = 0.0f;
                    filt_vy = 0.0f;
                    speed_rad = 0.0f;
                    st->idle_sec += dt;
                } else if (speed_dps < dz_hi) {
                    float t = (speed_dps - dz_lo) / (dz_hi - dz_lo);
                    float ramp = t * t * (3.0f - 2.0f * t);
                    filt_vx *= ramp;
                    filt_vy *= ramp;
                    speed_rad *= ramp;
                    st->idle_sec = 0.0f;
                } else {
                    st->idle_sec = 0.0f;
                }
            } else {
                if (speed_rad < 1e-6f) {
                    st->idle_sec += dt;
                } else {
                    st->idle_sec = 0.0f;
                }
            }

            /* Gentle smoothstep precision/acceleration curve (avoids double-accel with Android InputFlinger) */
            float accel_t = clampf_01((speed_rad - 0.12f) / 2.2f);
            float accel_s = accel_t * accel_t * (3.0f - 2.0f * accel_t);
            float gain = 0.85f + 0.35f * accel_s;

            /* Slight damping while clicking left mouse button to prevent click-slip */
            float click_damp = st->left_click_held ? 0.45f : 1.0f;

            /* Convert angular displacement (rad) -> pixels */
            float px_dx = filt_vx * dt * st->cfg.sensitivity_x * gain * click_damp;
            float px_dy = filt_vy * dt * st->cfg.sensitivity_y * gain * click_damp;

            st->accum_x += px_dx;
            st->accum_y += px_dy;

            int emit_x = (int)lroundf(st->accum_x);
            int emit_y = (int)lroundf(st->accum_y);
            st->accum_x -= (float)emit_x;
            st->accum_y -= (float)emit_y;

            out->dx = emit_x;
            out->dy = emit_y;

            /* Auto-hide pointer after configured idle duration */
            if (!st->cfg.always_pointer &&
                st->cfg.auto_hide_sec > 0.5f &&
                !st->left_click_held &&
                st->idle_sec >= st->cfg.auto_hide_sec) {
                st->pointer_mode = false;
                reset_pointer_filters(st);
            }
        }
    }

    out->pointer_mode = st->pointer_mode;
    out->pointer_mode_changed = (st->pointer_mode != prev_pointer_mode);
}
