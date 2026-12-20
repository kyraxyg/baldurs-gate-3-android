/* Debug-mode diagnostics (enabled with BG3_DEBUG=1 from the launcher's "Debug mode" switch).
 *
 * Writes these files into $BG3_USER_DIR so a black screen / hang can be diagnosed without adb:
 *   debug_files.log         every file the game opens (path, result, errno) + failed stat/access
 *   debug_guest_output.log  the game's own stdout/stderr (normally only in logcat as BG3OUT)
 *   debug_events.log        input events delivered to the game + unimplemented imports it called
 *   runtime.log             heartbeat lines from the watchdog in android_main.c
 * Each file is capped so a long session cannot fill the storage.
 */
#include "bg3_cpu.h"

#include <errno.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#define DBG_FILES_CAP  (48L * 1024 * 1024)
#define DBG_OUTPUT_CAP (32L * 1024 * 1024)

static int g_dbg = -1;
static pthread_mutex_t g_dbg_lock = PTHREAD_MUTEX_INITIALIZER;
static FILE *g_files_log;
static FILE *g_out_log;
static FILE *g_events_log;
static long g_events_bytes;
static long g_files_bytes;
static long g_out_bytes;
static struct timespec g_t0;

int bg3_dbg_enabled(void) {
    int v = __atomic_load_n(&g_dbg, __ATOMIC_ACQUIRE);
    if (v >= 0) return v;
    const char *e = getenv("BG3_DEBUG");
    v = (e && e[0] == '1') ? 1 : 0;
    clock_gettime(CLOCK_MONOTONIC, &g_t0);
    __atomic_store_n(&g_dbg, v, __ATOMIC_RELEASE);
    return v;
}

double bg3_dbg_uptime(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (double)(t.tv_sec - g_t0.tv_sec) + (double)(t.tv_nsec - g_t0.tv_nsec) / 1e9;
}

static FILE *open_in_user_dir(const char *name) {
    const char *ud = getenv("BG3_USER_DIR");
    if (!ud || !ud[0]) return NULL;
    char p[768];
    snprintf(p, sizeof(p), "%s/%s", ud, name);
    return fopen(p, "w");
}

/* Time the engine last touched a calibration shader/page: vk_bridge dumps the SPIR-V of
 * shader modules created shortly after it (HDR calibration analysis). */
static volatile double g_shader_hint = -1.0;
double bg3_dbg_shader_hint_time(void) { return g_shader_hint; }

void bg3_dbg_file_op(const char *op, const char *path, long result, int err) {
    if (!bg3_dbg_enabled()) return;
    if (path && strstr(path, "Calibration")) g_shader_hint = bg3_dbg_uptime();
    pthread_mutex_lock(&g_dbg_lock);
    if (!g_files_log) {
        g_files_log = open_in_user_dir("debug_files.log");
        if (g_files_log) {
            g_files_bytes = fprintf(g_files_log, "# time_s op result errno path\n");
        }
    }
    if (g_files_log && g_files_bytes < DBG_FILES_CAP) {
        int n;
        if (result < 0) {
            n = fprintf(g_files_log, "%9.3f %-7s FAIL %s %s\n", bg3_dbg_uptime(), op,
                        strerror(err), path ? path : "(null)");
        } else {
            n = fprintf(g_files_log, "%9.3f %-7s ok   %ld %s\n", bg3_dbg_uptime(), op,
                        result, path ? path : "(null)");
        }
        if (n > 0) g_files_bytes += n;
        if (g_files_bytes >= DBG_FILES_CAP) fprintf(g_files_log, "# size cap reached, stopping\n");
        fflush(g_files_log);
    }
    pthread_mutex_unlock(&g_dbg_lock);
}

void bg3_dbg_note(const char *line) {
    if (!bg3_dbg_enabled() || !line) return;
    pthread_mutex_lock(&g_dbg_lock);
    if (!g_events_log) g_events_log = open_in_user_dir("debug_events.log");
    if (g_events_log && g_events_bytes < DBG_OUTPUT_CAP) {
        int n = fprintf(g_events_log, "%9.3f %s\n", bg3_dbg_uptime(), line);
        if (n > 0) g_events_bytes += n;
        fflush(g_events_log);
    }
    pthread_mutex_unlock(&g_dbg_lock);
}

void bg3_dbg_guest_output(int fd, const void *buf, size_t len) {
    if (!bg3_dbg_enabled() || !buf || len == 0) return;
    pthread_mutex_lock(&g_dbg_lock);
    if (!g_out_log) g_out_log = open_in_user_dir("debug_guest_output.log");
    if (g_out_log && g_out_bytes < DBG_OUTPUT_CAP) {
        if (fd == 2) fputs("[err] ", g_out_log);
        fwrite(buf, 1, len, g_out_log);
        if (((const char *)buf)[len - 1] != '\n') fputc('\n', g_out_log);
        g_out_bytes += (long)len + 7;
        fflush(g_out_log);
    }
    pthread_mutex_unlock(&g_dbg_lock);
}
