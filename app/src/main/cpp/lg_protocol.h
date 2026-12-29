#ifndef LG_PROTOCOL_H
#define LG_PROTOCOL_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Report IDs for LG Magic Remote (MR19 - MR25+ BLE HOGP) */
#define LG_REPORT_ID_VENDOR_CMD 0xF9
#define LG_REPORT_ID_MOTION     0xFD
#define LG_REPORT_ID_VOICE      0xFE

#define LG_MOTION_REPORT_LEN    20
#define LG_SCD_PAYLOAD_LEN      260
#define LG_SCD_FLOAT_OFFSET     9

/* Vendor opcodes sent via Feature Report 0xF9 */
#define LG_CMD_MOTION_ACTIVE    0x01
#define LG_CMD_MOTION_SLEEP     0x02
#define LG_CMD_READ_FW_VERSION  0x11
#define LG_CMD_READ_SCD         0x17

/* Stream states in byte 3 bits [1:0] */
#define LG_STREAM_STATE_MOTION  1
#define LG_STREAM_STATE_VOICE   2

/* Button codes (big-endian uint16 in bytes 17..18 of 0xFD report) */
#define LG_BTN_NONE             0x0000
#define LG_BTN_CH_UP            0x8000
#define LG_BTN_CH_DOWN          0x8001
#define LG_BTN_VOL_UP           0x8002
#define LG_BTN_VOL_DOWN         0x8003
#define LG_BTN_RIGHT            0x8006
#define LG_BTN_LEFT             0x8007
#define LG_BTN_MUTE             0x8009
#define LG_BTN_VOICE_START      0x800A
#define LG_BTN_INPUT            0x800B
#define LG_BTN_VOICE_STOP       0x800D
#define LG_BTN_0                0x8010
#define LG_BTN_1                0x8011
#define LG_BTN_2                0x8012
#define LG_BTN_3                0x8013
#define LG_BTN_4                0x8014
#define LG_BTN_5                0x8015
#define LG_BTN_6                0x8016
#define LG_BTN_7                0x8017
#define LG_BTN_8                0x8018
#define LG_BTN_9                0x8019
#define LG_BTN_YOUTUBE          0x8024
#define LG_BTN_BACK             0x8028
#define LG_BTN_FAVORITES        0x8029
#define LG_BTN_DISNEY           0x8031
#define LG_BTN_MOTION_RESUME    0x803E
#define LG_BTN_UP               0x8040
#define LG_BTN_DOWN             0x8041
#define LG_BTN_SETTINGS         0x8043
#define LG_BTN_WHEEL_CLICK      0x8044
#define LG_BTN_MENU             0x8045
#define LG_BTN_LG_CHANNELS      0x8048
#define LG_BTN_LIST_MR19        0x804C
#define LG_BTN_LIST_MR20        0x8053
#define LG_BTN_NETFLIX          0x8056
#define LG_BTN_PRIME            0x805C
#define LG_BTN_IVI              0x805D
#define LG_BTN_BLUE             0x8061
#define LG_BTN_YELLOW           0x8063
#define LG_BTN_GREEN            0x8071
#define LG_BTN_RED              0x8072
#define LG_BTN_NEWS             0x807B
#define LG_BTN_HOME             0x807C
#define LG_BTN_MOVIES           0x8081
#define LG_BTN_VOICE            0x808B
#define LG_BTN_STB_MENU         0x8098
#define LG_BTN_SLEEP            0x8099
#define LG_BTN_INPUT_ALT        0x80A1
#define LG_BTN_GUIDE            0x80AB
#define LG_BTN_PLAY             0x80B0
#define LG_BTN_PAUSE            0x80BA

typedef struct {
    uint16_t packet_counter;
    uint8_t  battery_raw;     /* bits 7:2 of byte 3 (0..63) */
    uint8_t  battery_percent; /* mapped 0..100 */
    uint8_t  stream_state;    /* bits 1:0 of byte 3 (1=motion, 2=voice) */
    uint8_t  status;
    int16_t  gyro_x;
    int16_t  gyro_y;
    int16_t  gyro_z;
    int16_t  accel_x;
    int16_t  accel_y;
    int16_t  accel_z;
    uint16_t button_code;
    int8_t   wheel_delta;
} lg_motion_report_t;

typedef struct {
    bool  valid;
    bool  accel_scale_valid;
    bool  z_rot90_corrected;
    float sample_dt;        /* seconds per report (0.001..0.100) */
    float gyro_matrix[9];   /* row-major 3x3: raw counts -> rad/s in device frame */
    float accel_matrix[9];  /* row-major 3x3: raw counts -> m/s^2 in device frame */
} lg_scd_calibration_t;

/* Parse a 20-byte (or longer) 0xFD HID report. Returns true if valid 0xFD frame. */
bool lg_parse_motion_report(const uint8_t *buf, size_t len, lg_motion_report_t *out);

/* Parse 260-byte SCD (Sensor Calibration Data) payload from 0xF9 0x17 response. */
bool lg_parse_scd(const uint8_t *buf, size_t len, lg_scd_calibration_t *out);

/* Initialize safe default calibration for MR19-MR25 when SCD is unavailable. */
void lg_scd_init_default(lg_scd_calibration_t *out);

/* Returns true if button_code is a non-key stream marker (e.g. 0x800A/0x800D/0x803E). */
bool lg_is_stream_marker(uint16_t button_code);

/* Map LG button code to Linux input KEY_* code (returns 0 if unmapped/marker). */
uint16_t lg_button_to_linux_key(uint16_t button_code);

/* Human-readable button name for diagnostics/UI. */
const char *lg_button_name(uint16_t button_code);

#ifdef __cplusplus
}
#endif

#endif /* LG_PROTOCOL_H */
