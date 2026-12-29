#ifndef HIDRAW_SCANNER_H
#define HIDRAW_SCANNER_H

#include "lg_protocol.h"

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define HIDRAW_MAX_DEVICES 32

typedef struct {
    char     path[64];
    char     name[128];
    uint32_t bustype;
    uint16_t vendor_id;
    uint16_t product_id;
    bool     has_lg_reports;  /* HID descriptor contains Report ID 0xFD or 0xF9 */
    int      match_score;     /* >0 means likely LG Magic Remote */
} hidraw_device_info_t;

/* Enumerate all accessible /dev/hidraw* devices and compute LG match scores. */
int hidraw_scan_devices(hidraw_device_info_t *list, int max_count);

/* Find the best matching LG Magic Remote (or exact forced_path if non-empty and != "auto"). */
bool hidraw_find_magic_remote(const char *forced_path, hidraw_device_info_t *out);

/* Open hidraw path (O_RDWR | O_NONBLOCK, fallback O_RDONLY | O_NONBLOCK). Returns fd or -1. */
int hidraw_open_device(const char *path);

/* Send a 2-byte vendor command on Feature Report 0xF9 asynchronously (never blocks poll loop). */
void hidraw_send_vendor_cmd_async(const char *path, uint8_t opcode);

#ifdef __cplusplus
}
#endif

#endif /* HIDRAW_SCANNER_H */
