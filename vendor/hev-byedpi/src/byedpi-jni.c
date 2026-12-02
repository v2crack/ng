/* Isolated, single-use lifecycle for the ByeDPI tunnel. */
#include <jni.h>
#include <pthread.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include "hev-main.h"
#include "hev-socks5-tunnel.h"
#include "byedpi-diag.h"

unsigned int byedpi_diag_counters[BYEDPI_DIAG_COUNT];

/* Order is defined by enum byedpi_diag_counter in byedpi-diag.h. */
JNIEXPORT jlongArray JNICALL
Java_com_v2ray_ang_service_ByeDpiHevNative_diagnosticCounters(JNIEnv *env, jclass cls) {
    (void)cls;
    jlong values[BYEDPI_DIAG_COUNT];
    for (int i = 0; i < BYEDPI_DIAG_COUNT; i++)
        values[i] = __atomic_load_n(&byedpi_diag_counters[i], __ATOMIC_RELAXED);
    jlongArray result = (*env)->NewLongArray(env, BYEDPI_DIAG_COUNT);
    if (result) (*env)->SetLongArrayRegion(env, result, 0, BYEDPI_DIAG_COUNT, values);
    return result;
}

enum { IDLE, STARTING, RUNNING, STOPPING, STOPPED, FAILED };
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static int status = IDLE;
static int stop_requested;
static char *path;
static int owned_fd = -1;

void byedpi_ready(void) {
    pthread_mutex_lock(&lock);
    if (stop_requested) {
        status = STOPPING;
        hev_socks5_tunnel_stop();
    } else status = RUNNING;
    pthread_mutex_unlock(&lock);
}
void byedpi_exiting(void) {
    pthread_mutex_lock(&lock);
    if (status == RUNNING) status = STOPPING;
    pthread_mutex_unlock(&lock);
}
static void *worker(void *unused) {
    (void)unused;
    /* Only this worker blocks SIGPIPE; no process-wide signal changes. */
    sigset_t signals;
    sigemptyset(&signals); sigaddset(&signals, SIGPIPE);
    pthread_sigmask(SIG_BLOCK, &signals, NULL);
    int rc = hev_socks5_tunnel_main_from_file(path, owned_fd);
    close(owned_fd);
    free(path);
    pthread_mutex_lock(&lock);
    owned_fd = -1; path = NULL;
    status = rc < 0 ? FAILED : STOPPED;
    pthread_mutex_unlock(&lock);
    return NULL;
}
JNIEXPORT jint JNICALL
Java_com_v2ray_ang_service_ByeDpiHevNative_start(JNIEnv *env, jclass cls, jstring config, jint fd) {
    (void)cls;
    if (!config || fd < 0) return -1;
    const char *s = (*env)->GetStringUTFChars(env, config, NULL);
    if (!s) return -1;
    char *copy = strdup(s);
    (*env)->ReleaseStringUTFChars(env, config, s);
    if (!copy) return -1;
    pthread_mutex_lock(&lock);
    if (status != IDLE) { pthread_mutex_unlock(&lock); free(copy); return -2; }
    int dupfd = fcntl(fd, F_DUPFD_CLOEXEC, 0);
    if (dupfd < 0) { pthread_mutex_unlock(&lock); free(copy); return -1; }
    path = copy; owned_fd = dupfd; status = STARTING;
    pthread_t thread;
    pthread_attr_t attr;
    int rc = pthread_attr_init(&attr);
    if (!rc) {
        rc = pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
        if (!rc) rc = pthread_create(&thread, &attr, worker, NULL);
        pthread_attr_destroy(&attr);
    }
    if (rc) { close(owned_fd); owned_fd = -1; free(path); path = NULL; status = FAILED; }
    pthread_mutex_unlock(&lock);
    return rc ? -1 : 0;
}
JNIEXPORT jint JNICALL
Java_com_v2ray_ang_service_ByeDpiHevNative_state(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    pthread_mutex_lock(&lock); int result = status; pthread_mutex_unlock(&lock);
    return result;
}
JNIEXPORT void JNICALL
Java_com_v2ray_ang_service_ByeDpiHevNative_stop(JNIEnv *env, jclass cls) {
    (void)env; (void)cls;
    pthread_mutex_lock(&lock);
    if (status == STARTING) { stop_requested = 1; status = STOPPING; }
    else if (status == RUNNING) { status = STOPPING; hev_socks5_tunnel_stop(); }
    pthread_mutex_unlock(&lock);
}
