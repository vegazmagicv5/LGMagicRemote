#define _DEFAULT_SOURCE
#define _POSIX_C_SOURCE 200809L

#include "hidraw_scanner.h"

#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/hidraw.h>
#include <linux/input.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

#ifndef BUS_BLUETOOTH
#define BUS_BLUETOOTH 0x05
#endif

static bool str_contains_ci(const char *haystack, const char *needle) {
    if (!haystack || !needle || !*needle) return false;
    size_t nlen = strlen(needle);
    for (const char *p = haystack; *p; p++) {
        size_t i = 0;
        while (i < nlen && p[i] &&
               tolower((unsigned char)p[i]) == tolower((unsigned char)needle[i])) {
            i++;
        }
        if (i == nlen) return true;
    }
    return false;
}

/*
 * Scan raw HID Report Descriptor bytes for Report ID items (tag 0x85 <id>).
 * Genuine LG Magic Remotes (MR19 - MR25+) declare Report ID 0xFD (motion/buttons)
 * and Report ID 0xF9 (vendor command / SCD).
 */
static bool descriptor_has_lg_reports(const uint8_t *desc, uint32_t size) {
    bool has_fd = false;
    bool has_f9 = false;

    uint32_t i = 0;
    while (i < size) {
        uint8_t prefix = desc[i];
        if (prefix == 0xFE) {
            /* Long item: [0xFE, data_size, long_tag, data...] */
            if (i + 1 >= size) break;
            uint32_t dlen = desc[i + 1];
            i += 3 + dlen;
            continue;
        }
        uint32_t bsize = prefix & 0x03u;
        if (bsize == 3) bsize = 4;

        /* Global Report ID item: prefix == 0x85, 1-byte data */
        if (prefix == 0x85 && i + 1 < size) {
            uint8_t report_id = desc[i + 1];
            if (report_id == LG_REPORT_ID_MOTION) has_fd = true;
            if (report_id == LG_REPORT_ID_VENDOR_CMD) has_f9 = true;
        }

        i += 1 + bsize;
    }
    return has_fd && has_f9;
}

static int compute_match_score(const hidraw_device_info_t *info) {
    int score = 0;

    if (info->has_lg_reports) {
        score += 100;
    }

    /* LG Electronics / Broadcom Magic Remote VIDs (USB: 0x043E, BT SIG: 0x00C4 / 0x000F) */
    if (info->vendor_id == 0x043E || info->vendor_id == 0x00C4 || info->vendor_id == 0x000F) {
        score += 40;
    }

    if (info->bustype == BUS_BLUETOOTH) {
        score += 10;
    }

    if (str_contains_ci(info->name, "magic")) score += 50;
    if (str_contains_ci(info->name, "lge"))   score += 35;
    if (str_contains_ci(info->name, "mr19") ||
        str_contains_ci(info->name, "mr20") ||
        str_contains_ci(info->name, "mr21") ||
        str_contains_ci(info->name, "mr22") ||
        str_contains_ci(info->name, "mr23") ||
        str_contains_ci(info->name, "mr24") ||
        str_contains_ci(info->name, "mr25") ||
        str_contains_ci(info->name, "mr26")) {
        score += 50;
    }

    /* Must have at least strong LG/Magic indicator (not just Bluetooth!) */
    if (!info->has_lg_reports && score < 50) {
        return 0;
    }
    return score;
}

static bool probe_hidraw_path(const char *path, hidraw_device_info_t *info) {
    memset(info, 0, sizeof(*info));
    snprintf(info->path, sizeof(info->path), "%s", path);

    int fd = open(path, O_RDONLY | O_NONBLOCK);
    if (fd < 0) {
        return false;
    }

    struct hidraw_devinfo devinfo;
    memset(&devinfo, 0, sizeof(devinfo));
    if (ioctl(fd, HIDIOCGRAWINFO, &devinfo) == 0) {
        info->bustype    = devinfo.bustype;
        info->vendor_id  = (uint16_t)devinfo.vendor;
        info->product_id = (uint16_t)devinfo.product;
    }

    char raw_name[128];
    memset(raw_name, 0, sizeof(raw_name));
    if (ioctl(fd, HIDIOCGRAWNAME(sizeof(raw_name) - 1), raw_name) >= 0) {
        snprintf(info->name, sizeof(info->name), "%s", raw_name);
    } else {
        snprintf(info->name, sizeof(info->name), "Unknown HID (%s)", path);
    }

    int desc_size = 0;
    if (ioctl(fd, HIDIOCGRDESCSIZE, &desc_size) == 0 &&
        desc_size > 0 && desc_size <= HID_MAX_DESCRIPTOR_SIZE) {
        struct hidraw_report_descriptor rdesc;
        memset(&rdesc, 0, sizeof(rdesc));
        rdesc.size = (uint32_t)desc_size;
        if (ioctl(fd, HIDIOCGRDESC, &rdesc) == 0) {
            info->has_lg_reports = descriptor_has_lg_reports(rdesc.value, rdesc.size);
        }
    }

    close(fd);
    info->match_score = compute_match_score(info);
    return true;
}

int hidraw_scan_devices(hidraw_device_info_t *list, int max_count) {
    if (!list || max_count <= 0) return 0;

    DIR *dir = opendir("/dev");
    if (!dir) return 0;

    int count = 0;
    struct dirent *ent;
    while ((ent = readdir(dir)) != NULL && count < max_count) {
        if (strncmp(ent->d_name, "hidraw", 6) != 0) continue;
        char path[64];
        snprintf(path, sizeof(path), "/dev/%.48s", ent->d_name);
        if (probe_hidraw_path(path, &list[count])) {
            count++;
        }
    }
    closedir(dir);
    return count;
}

bool hidraw_find_magic_remote(const char *forced_path, hidraw_device_info_t *out) {
    if (!out) return false;

    if (forced_path && forced_path[0] != '\0' && strcmp(forced_path, "auto") != 0) {
        return probe_hidraw_path(forced_path, out);
    }

    hidraw_device_info_t list[HIDRAW_MAX_DEVICES];
    int count = hidraw_scan_devices(list, HIDRAW_MAX_DEVICES);
    int best_idx = -1;
    int best_score = 0;

    for (int i = 0; i < count; i++) {
        if (list[i].match_score > best_score) {
            best_score = list[i].match_score;
            best_idx = i;
        }
    }

    if (best_idx >= 0) {
        *out = list[best_idx];
        return true;
    }
    return false;
}

int hidraw_open_device(const char *path) {
    if (!path) return -1;
    int fd = open(path, O_RDWR | O_NONBLOCK);
    if (fd < 0) {
        fd = open(path, O_RDONLY | O_NONBLOCK);
    }
    return fd;
}

typedef struct {
    char    path[64];
    uint8_t opcode;
} vendor_cmd_arg_t;

static void *vendor_cmd_worker(void *arg) {
    vendor_cmd_arg_t *req = (vendor_cmd_arg_t *)arg;
    if (!req) return NULL;

    int fd = open(req->path, O_RDWR | O_NONBLOCK);
    if (fd >= 0) {
        uint8_t buf[2] = { LG_REPORT_ID_VENDOR_CMD, req->opcode };
        int rc = ioctl(fd, HIDIOCSFEATURE(sizeof(buf)), buf);
        if (rc < 0) {
            uint8_t padded[201];
            memset(padded, 0, sizeof(padded));
            padded[0] = LG_REPORT_ID_VENDOR_CMD;
            padded[1] = req->opcode;
            ioctl(fd, HIDIOCSFEATURE(sizeof(padded)), padded);
        }
        close(fd);
    }
    free(req);
    return NULL;
}

void hidraw_send_vendor_cmd_async(const char *path, uint8_t opcode) {
    if (!path || !path[0]) return;
    vendor_cmd_arg_t *req = (vendor_cmd_arg_t *)calloc(1, sizeof(*req));
    if (!req) return;
    snprintf(req->path, sizeof(req->path), "%s", path);
    req->opcode = opcode;

    pthread_t tid;
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    if (pthread_create(&tid, &attr, vendor_cmd_worker, req) != 0) {
        free(req);
    }
    pthread_attr_destroy(&attr);
}
