#include "../app/src/main/cpp/airmouse.h"
#include "../app/src/main/cpp/lg_protocol.h"

#include <assert.h>
#include <linux/input-event-codes.h>
#include <math.h>
#include <stdio.h>
#include <string.h>

static void write_le16(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)(v & 0xFF);
    p[1] = (uint8_t)((v >> 8) & 0xFF);
}

static void write_be16(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)((v >> 8) & 0xFF);
    p[1] = (uint8_t)(v & 0xFF);
}

static void write_le_float(uint8_t *p, float f) {
    uint32_t u = 0;
    memcpy(&u, &f, sizeof(u));
    p[0] = (uint8_t)(u & 0xFF);
    p[1] = (uint8_t)((u >> 8) & 0xFF);
    p[2] = (uint8_t)((u >> 16) & 0xFF);
    p[3] = (uint8_t)((u >> 24) & 0xFF);
}

static void build_motion_packet(uint8_t out[20],
                                uint16_t counter,
                                uint8_t battery_raw,
                                uint8_t stream_state,
                                int16_t gx, int16_t gy, int16_t gz,
                                int16_t ax, int16_t ay, int16_t az,
                                uint16_t button,
                                int8_t wheel) {
    memset(out, 0, 20);
    out[0] = LG_REPORT_ID_MOTION;
    write_le16(&out[1], counter);
    out[3] = (uint8_t)((battery_raw << 2) | (stream_state & 0x03));
    out[4] = 0x00;
    write_be16(&out[5], (uint16_t)gx);
    write_be16(&out[7], (uint16_t)gy);
    write_be16(&out[9], (uint16_t)gz);
    write_be16(&out[11], (uint16_t)ax);
    write_be16(&out[13], (uint16_t)ay);
    write_be16(&out[15], (uint16_t)az);
    write_be16(&out[17], button);
    out[19] = (uint8_t)wheel;
}

static void test_parse_0xfd_report(void) {
    uint8_t pkt[20];
    build_motion_packet(pkt, 1234, 63, LG_STREAM_STATE_MOTION,
                        -250, 120, 500, 10, -20, 8192,
                        LG_BTN_WHEEL_CLICK, -2);

    lg_motion_report_t rep;
    assert(lg_parse_motion_report(pkt, sizeof(pkt), &rep));
    assert(rep.packet_counter == 1234);
    assert(rep.battery_raw == 63);
    assert(rep.battery_percent == 100);
    assert(rep.stream_state == LG_STREAM_STATE_MOTION);
    assert(rep.gyro_x == -250);
    assert(rep.gyro_y == 120);
    assert(rep.gyro_z == 500);
    assert(rep.accel_x == 10);
    assert(rep.accel_y == -20);
    assert(rep.accel_z == 8192);
    assert(rep.button_code == LG_BTN_WHEEL_CLICK);
    assert(rep.wheel_delta == -2);

    /* Reject wrong report ID or short packet */
    pkt[0] = 0xF9;
    assert(!lg_parse_motion_report(pkt, sizeof(pkt), &rep));
    pkt[0] = 0xFD;
    assert(!lg_parse_motion_report(pkt, 19, &rep));

    printf("[PASS] test_parse_0xfd_report\n");
}

static void test_parse_scd(void) {
    uint8_t scd_buf[LG_SCD_PAYLOAD_LEN];
    memset(scd_buf, 0, sizeof(scd_buf));
    scd_buf[0] = LG_REPORT_ID_VENDOR_CMD;

    /* Float 0: dt = 0.01s */
    write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + 0 * 4], 0.01f);

    /* Floats 2..10: identity accel rotation */
    float eye[9] = { 1,0,0, 0,1,0, 0,0,1 };
    for (int i = 0; i < 9; i++) {
        write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + (2 + i) * 4], eye[i]);
    }
    /* Floats 24..32: gyro matrix (0.001 rad/s/LSB) */
    for (int i = 0; i < 9; i++) {
        write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + (24 + i) * 4], eye[i] * 0.001f);
    }
    /* Accelerometer tail: counts/g = 9.80665 * 1000 / 1.1971 ~= 8192 */
    write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + 20 * 4], 1000.0f);
    write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + 21 * 4], 1000.0f);
    write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + 22 * 4], 1000.0f);
    write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + 54 * 4], 1.1971f);
    write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + 56 * 4], 1.1971f);
    write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + 57 * 4], 1.1971f);

    lg_scd_calibration_t cal;
    assert(lg_parse_scd(scd_buf, sizeof(scd_buf), &cal));
    assert(cal.valid);
    assert(cal.accel_scale_valid);
    assert(!cal.z_rot90_corrected);
    assert(fabsf(cal.sample_dt - 0.01f) < 1e-6f);
    assert(fabsf(cal.gyro_matrix[0] - 0.001f) < 1e-6f);
    /* m/s^2 per count ~= 9.80665 / 8192 ~= 0.0011971 */
    assert(fabsf(cal.accel_matrix[8] - 0.0011971f) < 1e-5f);

    /* Reject reflection (negative determinant) */
    write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + 24 * 4], -0.001f);
    assert(!lg_parse_scd(scd_buf, sizeof(scd_buf), &cal));

    printf("[PASS] test_parse_scd\n");
}

static void test_airmouse_roll_invariance_and_modes(void) {
    airmouse_config_t cfg;
    airmouse_config_default(&cfg);
    cfg.deadzone_dps = 0.0f;
    cfg.sensitivity_x = 1000.0f;
    cfg.sensitivity_y = 1000.0f;
    cfg.shake_threshold = 200.0f;

    airmouse_state_t st;
    airmouse_init(&st, &cfg);

    /* Seed gravity with remote held upright: accel = (0, 0, +8192) */
    lg_motion_report_t rep;
    memset(&rep, 0, sizeof(rep));
    rep.stream_state = LG_STREAM_STATE_MOTION;
    rep.accel_z = 8192;

    airmouse_output_t out;
    for (int i = 0; i < 20; i++) {
        airmouse_process(&st, &rep, &out);
    }
    assert(st.gravity_ready);
    assert(st.gravity_confirmed);

    /* 1. Upright Yaw right (negative Z rotation): moves cursor +X (right), 0 Y */
    rep.gyro_x = 0;
    rep.gyro_y = 0;
    rep.gyro_z = -500;
    int total_dx = 0, total_dy = 0;
    for (int i = 0; i < 20; i++) {
        airmouse_process(&st, &rep, &out);
        total_dx += out.dx;
        total_dy += out.dy;
    }
    assert(total_dx > 50);
    assert(total_dy == 0);

    /* 2. Upright Pitch up (positive X rotation): moves cursor -Y (up), 0 X */
    airmouse_set_pointer_mode(&st, true);
    rep.gyro_x = 500;
    rep.gyro_y = 0;
    rep.gyro_z = 0;
    total_dx = 0;
    total_dy = 0;
    for (int i = 0; i < 20; i++) {
        airmouse_process(&st, &rep, &out);
        total_dx += out.dx;
        total_dy += out.dy;
    }
    assert(total_dx == 0);
    assert(total_dy < -50);

    /* 3. Pure roll around pointing axis (+Y): gyro_y = 2000 must produce ZERO cursor movement! */
    airmouse_set_pointer_mode(&st, true);
    rep.gyro_x = 0;
    rep.gyro_y = 2000;
    rep.gyro_z = 0;
    total_dx = 0;
    total_dy = 0;
    for (int i = 0; i < 15; i++) {
        airmouse_process(&st, &rep, &out);
        total_dx += out.dx;
        total_dy += out.dy;
    }
    assert(total_dx == 0 && total_dy == 0);

    /* 4. Tilted wrist test (remote rolled 90 deg so +X is UP):
     *    World yaw right is now rotation around -X (gyro_x = -500).
     *    Gravity-compensated projection should still move horizontally (+X) with ~0 Y! */
    airmouse_init(&st, &cfg);
    memset(&rep, 0, sizeof(rep));
    rep.stream_state = LG_STREAM_STATE_MOTION;
    rep.accel_x = 8192; /* +X points UP */
    for (int i = 0; i < 20; i++) {
        airmouse_process(&st, &rep, &out);
    }
    rep.gyro_x = -500;
    total_dx = 0;
    total_dy = 0;
    for (int i = 0; i < 20; i++) {
        airmouse_process(&st, &rep, &out);
        total_dx += out.dx;
        total_dy += out.dy;
    }
    assert(total_dx > 50);
    assert(total_dy == 0);

    /* Reset back to upright for button/mode tests */
    airmouse_init(&st, &cfg);
    memset(&rep, 0, sizeof(rep));
    rep.stream_state = LG_STREAM_STATE_MOTION;
    rep.accel_z = 8192;
    for (int i = 0; i < 15; i++) {
        airmouse_process(&st, &rep, &out);
    }

    /* Wheel click in pointer mode -> BTN_LEFT down, release -> BTN_LEFT up */
    rep.gyro_z = 0;
    rep.button_code = LG_BTN_WHEEL_CLICK;
    airmouse_process(&st, &rep, &out);
    assert(out.btn_left_changed && out.btn_left_down);

    rep.button_code = LG_BTN_NONE;
    airmouse_process(&st, &rep, &out);
    assert(out.btn_left_changed && !out.btn_left_down);

    /* D-Pad UP exits pointer mode and emits KEY_UP */
    rep.button_code = LG_BTN_UP;
    airmouse_process(&st, &rep, &out);
    assert(!out.pointer_mode);
    assert(out.key_pressed == KEY_UP);

    /* Release D-Pad UP */
    rep.button_code = LG_BTN_NONE;
    airmouse_process(&st, &rep, &out);
    assert(out.key_released == KEY_UP);

    /* Wheel click in button mode -> KEY_ENTER (not BTN_LEFT) */
    rep.button_code = LG_BTN_WHEEL_CLICK;
    airmouse_process(&st, &rep, &out);
    assert(!out.btn_left_changed);
    assert(out.key_pressed == KEY_ENTER);

    rep.button_code = LG_BTN_NONE;
    airmouse_process(&st, &rep, &out);

    /* Shaking remote wakes pointer mode back up! (6000 counts * 0.001065 rad/s * 57.3 ~= 366 deg/s > 200) */
    rep.gyro_z = 6000;
    for (int i = 0; i < 5; i++) {
        airmouse_process(&st, &rep, &out);
    }
    assert(st.pointer_mode);

    printf("[PASS] test_airmouse_roll_invariance_and_modes\n");
}

static void test_auto_bias_eliminates_drift(void) {
    airmouse_config_t cfg;
    airmouse_config_default(&cfg);
    cfg.deadzone_dps = 0.5f;

    airmouse_state_t st;
    airmouse_init(&st, &cfg);

    /* Remote resting flat with a constant gyro offset of +30 counts (~1.8 deg/s drift) */
    lg_motion_report_t rep;
    memset(&rep, 0, sizeof(rep));
    rep.stream_state = LG_STREAM_STATE_MOTION;
    rep.gyro_x = 30;
    rep.gyro_y = -25;
    rep.gyro_z = 35;
    rep.accel_z = 8192;

    airmouse_output_t out;
    for (int i = 0; i < 60; i++) {
        airmouse_process(&st, &rep, &out);
    }
    /* After settling, drift must be eliminated */
    int drift_x = 0, drift_y = 0;
    for (int i = 0; i < 30; i++) {
        airmouse_process(&st, &rep, &out);
        drift_x += out.dx;
        drift_y += out.dy;
    }
    assert(drift_x == 0 && drift_y == 0);

    printf("[PASS] test_auto_bias_eliminates_drift\n");
}

static void test_parse_scd_mr22n_rot90(void) {
    uint8_t scd_buf[LG_SCD_PAYLOAD_LEN];
    memset(scd_buf, 0, sizeof(scd_buf));
    scd_buf[0] = LG_REPORT_ID_VENDOR_CMD;

    /* Float 0: dt = 0.01s */
    write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + 0 * 4], 0.01f);

    /* MR22N +90 deg Z-rotated accel matrix: [[0, -78.4, 0], [+78.4, 0, 0], [0, 0, +78.4]] */
    float mr22_acc[9] = {
        0.0f,  -78.4f, 0.0f,
        78.4f,  0.0f,  0.0f,
        0.0f,   0.0f,  78.4f
    };
    for (int i = 0; i < 9; i++) {
        write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + (2 + i) * 4], mr22_acc[i]);
    }

    /* MR22N +90 deg Z-rotated gyro matrix: [[0, -0.00107, 0], [+0.00107, 0, 0], [0, 0, +0.00107]] */
    float mr22_gyro[9] = {
        0.0f,     -0.00107f, 0.0f,
        0.00107f,  0.0f,     0.0f,
        0.0f,      0.0f,     0.00107f
    };
    for (int i = 0; i < 9; i++) {
        write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + (24 + i) * 4], mr22_gyro[i]);
    }

    /* Accelerometer tail: counts/g ~= 8192 (m/s^2/count ~= 0.0011971) */
    write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + 20 * 4], 1000.0f);
    write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + 21 * 4], 1000.0f);
    write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + 22 * 4], 1000.0f);
    write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + 54 * 4], 1.1971f);
    write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + 56 * 4], 1.1971f);
    write_le_float(&scd_buf[LG_SCD_FLOAT_OFFSET + 57 * 4], 1.1971f);

    lg_scd_calibration_t cal;
    assert(lg_parse_scd(scd_buf, sizeof(scd_buf), &cal));
    assert(cal.valid);
    assert(cal.accel_scale_valid);
    assert(cal.z_rot90_corrected);

    /* After R_z(-90 deg), both gyro_matrix and accel_matrix must be positive diagonal */
    for (int r = 0; r < 3; r++) {
        for (int c = 0; c < 3; c++) {
            float gv = cal.gyro_matrix[r * 3 + c];
            float av = cal.accel_matrix[r * 3 + c];
            if (r == c) {
                assert(fabsf(gv - 0.00107f) < 1e-6f);
                assert(fabsf(av - 0.0011971f) < 1e-5f);
            } else {
                assert(fabsf(gv) < 1e-6f);
                assert(fabsf(av) < 1e-6f);
            }
        }
    }

    /* Verify Pitch/Roll/Yaw behavior with MR22N corrected calibration */
    airmouse_config_t cfg;
    airmouse_config_default(&cfg);
    cfg.deadzone_dps = 0.0f;
    cfg.sensitivity_x = 1000.0f;
    cfg.sensitivity_y = 1000.0f;

    airmouse_state_t st;
    airmouse_init(&st, &cfg);
    airmouse_set_calibration(&st, &cal);

    lg_motion_report_t rep;
    memset(&rep, 0, sizeof(rep));
    rep.stream_state = LG_STREAM_STATE_MOTION;
    rep.accel_z = 8192;

    airmouse_output_t out;
    for (int i = 0; i < 20; i++) {
        airmouse_process(&st, &rep, &out);
    }
    assert(st.gravity_ready && st.gravity_confirmed);

    /* Pitch up (gyro_x = +500) -> -Y, 0 X */
    rep.gyro_x = 500;
    rep.gyro_y = 0;
    rep.gyro_z = 0;
    int total_dx = 0, total_dy = 0;
    for (int i = 0; i < 20; i++) {
        airmouse_process(&st, &rep, &out);
        total_dx += out.dx;
        total_dy += out.dy;
    }
    assert(total_dx == 0 && total_dy < -50);

    /* Yaw right (gyro_z = -500) -> +X, 0 Y */
    airmouse_set_pointer_mode(&st, true);
    rep.gyro_x = 0;
    rep.gyro_y = 0;
    rep.gyro_z = -500;
    total_dx = 0;
    total_dy = 0;
    for (int i = 0; i < 20; i++) {
        airmouse_process(&st, &rep, &out);
        total_dx += out.dx;
        total_dy += out.dy;
    }
    assert(total_dx > 50 && total_dy == 0);

    /* Pure Roll (gyro_y = +2000) -> 0 X, 0 Y (run last since uncompensated gyro roll tilts st.up) */
    airmouse_set_pointer_mode(&st, true);
    rep.gyro_x = 0;
    rep.gyro_y = 2000;
    rep.gyro_z = 0;
    total_dx = 0;
    total_dy = 0;
    for (int i = 0; i < 20; i++) {
        airmouse_process(&st, &rep, &out);
        total_dx += out.dx;
        total_dy += out.dy;
    }
    assert(total_dx == 0 && total_dy == 0);

    printf("[PASS] test_parse_scd_mr22n_rot90\n");
}

static void test_one_euro_smoothstep_and_accel(void) {
    airmouse_config_t cfg;
    airmouse_config_default(&cfg);
    assert(fabsf(cfg.sensitivity_x - 1500.0f) < 1e-4f);
    assert(fabsf(cfg.sensitivity_y - 1500.0f) < 1e-4f);
    assert(fabsf(cfg.deadzone_dps - 0.4f) < 1e-4f);

    airmouse_state_t st;
    airmouse_init(&st, &cfg);

    lg_motion_report_t rep;
    memset(&rep, 0, sizeof(rep));
    rep.stream_state = LG_STREAM_STATE_MOTION;
    rep.accel_z = 8192;

    /* 1. Below deadzone (< 0.4 deg/s): gyro_z = -5 (~0.30 deg/s) -> 0 pixels */
    rep.gyro_z = -5;
    airmouse_output_t out;
    int sub_dx = 0, sub_dy = 0;
    for (int i = 0; i < 30; i++) {
        airmouse_process(&st, &rep, &out);
        sub_dx += out.dx;
        sub_dy += out.dy;
    }
    assert(sub_dx == 0 && sub_dy == 0);

    /* 2. Inside smoothstep ramp (0.4..1.6 deg/s): gyro_z = -20 (~1.22 deg/s) -> smooth non-zero */
    airmouse_init(&st, &cfg);
    rep.gyro_z = -20;
    int ramp_dx = 0;
    for (int i = 0; i < 30; i++) {
        airmouse_process(&st, &rep, &out);
        ramp_dx += out.dx;
    }
    assert(ramp_dx > 0);

    /* 3. Acceleration curve: fast (~2.2 rad/s) yields higher px/rad than slow (~0.10 rad/s) */
    airmouse_init(&st, &cfg);
    rep.gyro_z = -94; /* ~0.100 rad/s */
    int slow_dx = 0;
    for (int i = 0; i < 60; i++) {
        airmouse_process(&st, &rep, &out);
        slow_dx += out.dx;
    }
    float slow_rad = 60.0f * st.cal.sample_dt * (94.0f * st.cal.gyro_matrix[8]);
    float slow_px_per_rad = (float)slow_dx / slow_rad;

    airmouse_init(&st, &cfg);
    rep.gyro_z = -2065; /* ~2.200 rad/s */
    int fast_dx = 0;
    for (int i = 0; i < 60; i++) {
        airmouse_process(&st, &rep, &out);
        fast_dx += out.dx;
    }
    float fast_rad = 60.0f * st.cal.sample_dt * (2065.0f * st.cal.gyro_matrix[8]);
    float fast_px_per_rad = (float)fast_dx / fast_rad;

    assert(slow_dx > 0 && fast_dx > 0);
    assert(fast_px_per_rad > slow_px_per_rad * 1.25f);

    printf("[PASS] test_one_euro_smoothstep_and_accel (slow=%.1f px/rad, fast=%.1f px/rad)\n",
           slow_px_per_rad, fast_px_per_rad);
}

static void test_button_names(void) {
    assert(strcmp(lg_button_name(LG_BTN_INPUT), "INPUT") == 0);
    assert(strcmp(lg_button_name(LG_BTN_INPUT_ALT), "INPUT") == 0);
    assert(strcmp(lg_button_name(LG_BTN_STB_MENU), "STB_MENU") == 0);
    assert(strcmp(lg_button_name(LG_BTN_SLEEP), "SLEEP") == 0);
    assert(strcmp(lg_button_name(LG_BTN_HOME), "HOME") == 0);
    assert(strcmp(lg_button_name(LG_BTN_VOL_UP), "VOL_UP") == 0);
    assert(strcmp(lg_button_name(LG_BTN_VOL_DOWN), "VOL_DOWN") == 0);
    assert(strcmp(lg_button_name(LG_BTN_MUTE), "MUTE") == 0);
    assert(strcmp(lg_button_name(LG_BTN_MOVIES), "MOVIES") == 0);
    assert(strcmp(lg_button_name(LG_BTN_NEWS), "NEWS") == 0);
    assert(strcmp(lg_button_name(LG_BTN_IVI), "IVI") == 0);
    printf("[PASS] test_button_names\n");
}

int main(void) {
    test_parse_0xfd_report();
    test_parse_scd();
    test_parse_scd_mr22n_rot90();
    test_airmouse_roll_invariance_and_modes();
    test_auto_bias_eliminates_drift();
    test_one_euro_smoothstep_and_accel();
    test_button_names();
    printf("ALL NATIVE PROTOCOL & AIRMOUSE TESTS PASSED!\n");
    return 0;
}
