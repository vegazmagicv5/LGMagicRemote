#include "lg_protocol.h"

#include <math.h>
#include <string.h>

#ifdef __linux__
#include <linux/input-event-codes.h>
#else
/* Fallback Linux keycodes for non-Linux host tests */
#define KEY_0           11
#define KEY_1           2
#define KEY_2           3
#define KEY_3           4
#define KEY_4           5
#define KEY_5           6
#define KEY_6           7
#define KEY_7           8
#define KEY_8           9
#define KEY_9           10
#define KEY_ENTER       28
#define KEY_UP          103
#define KEY_LEFT        105
#define KEY_RIGHT       106
#define KEY_DOWN        108
#define KEY_MUTE        113
#define KEY_VOLUMEDOWN  114
#define KEY_VOLUMEUP    115
#define KEY_POWER       116
#define KEY_PAUSE       119
#define KEY_MENU        139
#define KEY_SETUP       141
#define KEY_SLEEP       142
#define KEY_BACK        158
#define KEY_HOMEPAGE    172
#define KEY_PLAY        207
#define KEY_SWITCHVIDEOMODE 227
#define KEY_PROGRAM     362
#define KEY_CHANNEL     363
#define KEY_FAVORITES   364
#define KEY_LIST        395
#define KEY_RED         398
#define KEY_GREEN       399
#define KEY_YELLOW      400
#define KEY_BLUE        401
#define KEY_CHANNELUP   402
#define KEY_CHANNELDOWN 403
#define KEY_VOICECOMMAND 582
#define KEY_PROG1       148
#define KEY_PROG2       149
#define KEY_PROG3       202
#define KEY_PROG4       203
#define KEY_CONTEXT_MENU 438
#endif

static uint16_t read_le16(const uint8_t *p) {
    return (uint16_t)((uint16_t)p[0] | ((uint16_t)p[1] << 8));
}

static uint16_t read_be16(const uint8_t *p) {
    return (uint16_t)(((uint16_t)p[0] << 8) | (uint16_t)p[1]);
}

static int16_t read_be16_signed(const uint8_t *p) {
    return (int16_t)read_be16(p);
}

static float read_le_float(const uint8_t *p) {
    uint32_t u = (uint32_t)p[0] |
                 ((uint32_t)p[1] << 8) |
                 ((uint32_t)p[2] << 16) |
                 ((uint32_t)p[3] << 24);
    float f = 0.0f;
    memcpy(&f, &u, sizeof(f));
    return f;
}

static float mat3_det(const float m[9]) {
    return m[0] * (m[4] * m[8] - m[5] * m[7]) -
           m[1] * (m[3] * m[8] - m[5] * m[6]) +
           m[2] * (m[3] * m[7] - m[4] * m[6]);
}

static bool is_finite_mat3(const float m[9]) {
    for (int i = 0; i < 9; i++) {
        if (!isfinite(m[i])) return false;
    }
    return true;
}

/* Validate matrix is non-singular and has positive determinant (proper rotation * positive scales) */
static bool validate_calibration_matrix(const float m[9], float min_det) {
    if (!is_finite_mat3(m)) return false;
    float det = mat3_det(m);
    if (!isfinite(det) || det <= min_det) return false;

    /* Check each column has non-trivial norm and columns are roughly orthogonal */
    float col_norms[3];
    for (int c = 0; c < 3; c++) {
        float x = m[0 * 3 + c];
        float y = m[1 * 3 + c];
        float z = m[2 * 3 + c];
        float n = sqrtf(x * x + y * y + z * z);
        if (!isfinite(n) || n < 1e-7f || n > 1e4f) return false;
        col_norms[c] = n;
    }

    for (int a = 0; a < 3; a++) {
        for (int b = a + 1; b < 3; b++) {
            float dot = m[0 * 3 + a] * m[0 * 3 + b] +
                        m[1 * 3 + a] * m[1 * 3 + b] +
                        m[2 * 3 + a] * m[2 * 3 + b];
            float cos_angle = fabsf(dot / (col_norms[a] * col_norms[b]));
            if (cos_angle > 0.25f) return false;
        }
    }
    return true;
}

static void mat3_left_mul_rot_z_neg90(float m[9]) {
    /* Left-multiply by R_z(-90 deg) = [[0, 1, 0], [-1, 0, 0], [0, 0, 1]] (det = +1):
     *   new_row0 = +old_row1 (Pitch -> X)
     *   new_row1 = -old_row0 (Roll  -> Y)
     *   new_row2 = +old_row2 (Yaw   -> Z unchanged)
     */
    for (int c = 0; c < 3; c++) {
        float r0 = m[0 * 3 + c];
        float r1 = m[1 * 3 + c];
        m[0 * 3 + c] = r1;
        m[1 * 3 + c] = -r0;
    }
}

bool lg_parse_motion_report(const uint8_t *buf, size_t len, lg_motion_report_t *out) {
    if (!buf || !out || len < LG_MOTION_REPORT_LEN) {
        return false;
    }
    if (buf[0] != LG_REPORT_ID_MOTION) {
        return false;
    }

    memset(out, 0, sizeof(*out));
    out->packet_counter = read_le16(&buf[1]);
    out->battery_raw    = (uint8_t)(buf[3] >> 2);
    /* Map 0..63 to 0..100 cleanly (on MR20+, 63 is 100%) */
    unsigned int pct = ((unsigned int)out->battery_raw * 100u + 31u) / 63u;
    if (pct > 100u) pct = 100u;
    out->battery_percent = (uint8_t)pct;
    out->stream_state   = (uint8_t)(buf[3] & 0x03u);
    out->status         = buf[4];

    out->gyro_x         = read_be16_signed(&buf[5]);
    out->gyro_y         = read_be16_signed(&buf[7]);
    out->gyro_z         = read_be16_signed(&buf[9]);

    out->accel_x        = read_be16_signed(&buf[11]);
    out->accel_y        = read_be16_signed(&buf[13]);
    out->accel_z        = read_be16_signed(&buf[15]);

    out->button_code    = read_be16(&buf[17]);
    out->wheel_delta    = (int8_t)buf[19];
    return true;
}

void lg_scd_init_default(lg_scd_calibration_t *out) {
    if (!out) return;
    memset(out, 0, sizeof(*out));
    out->valid = false;
    out->accel_scale_valid = false;
    /* Standard 100Hz report rate (10ms) */
    out->sample_dt = 0.01f;

    /*
     * Typical LG Magic Remote (MR20/MR21/MR22) MEMS IMU default scale:
     * Gyro: ~2000 deg/s full scale => (2000 * pi / 180) / 32768 ~= 0.001065 rad/s/LSB
     * Device frame: +X right, +Y forward (pointing axis), +Z up.
     * Identity orientation as neutral fallback; user can invert/swap in UI if needed.
     */
    const float gyro_scale = 0.0010652644f;
    out->gyro_matrix[0] = gyro_scale;
    out->gyro_matrix[4] = gyro_scale;
    out->gyro_matrix[8] = gyro_scale;

    /* Accel: ~4g full scale => (4 * 9.80665) / 32768 ~= 0.001197 m/s^2/LSB */
    const float accel_scale = 0.0011971008f;
    out->accel_matrix[0] = accel_scale;
    out->accel_matrix[4] = accel_scale;
    out->accel_matrix[8] = accel_scale;
}

bool lg_parse_scd(const uint8_t *buf, size_t len, lg_scd_calibration_t *out) {
    if (!buf || !out || len < LG_SCD_PAYLOAD_LEN) {
        return false;
    }

    /* Float k starts at byte (9 + 4*k) */
    float dt = read_le_float(&buf[LG_SCD_FLOAT_OFFSET + 0 * 4]);
    if (!isfinite(dt) || dt < 0.001f || dt > 0.100f) {
        return false;
    }

    float acc_rot[9];
    float gyro_mat[9];
    for (int i = 0; i < 9; i++) {
        acc_rot[i]  = read_le_float(&buf[LG_SCD_FLOAT_OFFSET + (2 + i) * 4]);
        gyro_mat[i] = read_le_float(&buf[LG_SCD_FLOAT_OFFSET + (24 + i) * 4]);
    }

    if (!validate_calibration_matrix(gyro_mat, 1e-18f)) {
        return false;
    }
    if (!validate_calibration_matrix(acc_rot, 1e-12f)) {
        return false;
    }

    /*
     * Accelerometer tail scale (from lg-magic docs/airmouse.md):
     *   floats 20..22: reference block (x, y, z)
     *   float 56: x accel per reference block
     *   float 57: y accel per reference block
     *   float 54: z accel per reference block
     *   counts/g = g * reference / coefficient  =>  m/s^2 per count = coefficient / reference
     */
    const float G = 9.80665f;
    float ref_x = read_le_float(&buf[LG_SCD_FLOAT_OFFSET + 20 * 4]);
    float ref_y = read_le_float(&buf[LG_SCD_FLOAT_OFFSET + 21 * 4]);
    float ref_z = read_le_float(&buf[LG_SCD_FLOAT_OFFSET + 22 * 4]);
    float coeff_z = read_le_float(&buf[LG_SCD_FLOAT_OFFSET + 54 * 4]);
    float coeff_x = read_le_float(&buf[LG_SCD_FLOAT_OFFSET + 56 * 4]);
    float coeff_y = read_le_float(&buf[LG_SCD_FLOAT_OFFSET + 57 * 4]);

    float refs[3]   = { ref_x, ref_y, ref_z };
    float coeffs[3] = { coeff_x, coeff_y, coeff_z };
    float acc_scales[3] = { 1.0f, 1.0f, 1.0f };
    bool scale_ok = true;

    for (int i = 0; i < 3; i++) {
        if (!isfinite(refs[i]) || !isfinite(coeffs[i]) ||
            fabsf(refs[i]) < 1e-6f || fabsf(coeffs[i]) < 1e-6f) {
            scale_ok = false;
            break;
        }
        float counts_per_g = fabsf(G * refs[i] / coeffs[i]);
        /* Plausible MEMS accelerometer range: 512..32768 counts/g (1g..64g range) */
        if (!isfinite(counts_per_g) || counts_per_g < 256.0f || counts_per_g > 65536.0f) {
            scale_ok = false;
            break;
        }
        acc_scales[i] = G / counts_per_g; /* m/s^2 per raw count */
    }

    /* Build orthonormalized rotation from acc_rot and apply per-axis scales */
    float acc_mat[9];
    for (int r = 0; r < 3; r++) {
        for (int c = 0; c < 3; c++) {
            float col_norm = sqrtf(acc_rot[0 * 3 + c] * acc_rot[0 * 3 + c] +
                                   acc_rot[1 * 3 + c] * acc_rot[1 * 3 + c] +
                                   acc_rot[2 * 3 + c] * acc_rot[2 * 3 + c]);
            float unit_val = acc_rot[r * 3 + c] / col_norm;
            acc_mat[r * 3 + c] = scale_ok ? (unit_val * acc_scales[c]) : unit_val;
        }
    }

    /*
     * Some LG Magic Remote revisions (e.g. MR22N) store the gyro_matrix in full-scale
     * units (rad/s such as ~34.9 for 2000 deg/s, or deg/s such as ~2000) rather than
     * rad/s per int16 LSB (~0.001065). Normalize cleanly to rad/s per raw int16 count.
     */
    float g_col0_norm = sqrtf(gyro_mat[0] * gyro_mat[0] +
                              gyro_mat[3] * gyro_mat[3] +
                              gyro_mat[6] * gyro_mat[6]);
    float gyro_unit_div = 1.0f;
    if (g_col0_norm > 120.0f) {
        /* Stored as full-scale deg/s (e.g. 500..4000 deg/s) -> rad/s per count */
        gyro_unit_div = (32768.0f * 180.0f) / 3.14159265f;
    } else if (g_col0_norm > 0.5f) {
        /* Stored as full-scale rad/s (e.g. 8.7..70 rad/s) -> rad/s per count */
        gyro_unit_div = 32768.0f;
    }
    if (gyro_unit_div != 1.0f) {
        for (int i = 0; i < 9; i++) {
            gyro_mat[i] /= gyro_unit_div;
        }
    }

    bool is_rot90 = (fabsf(gyro_mat[1]) > fabsf(gyro_mat[0])) ||
                    (fabsf(gyro_mat[3]) > fabsf(gyro_mat[4]));
    if (is_rot90) {
        mat3_left_mul_rot_z_neg90(gyro_mat);
        mat3_left_mul_rot_z_neg90(acc_mat);
    }

    out->valid = true;
    out->accel_scale_valid = scale_ok;
    out->z_rot90_corrected = is_rot90;
    out->sample_dt = dt;
    memcpy(out->gyro_matrix, gyro_mat, sizeof(gyro_mat));
    memcpy(out->accel_matrix, acc_mat, sizeof(acc_mat));
    return true;
}

bool lg_is_stream_marker(uint16_t button_code) {
    return button_code == LG_BTN_VOICE_START ||
           button_code == LG_BTN_VOICE_STOP ||
           button_code == LG_BTN_MOTION_RESUME;
}

uint16_t lg_button_to_linux_key(uint16_t button_code) {
    if (button_code == LG_BTN_NONE || lg_is_stream_marker(button_code)) {
        return 0;
    }

    switch (button_code) {
        case LG_BTN_CH_UP:       return KEY_CHANNELUP;
        case LG_BTN_CH_DOWN:     return KEY_CHANNELDOWN;
        case LG_BTN_VOL_UP:      return KEY_VOLUMEUP;
        case LG_BTN_VOL_DOWN:    return KEY_VOLUMEDOWN;
        case LG_BTN_RIGHT:       return KEY_RIGHT;
        case LG_BTN_LEFT:        return KEY_LEFT;
        case LG_BTN_MUTE:        return KEY_MUTE;
        case LG_BTN_INPUT:
        case LG_BTN_INPUT_ALT:   return KEY_SWITCHVIDEOMODE;
        case LG_BTN_0:           return KEY_0;
        case LG_BTN_1:           return KEY_1;
        case LG_BTN_2:           return KEY_2;
        case LG_BTN_3:           return KEY_3;
        case LG_BTN_4:           return KEY_4;
        case LG_BTN_5:           return KEY_5;
        case LG_BTN_6:           return KEY_6;
        case LG_BTN_7:           return KEY_7;
        case LG_BTN_8:           return KEY_8;
        case LG_BTN_9:           return KEY_9;
        case LG_BTN_YOUTUBE:     return KEY_PROG4;
        case LG_BTN_BACK:        return KEY_BACK;
        case LG_BTN_FAVORITES:   return KEY_FAVORITES;
        case LG_BTN_DISNEY:      return KEY_PROG3;
        case LG_BTN_UP:          return KEY_UP;
        case LG_BTN_DOWN:        return KEY_DOWN;
        case LG_BTN_SETTINGS:    return KEY_SETUP;
        case LG_BTN_WHEEL_CLICK: return KEY_ENTER;
        case LG_BTN_MENU:        return KEY_MENU;
        case LG_BTN_LG_CHANNELS: return KEY_CHANNEL;
        case LG_BTN_LIST_MR19:
        case LG_BTN_LIST_MR20:   return KEY_LIST;
        case LG_BTN_NETFLIX:
        case LG_BTN_IVI:         return KEY_PROG1;
        case LG_BTN_PRIME:       return KEY_PROG2;
        case LG_BTN_BLUE:        return KEY_BLUE;
        case LG_BTN_YELLOW:      return KEY_YELLOW;
        case LG_BTN_GREEN:       return KEY_GREEN;
        case LG_BTN_RED:         return KEY_RED;
        case LG_BTN_HOME:        return KEY_HOMEPAGE;
        case LG_BTN_VOICE:       return KEY_VOICECOMMAND;
        case LG_BTN_STB_MENU:    return KEY_CONTEXT_MENU;
        case LG_BTN_SLEEP:       return KEY_SLEEP;
        case LG_BTN_GUIDE:       return KEY_PROGRAM;
        case LG_BTN_PLAY:        return KEY_PLAY;
        case LG_BTN_PAUSE:       return KEY_PAUSE;
        default:                 return 0;
    }
}

const char *lg_button_name(uint16_t button_code) {
    switch (button_code) {
        case LG_BTN_NONE:        return "NONE";
        case LG_BTN_CH_UP:       return "CH_UP";
        case LG_BTN_CH_DOWN:     return "CH_DOWN";
        case LG_BTN_VOL_UP:      return "VOL_UP";
        case LG_BTN_VOL_DOWN:    return "VOL_DOWN";
        case LG_BTN_RIGHT:       return "RIGHT";
        case LG_BTN_LEFT:        return "LEFT";
        case LG_BTN_MUTE:        return "MUTE";
        case LG_BTN_INPUT:
        case LG_BTN_INPUT_ALT:   return "INPUT";
        case LG_BTN_0:           return "0";
        case LG_BTN_1:           return "1";
        case LG_BTN_2:           return "2";
        case LG_BTN_3:           return "3";
        case LG_BTN_4:           return "4";
        case LG_BTN_5:           return "5";
        case LG_BTN_6:           return "6";
        case LG_BTN_7:           return "7";
        case LG_BTN_8:           return "8";
        case LG_BTN_9:           return "9";
        case LG_BTN_YOUTUBE:     return "YOUTUBE";
        case LG_BTN_BACK:        return "BACK";
        case LG_BTN_FAVORITES:   return "FAVORITES";
        case LG_BTN_DISNEY:      return "DISNEY+";
        case LG_BTN_UP:          return "UP";
        case LG_BTN_DOWN:        return "DOWN";
        case LG_BTN_SETTINGS:    return "SETTINGS";
        case LG_BTN_WHEEL_CLICK: return "WHEEL_OK";
        case LG_BTN_MENU:        return "MENU";
        case LG_BTN_LG_CHANNELS: return "CHANNELS";
        case LG_BTN_LIST_MR19:
        case LG_BTN_LIST_MR20:   return "LIST";
        case LG_BTN_NETFLIX:     return "NETFLIX";
        case LG_BTN_IVI:         return "IVI";
        case LG_BTN_PRIME:       return "PRIME";
        case LG_BTN_BLUE:        return "BLUE";
        case LG_BTN_YELLOW:      return "YELLOW";
        case LG_BTN_GREEN:       return "GREEN";
        case LG_BTN_RED:         return "RED";
        case LG_BTN_NEWS:        return "NEWS";
        case LG_BTN_HOME:        return "HOME";
        case LG_BTN_MOVIES:      return "MOVIES";
        case LG_BTN_VOICE:       return "VOICE";
        case LG_BTN_STB_MENU:    return "STB_MENU";
        case LG_BTN_SLEEP:       return "SLEEP";
        case LG_BTN_GUIDE:       return "GUIDE";
        case LG_BTN_PLAY:        return "PLAY";
        case LG_BTN_PAUSE:       return "PAUSE";
        default:                 return "UNKNOWN";
    }
}
