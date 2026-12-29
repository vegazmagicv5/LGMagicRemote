#define _POSIX_C_SOURCE 200809L

#include "airmouse.h"
#include "hidraw_scanner.h"
#include "lg_protocol.h"
#include "uinput_device.h"

#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/input-event-codes.h>
#include <netinet/in.h>
#include <poll.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <time.h>
#include <unistd.h>

#define DEFAULT_IPC_PORT 47921
#define MAX_CLIENTS      4

static volatile sig_atomic_t g_running = 1;

static void on_signal(int sig) {
    (void)sig;
    g_running = 0;
}

static uint64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000ULL + (uint64_t)ts.tv_nsec / 1000000ULL;
}

static int create_ipc_server(int port) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    if (fd < 0) return -1;

    int opt = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt));

    int flags = fcntl(fd, F_GETFL, 0);
    if (flags >= 0) fcntl(fd, F_SETFL, flags | O_NONBLOCK);

    struct sockaddr_in addr;
    memset(&addr, 0, sizeof(addr));
    addr.sin_family      = AF_INET;
    addr.sin_port        = htons((uint16_t)port);
    addr.sin_addr.s_addr = htonl(INADDR_LOOPBACK);

    if (bind(fd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        close(fd);
        return -1;
    }
    if (listen(fd, MAX_CLIENTS) < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static void json_escape(const char *src, char *dst, size_t dst_len) {
    size_t j = 0;
    for (size_t i = 0; src && src[i] && j + 2 < dst_len; i++) {
        char c = src[i];
        if (c == '"' || c == '\\') {
            dst[j++] = '\\';
            dst[j++] = c;
        } else if ((unsigned char)c >= 0x20) {
            dst[j++] = c;
        }
    }
    dst[j] = '\0';
}

typedef struct {
    int                  hid_fd;
    hidraw_device_info_t dev;
    char                 forced_hidraw[64];
    bool                 connected;
    bool                 scd_loaded;
    int                  scd_retries;
    uint8_t              scd_reasm[320];
    size_t               scd_reasm_len;
    bool                 startup_cmds_sent;
    uint64_t             last_scan_ms;
    uint64_t             last_broadcast_ms;
    uint64_t             packet_count;
    uint8_t              battery_percent;
    int16_t              last_gyro[3];
    int16_t              last_accel[3];
    uint16_t             last_button;
    char                 last_error[128];

    airmouse_state_t     am;
    uinput_ctx_t         uinput;
    bool                 uinput_ok;

    int                  clients[MAX_CLIENTS];

    bool                 webos_enabled;
    bool                 relay_mode;
    bool                 webos_volume_always;
    uint16_t             last_effective_btn;
    bool                 input_btn_held;
    bool                 input_long_fired;
    uint64_t             input_press_ms;
    uint16_t             relay_active_btn;
    uint64_t             relay_btn_press_ms;
    uint64_t             relay_btn_last_repeat_ms;
    int                  relay_pending_dx;
    int                  relay_pending_dy;
    uint64_t             relay_last_move_ms;
    uint64_t             relay_last_dpad_ms;
} daemon_state_t;

static void send_line(int fd, const char *line) {
    if (fd < 0 || !line) return;
    size_t len = strlen(line);
    ssize_t unused = send(fd, line, len, MSG_NOSIGNAL);
    (void)unused;
}

static bool is_input_button(uint16_t code) {
    return code == LG_BTN_INPUT || code == LG_BTN_INPUT_ALT;
}

static bool is_volume_button(uint16_t code) {
    return code == LG_BTN_VOL_UP || code == LG_BTN_VOL_DOWN || code == LG_BTN_MUTE;
}

static bool is_repeatable_relay_button(uint16_t code) {
    return code == LG_BTN_UP ||
           code == LG_BTN_DOWN ||
           code == LG_BTN_LEFT ||
           code == LG_BTN_RIGHT ||
           code == LG_BTN_VOL_UP ||
           code == LG_BTN_VOL_DOWN ||
           code == LG_BTN_CH_UP ||
           code == LG_BTN_CH_DOWN;
}

static void broadcast_line(const daemon_state_t *ds, const char *line) {
    for (int i = 0; i < MAX_CLIENTS; i++) {
        if (ds->clients[i] >= 0) {
            send_line(ds->clients[i], line);
        }
    }
}

static int count_active_clients(const daemon_state_t *ds) {
    int count = 0;
    for (int i = 0; i < MAX_CLIENTS; i++) {
        if (ds->clients[i] >= 0) count++;
    }
    return count;
}

static void release_uinput_held(daemon_state_t *ds) {
    if (ds->am.left_click_held) {
        if (ds->uinput_ok) {
            uinput_mouse_button(&ds->uinput, BTN_LEFT, false);
        }
        ds->am.left_click_held = false;
    }
    if (ds->am.active_linux_key != 0) {
        if (ds->uinput_ok) {
            uinput_key_event(&ds->uinput, ds->am.active_linux_key, false);
        }
        ds->am.active_linux_key = 0;
    }
    ds->am.active_button = LG_BTN_NONE;
}

static void reset_relay_transient_state(daemon_state_t *ds) {
    ds->relay_pending_dx = 0;
    ds->relay_pending_dy = 0;
    ds->relay_active_btn = LG_BTN_NONE;
    ds->relay_btn_press_ms = 0;
    ds->relay_btn_last_repeat_ms = 0;
}

static void flush_relay_move(daemon_state_t *ds, uint64_t t, bool force) {
    if (ds->relay_pending_dx == 0 && ds->relay_pending_dy == 0) return;
    if (!force && (t - ds->relay_last_move_ms < 16)) return;

    char msg[128];
    snprintf(msg, sizeof(msg),
             "{\"type\":\"relay_move\",\"dx\":%d,\"dy\":%d,\"down\":0}\n",
             ds->relay_pending_dx, ds->relay_pending_dy);
    broadcast_line(ds, msg);
    ds->relay_pending_dx = 0;
    ds->relay_pending_dy = 0;
    ds->relay_last_move_ms = t;
}

static void emit_relay_button(const daemon_state_t *ds, uint16_t code) {
    char msg[128];
    snprintf(msg, sizeof(msg),
             "{\"type\":\"relay_btn\",\"code\":\"0x%04X\",\"name\":\"%s\"}\n",
             code, lg_button_name(code));
    broadcast_line(ds, msg);
}

static void build_status_json(const daemon_state_t *ds, char *buf, size_t len) {
    char esc_name[128];
    char esc_path[64];
    char esc_err[128];
    json_escape(ds->connected ? ds->dev.name : "", esc_name, sizeof(esc_name));
    json_escape(ds->connected ? ds->dev.path : "", esc_path, sizeof(esc_path));
    json_escape(ds->last_error, esc_err, sizeof(esc_err));

    snprintf(
        buf, len,
        "{\"type\":\"status\",\"connected\":%s,\"uinputOk\":%s,"
        "\"deviceName\":\"%s\",\"hidraw\":\"%s\",\"vendorId\":\"0x%04X\",\"productId\":\"0x%04X\","
        "\"battery\":%u,\"pointerMode\":%s,\"scdLoaded\":%s,\"packets\":%llu,"
        "\"gyro\":[%d,%d,%d],\"accel\":[%d,%d,%d],\"omegaDps\":%.1f,"
        "\"lastButton\":\"0x%04X\",\"lastButtonName\":\"%s\","
        "\"sensitivityX\":%.0f,\"sensitivityY\":%.0f,\"shakeThreshold\":%.0f,"
        "\"deadzone\":%.1f,\"autoHideSec\":%.1f,\"alwaysPointer\":%s,"
        "\"invertX\":%s,\"invertY\":%s,\"invertWheel\":%s,\"swapAxes\":%s,"
        "\"relayMode\":%s,\"webosEnabled\":%s,\"webosVolumeAlways\":%s,"
        "\"forcedHidraw\":\"%s\",\"error\":\"%s\"}\n",
        ds->connected ? "true" : "false",
        ds->uinput_ok ? "true" : "false",
        esc_name, esc_path,
        ds->connected ? ds->dev.vendor_id : 0,
        ds->connected ? ds->dev.product_id : 0,
        (unsigned int)ds->battery_percent,
        ds->am.pointer_mode ? "true" : "false",
        ds->scd_loaded ? "true" : "false",
        (unsigned long long)ds->packet_count,
        ds->last_gyro[0], ds->last_gyro[1], ds->last_gyro[2],
        ds->last_accel[0], ds->last_accel[1], ds->last_accel[2],
        ds->am.last_omega_dps,
        ds->last_button, lg_button_name(ds->last_button),
        ds->am.cfg.sensitivity_x, ds->am.cfg.sensitivity_y, ds->am.cfg.shake_threshold,
        ds->am.cfg.deadzone_dps, ds->am.cfg.auto_hide_sec,
        ds->am.cfg.always_pointer ? "true" : "false",
        ds->am.cfg.invert_x ? "true" : "false",
        ds->am.cfg.invert_y ? "true" : "false",
        ds->am.cfg.invert_wheel ? "true" : "false",
        ds->am.cfg.swap_axes ? "true" : "false",
        ds->relay_mode ? "true" : "false",
        ds->webos_enabled ? "true" : "false",
        ds->webos_volume_always ? "true" : "false",
        ds->forced_hidraw,
        esc_err
    );
}

static void set_relay_mode(daemon_state_t *ds, bool enabled, bool emit_event) {
    ds->relay_mode = enabled;
    release_uinput_held(ds);
    reset_relay_transient_state(ds);
    airmouse_set_pointer_mode(&ds->am, true);
    if (emit_event) {
        char ev[64];
        snprintf(ev, sizeof(ev), "{\"type\":\"relay_mode\",\"enabled\":%s}\n",
                 enabled ? "true" : "false");
        broadcast_line(ds, ev);
        char status[1024];
        build_status_json(ds, status, sizeof(status));
        broadcast_line(ds, status);
    }
}

static void send_device_list(int client_fd) {
    hidraw_device_info_t list[HIDRAW_MAX_DEVICES];
    int count = hidraw_scan_devices(list, HIDRAW_MAX_DEVICES);

    char out[4096];
    size_t pos = (size_t)snprintf(out, sizeof(out), "{\"type\":\"devices\",\"items\":[");
    for (int i = 0; i < count && pos + 256 < sizeof(out); i++) {
        char esc_name[256];
        json_escape(list[i].name, esc_name, sizeof(esc_name));
        pos += (size_t)snprintf(
            out + pos, sizeof(out) - pos,
            "%s{\"path\":\"%s\",\"name\":\"%s\",\"vid\":\"0x%04X\",\"pid\":\"0x%04X\","
            "\"hasLgReports\":%s,\"score\":%d}",
            (i > 0) ? "," : "",
            list[i].path, esc_name,
            list[i].vendor_id, list[i].product_id,
            list[i].has_lg_reports ? "true" : "false",
            list[i].match_score
        );
    }
    snprintf(out + pos, sizeof(out) - pos, "]}\n");
    send_line(client_fd, out);
}

static void disconnect_remote(daemon_state_t *ds) {
    if (ds->hid_fd >= 0) {
        close(ds->hid_fd);
        ds->hid_fd = -1;
    }
    release_uinput_held(ds);
    reset_relay_transient_state(ds);
    ds->input_btn_held = false;
    ds->input_long_fired = false;
    ds->last_effective_btn = LG_BTN_NONE;
    ds->connected = false;
    ds->scd_loaded = false;
    ds->scd_retries = 0;
    ds->scd_reasm_len = 0;
    ds->startup_cmds_sent = false;
}

static void try_connect_remote(daemon_state_t *ds) {
    hidraw_device_info_t found;
    if (!hidraw_find_magic_remote(ds->forced_hidraw, &found)) {
        return;
    }

    int fd = hidraw_open_device(found.path);
    if (fd < 0) {
        snprintf(ds->last_error, sizeof(ds->last_error),
                 "Cannot open %s: %s", found.path, strerror(errno));
        return;
    }

    ds->hid_fd = fd;
    ds->dev = found;
    ds->connected = true;
    ds->scd_loaded = false;
    ds->scd_retries = 0;
    ds->scd_reasm_len = 0;
    ds->startup_cmds_sent = false;
    ds->last_error[0] = '\0';

    /* Reset IMU calibration to default first, then trigger async 0xF9 vendor commands */
    lg_scd_calibration_t def_cal;
    lg_scd_init_default(&def_cal);
    airmouse_set_calibration(&ds->am, &def_cal);
    airmouse_recalibrate_bias(&ds->am);

    fprintf(stderr, "[lg_magic_daemon] connected: %s (%s, %04X:%04X, score=%d)\n",
            found.name, found.path, found.vendor_id, found.product_id, found.match_score);
    fflush(stderr);

    hidraw_send_vendor_cmd_async(found.path, LG_CMD_MOTION_ACTIVE);
    hidraw_send_vendor_cmd_async(found.path, LG_CMD_READ_SCD);
}

static void handle_client_command(daemon_state_t *ds, int client_fd, const char *line) {
    char cmd[32] = {0};
    char key[64] = {0};
    char val[64] = {0};

    int n = sscanf(line, "%31s %63s %63s", cmd, key, val);
    if (n < 1) return;

    if (strcmp(cmd, "SET") == 0 && n >= 3) {
        airmouse_config_t cfg = ds->am.cfg;
        if (strcmp(key, "sensitivity_x") == 0) {
            float v = strtof(val, NULL);
            if (v >= 200.0f && v <= 4000.0f) cfg.sensitivity_x = v;
        } else if (strcmp(key, "sensitivity_y") == 0) {
            float v = strtof(val, NULL);
            if (v >= 200.0f && v <= 4000.0f) cfg.sensitivity_y = v;
        } else if (strcmp(key, "shake_threshold") == 0) {
            float v = strtof(val, NULL);
            if (v >= 60.0f && v <= 800.0f) cfg.shake_threshold = v;
        } else if (strcmp(key, "deadzone") == 0) {
            float v = strtof(val, NULL);
            if (v >= 0.0f && v <= 15.0f) cfg.deadzone_dps = v;
        } else if (strcmp(key, "auto_hide_sec") == 0) {
            float v = strtof(val, NULL);
            if (v >= 0.0f && v <= 60.0f) cfg.auto_hide_sec = v;
        } else if (strcmp(key, "always_pointer") == 0) {
            cfg.always_pointer = (atoi(val) != 0);
        } else if (strcmp(key, "invert_x") == 0) {
            cfg.invert_x = (atoi(val) != 0);
        } else if (strcmp(key, "invert_y") == 0) {
            cfg.invert_y = (atoi(val) != 0);
        } else if (strcmp(key, "invert_wheel") == 0) {
            cfg.invert_wheel = (atoi(val) != 0);
        } else if (strcmp(key, "swap_axes") == 0) {
            cfg.swap_axes = (atoi(val) != 0);
        } else if (strcmp(key, "webos_enabled") == 0) {
            bool en = (atoi(val) != 0);
            ds->webos_enabled = en;
            if (!en && ds->relay_mode) {
                set_relay_mode(ds, false, true);
            }
        } else if (strcmp(key, "webos_volume_always") == 0) {
            ds->webos_volume_always = (atoi(val) != 0);
        } else if (strcmp(key, "relay_mode") == 0) {
            set_relay_mode(ds, atoi(val) != 0, false);
        } else if (strcmp(key, "hidraw") == 0) {
            if (strcmp(ds->forced_hidraw, val) != 0) {
                snprintf(ds->forced_hidraw, sizeof(ds->forced_hidraw), "%s", val);
                disconnect_remote(ds);
                try_connect_remote(ds);
            }
        }
        airmouse_set_config(&ds->am, &cfg);

        char status[1024];
        build_status_json(ds, status, sizeof(status));
        send_line(client_fd, status);
    } else if (strcmp(cmd, "CMD") == 0 && n >= 2) {
        if (strcmp(key, "calibrate") == 0) {
            airmouse_recalibrate_bias(&ds->am);
        } else if (strcmp(key, "toggle_pointer") == 0) {
            airmouse_set_pointer_mode(&ds->am, !ds->am.pointer_mode);
        } else if (strcmp(key, "pointer_on") == 0) {
            airmouse_set_pointer_mode(&ds->am, true);
        } else if (strcmp(key, "toggle_relay") == 0) {
            if (ds->webos_enabled) {
                set_relay_mode(ds, !ds->relay_mode, true);
                return;
            }
        } else if (strcmp(key, "rescan") == 0) {
            disconnect_remote(ds);
            try_connect_remote(ds);
        } else if (strcmp(key, "list_devices") == 0) {
            send_device_list(client_fd);
            return;
        } else if (strcmp(key, "status") == 0) {
            char status[1024];
            build_status_json(ds, status, sizeof(status));
            send_line(client_fd, status);
            return;
        } else if (strcmp(key, "quit") == 0) {
            g_running = 0;
            return;
        }
        char status[1024];
        build_status_json(ds, status, sizeof(status));
        send_line(client_fd, status);
    }
}

static void handle_scd_input_report(daemon_state_t *ds, const uint8_t *buf, ssize_t len) {
    if (ds->scd_loaded || len < 4) return;

    /* Single-frame 260-byte payload (if kernel delivers already reassembled) */
    if (len >= LG_SCD_PAYLOAD_LEN) {
        lg_scd_calibration_t scd;
        if (lg_parse_scd(buf, (size_t)len, &scd)) {
            airmouse_set_calibration(&ds->am, &scd);
            ds->scd_loaded = true;
            fprintf(stderr, "[lg_magic_daemon] SCD loaded (single frame, dt=%.4f, rot90=%d, g00=%.6f, g01=%.6f)\n",
                    scd.sample_dt, scd.z_rot90_corrected ? 1 : 0, scd.gyro_matrix[0], scd.gyro_matrix[1]);
            fflush(stderr);
            return;
        }
    }

    /*
     * Chunked BLE 0xF9 0x17 SCD reply (verified on LGE MR22N):
     *   buf[0] = 0xF9
     *   buf[1] = 0x17 (SCD opcode)
     *   buf[2] = remaining_chunks (1 for first chunk, 0 for final chunk)
     *   buf[3] = chunk payload length (e.g. 0x96 = 150, then 0x6E = 110 -> total 260 bytes)
     *   buf[4..] = payload slice
     */
    if (buf[1] != LG_CMD_READ_SCD) return;

    uint8_t more = buf[2];
    size_t chunk_len = buf[3];
    size_t avail = (size_t)len - 4;
    if (chunk_len == 0 || chunk_len > avail) {
        chunk_len = avail;
    }

    if (more != 0 && ds->scd_reasm_len == 0) {
        /* Start of new multi-chunk SCD */
        ds->scd_reasm_len = 0;
    }

    if (ds->scd_reasm_len + chunk_len <= sizeof(ds->scd_reasm)) {
        memcpy(ds->scd_reasm + ds->scd_reasm_len, buf + 4, chunk_len);
        ds->scd_reasm_len += chunk_len;
    } else {
        ds->scd_reasm_len = 0;
        return;
    }

    if (more == 0 || ds->scd_reasm_len >= LG_SCD_PAYLOAD_LEN) {
        lg_scd_calibration_t scd;
        if (lg_parse_scd(ds->scd_reasm, ds->scd_reasm_len, &scd)) {
            airmouse_set_calibration(&ds->am, &scd);
            ds->scd_loaded = true;
            fprintf(stderr,
                    "[lg_magic_daemon] SCD loaded (%zu bytes, dt=%.4f, acc_scale=%d, rot90=%d, g=[%.5f,%.5f,%.5f])\n",
                    ds->scd_reasm_len, scd.sample_dt, scd.accel_scale_valid ? 1 : 0,
                    scd.z_rot90_corrected ? 1 : 0,
                    scd.gyro_matrix[0], scd.gyro_matrix[1], scd.gyro_matrix[2]);
            fflush(stderr);
        } else {
            fprintf(stderr, "[lg_magic_daemon] SCD parse rejected (%zu bytes)\n", ds->scd_reasm_len);
            fflush(stderr);
        }
        ds->scd_reasm_len = 0;
    }
}

static void process_hid_packet(daemon_state_t *ds, const uint8_t *buf, ssize_t len, uint64_t t) {
    if (len <= 0) return;

    /* Handle asynchronous 0xF9 SCD payload arriving on input stream */
    if (buf[0] == LG_REPORT_ID_VENDOR_CMD) {
        handle_scd_input_report(ds, buf, len);
        return;
    }

    lg_motion_report_t rep;
    if (!lg_parse_motion_report(buf, (size_t)len, &rep)) {
        return;
    }

    ds->packet_count++;
    ds->battery_percent = rep.battery_percent;
    ds->last_gyro[0]    = rep.gyro_x;
    ds->last_gyro[1]    = rep.gyro_y;
    ds->last_gyro[2]    = rep.gyro_z;
    ds->last_accel[0]   = rep.accel_x;
    ds->last_accel[1]   = rep.accel_y;
    ds->last_accel[2]   = rep.accel_z;
    if (rep.button_code != LG_BTN_NONE && !lg_is_stream_marker(rep.button_code)) {
        ds->last_button = rep.button_code;
    }

    /* Retry SCD request once asynchronously after first motion packet arrives */
    if (!ds->startup_cmds_sent) {
        ds->startup_cmds_sent = true;
        if (!ds->scd_loaded && ds->scd_retries < 2) {
            ds->scd_retries++;
            hidraw_send_vendor_cmd_async(ds->dev.path, LG_CMD_READ_SCD);
        }
    }

    uint16_t effective_btn = lg_is_stream_marker(rep.button_code)
                                 ? ds->last_effective_btn
                                 : rep.button_code;
    ds->last_effective_btn = effective_btn;

    bool input_now = is_input_button(effective_btn);
    if (ds->webos_enabled) {
        if (input_now) {
            if (!ds->input_btn_held) {
                ds->input_btn_held = true;
                ds->input_long_fired = false;
                ds->input_press_ms = t;
            } else if (!ds->input_long_fired && (t - ds->input_press_ms >= 1500)) {
                ds->input_long_fired = true;
                broadcast_line(ds, "{\"type\":\"relay_action\",\"action\":\"tv_power_off\"}\n");
            }
        } else if (ds->input_btn_held) {
            bool was_long = ds->input_long_fired;
            ds->input_btn_held = false;
            ds->input_long_fired = false;
            if (!was_long) {
                set_relay_mode(ds, !ds->relay_mode, true);
                return;
            }
        }
    }

    lg_motion_report_t am_rep = rep;
    if (ds->webos_enabled && input_now) {
        am_rep.button_code = LG_BTN_NONE;
    }
    if (ds->webos_enabled && !ds->relay_mode && ds->webos_volume_always &&
        is_volume_button(effective_btn)) {
        am_rep.button_code = LG_BTN_NONE;
    }

    airmouse_output_t out;
    airmouse_process(&ds->am, &am_rep, &out);

    if (!ds->relay_mode) {
        if (ds->uinput_ok) {
            if (out.dx != 0 || out.dy != 0 || out.wheel != 0) {
                uinput_mouse_move(&ds->uinput, out.dx, out.dy, out.wheel);
            }
            if (out.btn_left_changed) {
                uinput_mouse_button(&ds->uinput, BTN_LEFT, out.btn_left_down);
            }
            if (out.key_released != 0) {
                uinput_key_event(&ds->uinput, out.key_released, false);
            }
            if (out.key_pressed != 0) {
                uinput_key_event(&ds->uinput, out.key_pressed, true);
            }
            if (out.wheel_key_pulse != 0) {
                uinput_key_pulse(&ds->uinput, out.wheel_key_pulse);
            }
        }

        if (ds->webos_enabled && ds->webos_volume_always) {
            uint16_t vbtn = is_volume_button(effective_btn) ? effective_btn : LG_BTN_NONE;
            if (vbtn != ds->relay_active_btn) {
                ds->relay_active_btn = vbtn;
                if (vbtn != LG_BTN_NONE) {
                    emit_relay_button(ds, vbtn);
                    ds->relay_btn_press_ms = t;
                    ds->relay_btn_last_repeat_ms = t;
                } else {
                    ds->relay_btn_press_ms = 0;
                    ds->relay_btn_last_repeat_ms = 0;
                }
            }
        }
        return;
    }

    /* Relay mode: never emit /dev/uinput events; forward cursor and buttons over IPC */
    uint16_t rbtn = effective_btn;
    if (input_now || (rbtn == LG_BTN_WHEEL_CLICK && ds->am.left_click_held)) {
        rbtn = LG_BTN_NONE;
    }
    if (rbtn == LG_BTN_UP || rbtn == LG_BTN_DOWN ||
        rbtn == LG_BTN_LEFT || rbtn == LG_BTN_RIGHT) {
        ds->relay_last_dpad_ms = t;
    }

    /* In webOS relay mode, wake cursor on gentle remote movement (no hard shake needed) */
    if (!ds->am.pointer_mode &&
        rbtn == LG_BTN_NONE &&
        ds->am.last_omega_dps >= 45.0f &&
        (t - ds->relay_last_dpad_ms >= 350)) {
        airmouse_set_pointer_mode(&ds->am, true);
    }

    if (out.dx != 0 || out.dy != 0) {
        ds->relay_pending_dx += out.dx;
        ds->relay_pending_dy += out.dy;
        flush_relay_move(ds, t, false);
    }
    if (out.btn_left_changed && out.btn_left_down) {
        flush_relay_move(ds, t, true);
        broadcast_line(ds, "{\"type\":\"relay_click\"}\n");
    }
    if (out.wheel != 0) {
        char smsg[64];
        snprintf(smsg, sizeof(smsg), "{\"type\":\"relay_scroll\",\"dy\":%d}\n", out.wheel);
        broadcast_line(ds, smsg);
    }
    if (out.wheel_key_pulse != 0) {
        emit_relay_button(ds, (out.wheel_key_pulse == KEY_UP) ? LG_BTN_UP : LG_BTN_DOWN);
    }

    if (rbtn != ds->relay_active_btn) {
        ds->relay_active_btn = rbtn;
        if (rbtn != LG_BTN_NONE) {
            flush_relay_move(ds, t, true);
            emit_relay_button(ds, rbtn);
            ds->relay_btn_press_ms = t;
            ds->relay_btn_last_repeat_ms = t;
        } else {
            ds->relay_btn_press_ms = 0;
            ds->relay_btn_last_repeat_ms = 0;
        }
    }
}

int main(int argc, char **argv) {
    int ipc_port = DEFAULT_IPC_PORT;
    daemon_state_t ds;
    memset(&ds, 0, sizeof(ds));
    ds.hid_fd = -1;
    snprintf(ds.forced_hidraw, sizeof(ds.forced_hidraw), "auto");

    char client_bufs[MAX_CLIENTS][512];
    size_t client_lens[MAX_CLIENTS];
    for (int i = 0; i < MAX_CLIENTS; i++) {
        ds.clients[i] = -1;
        client_lens[i] = 0;
    }

    airmouse_config_t cfg;
    airmouse_config_default(&cfg);

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--port") == 0 && i + 1 < argc) {
            ipc_port = atoi(argv[++i]);
        } else if (strcmp(argv[i], "--hidraw") == 0 && i + 1 < argc) {
            snprintf(ds.forced_hidraw, sizeof(ds.forced_hidraw), "%s", argv[++i]);
        } else if (strcmp(argv[i], "--sens-x") == 0 && i + 1 < argc) {
            cfg.sensitivity_x = strtof(argv[++i], NULL);
        } else if (strcmp(argv[i], "--sens-y") == 0 && i + 1 < argc) {
            cfg.sensitivity_y = strtof(argv[++i], NULL);
        } else if (strcmp(argv[i], "--shake") == 0 && i + 1 < argc) {
            cfg.shake_threshold = strtof(argv[++i], NULL);
        } else if (strcmp(argv[i], "--always-pointer") == 0) {
            cfg.always_pointer = true;
        }
    }

    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);
    signal(SIGPIPE, SIG_IGN);

    airmouse_init(&ds.am, &cfg);

    ds.uinput_ok = uinput_init(&ds.uinput);
    if (!ds.uinput_ok) {
        snprintf(ds.last_error, sizeof(ds.last_error),
                 "Failed to open /dev/uinput (%s). Root required.", strerror(errno));
        fprintf(stderr, "[lg_magic_daemon] %s\n", ds.last_error);
    }

    int srv_fd = create_ipc_server(ipc_port);
    if (srv_fd < 0) {
        fprintf(stderr, "[lg_magic_daemon] Failed to bind 127.0.0.1:%d (%s)\n",
                ipc_port, strerror(errno));
    }

    try_connect_remote(&ds);
    ds.last_scan_ms = now_ms();

    fprintf(stderr, "[lg_magic_daemon] started (pid=%d, port=%d, uinput=%d, connected=%d)\n",
            (int)getpid(), ipc_port, ds.uinput_ok ? 1 : 0, ds.connected ? 1 : 0);
    fflush(stderr);

    FILE *pf = fopen("/data/local/tmp/lg_magic.pid", "w");
    if (pf) {
        fprintf(pf, "%d\n", (int)getpid());
        fclose(pf);
    }

    while (g_running) {
        struct pollfd pfds[2 + MAX_CLIENTS];
        int nfds = 0;

        int hid_pfd_idx = -1;
        if (ds.hid_fd >= 0) {
            hid_pfd_idx = nfds;
            pfds[nfds].fd = ds.hid_fd;
            pfds[nfds].events = POLLIN;
            pfds[nfds].revents = 0;
            nfds++;
        }

        int srv_pfd_idx = -1;
        if (srv_fd >= 0) {
            srv_pfd_idx = nfds;
            pfds[nfds].fd = srv_fd;
            pfds[nfds].events = POLLIN;
            pfds[nfds].revents = 0;
            nfds++;
        }

        int client_pfd_map[MAX_CLIENTS];
        for (int i = 0; i < MAX_CLIENTS; i++) {
            client_pfd_map[i] = -1;
            if (ds.clients[i] >= 0) {
                client_pfd_map[i] = nfds;
                pfds[nfds].fd = ds.clients[i];
                pfds[nfds].events = POLLIN;
                pfds[nfds].revents = 0;
                nfds++;
            }
        }

        int poll_timeout = ((ds.relay_mode && (ds.relay_pending_dx != 0 || ds.relay_pending_dy != 0)) ||
                            ds.input_btn_held ||
                            ds.relay_active_btn != LG_BTN_NONE)
                               ? 16
                               : 100;
        int prc = poll(pfds, (nfds_t)nfds, poll_timeout);
        uint64_t t = now_ms();

        /* Read HID reports if available */
        if (prc > 0 && hid_pfd_idx >= 0) {
            short re = pfds[hid_pfd_idx].revents;
            if (re & (POLLERR | POLLHUP | POLLNVAL)) {
                fprintf(stderr, "[lg_magic_daemon] disconnected (%s): poll revents=0x%x\n",
                        ds.dev.path, (unsigned int)re);
                fflush(stderr);
                disconnect_remote(&ds);
            } else if (re & POLLIN) {
                uint8_t rbuf[300];
                for (int burst = 0; burst < 16; burst++) {
                    ssize_t rlen = read(ds.hid_fd, rbuf, sizeof(rbuf));
                    if (rlen > 0) {
                        process_hid_packet(&ds, rbuf, rlen, now_ms());
                    } else if (rlen < 0 && (errno == EAGAIN || errno == EWOULDBLOCK || errno == EINTR)) {
                        if (errno == EINTR) continue;
                        break;
                    } else {
                        fprintf(stderr, "[lg_magic_daemon] disconnected (%s): rlen=%zd errno=%d (%s)\n",
                                ds.dev.path, rlen, errno, strerror(errno));
                        fflush(stderr);
                        disconnect_remote(&ds);
                        break;
                    }
                }
            }
        }

        /* Timers: INPUT long-press, relay cursor flush, and repeatable button auto-repeat */
        t = now_ms();
        if (ds.webos_enabled && ds.input_btn_held && !ds.input_long_fired &&
            (t - ds.input_press_ms >= 1500)) {
            ds.input_long_fired = true;
            broadcast_line(&ds, "{\"type\":\"relay_action\",\"action\":\"tv_power_off\"}\n");
        }
        if (ds.relay_mode) {
            flush_relay_move(&ds, t, false);
        }
        if (ds.relay_active_btn != LG_BTN_NONE &&
            is_repeatable_relay_button(ds.relay_active_btn) &&
            (ds.relay_mode || (ds.webos_enabled && ds.webos_volume_always && is_volume_button(ds.relay_active_btn))) &&
            (t - ds.relay_btn_press_ms >= 400) &&
            (t - ds.relay_btn_last_repeat_ms >= 110)) {
            emit_relay_button(&ds, ds.relay_active_btn);
            ds.relay_btn_last_repeat_ms = t;
        }

        /* Accept new Android app IPC clients */
        if (prc > 0 && srv_pfd_idx >= 0 && (pfds[srv_pfd_idx].revents & POLLIN)) {
            int cfd = accept(srv_fd, NULL, NULL);
            if (cfd >= 0) {
                int fl = fcntl(cfd, F_GETFL, 0);
                if (fl >= 0) fcntl(cfd, F_SETFL, fl | O_NONBLOCK);
                bool stored = false;
                for (int i = 0; i < MAX_CLIENTS; i++) {
                    if (ds.clients[i] < 0) {
                        ds.clients[i] = cfd;
                        client_lens[i] = 0;
                        stored = true;
                        char status[1024];
                        build_status_json(&ds, status, sizeof(status));
                        send_line(cfd, status);
                        break;
                    }
                }
                if (!stored) close(cfd);
            }
        }

        /* Read commands from IPC clients */
        if (prc > 0) {
            for (int i = 0; i < MAX_CLIENTS; i++) {
                int pi = client_pfd_map[i];
                if (pi < 0 || !(pfds[pi].revents & (POLLIN | POLLHUP | POLLERR))) continue;

                char tmp[256];
                ssize_t n = recv(ds.clients[i], tmp, sizeof(tmp), 0);
                if (n <= 0) {
                    close(ds.clients[i]);
                    ds.clients[i] = -1;
                    client_lens[i] = 0;
                    if (count_active_clients(&ds) == 0 && ds.relay_mode) {
                        set_relay_mode(&ds, false, false);
                    }
                    continue;
                }

                for (ssize_t k = 0; k < n; k++) {
                    char ch = tmp[k];
                    if (ch == '\n' || ch == '\r') {
                        if (client_lens[i] > 0) {
                            client_bufs[i][client_lens[i]] = '\0';
                            handle_client_command(&ds, ds.clients[i], client_bufs[i]);
                            client_lens[i] = 0;
                        }
                    } else if (client_lens[i] + 1 < sizeof(client_bufs[i])) {
                        client_bufs[i][client_lens[i]++] = ch;
                    }
                }
            }
        }

        /* Periodically scan for hotplugged Magic Remote every 1.5s while disconnected */
        if (!ds.connected && (t - ds.last_scan_ms >= 1500)) {
            ds.last_scan_ms = t;
            try_connect_remote(&ds);
        }

        /* Broadcast live status telemetry at ~8 Hz to connected Android UI clients */
        if (t - ds.last_broadcast_ms >= 125) {
            ds.last_broadcast_ms = t;
            if (count_active_clients(&ds) > 0) {
                char status[1024];
                build_status_json(&ds, status, sizeof(status));
                broadcast_line(&ds, status);
            }
        }
    }

    for (int i = 0; i < MAX_CLIENTS; i++) {
        if (ds.clients[i] >= 0) close(ds.clients[i]);
    }
    if (srv_fd >= 0) close(srv_fd);
    disconnect_remote(&ds);
    uinput_destroy(&ds.uinput);
    return 0;
}
