/* Temporary aggregate diagnostics; no packet contents or addresses retained. */
#ifndef BYEDPI_DIAG_H
#define BYEDPI_DIAG_H

enum byedpi_diag_counter {
    BYEDPI_DIAG_TUN_READ,
    BYEDPI_DIAG_IPV4_TCP_SYN,
    BYEDPI_DIAG_TCP_ACCEPT,
    BYEDPI_DIAG_UDS_CONNECT_OK,
    BYEDPI_DIAG_UDS_CONNECT_FAIL,
    BYEDPI_DIAG_TUN_WRITE_OK,
    BYEDPI_DIAG_TUN_WRITE_FAIL,
    BYEDPI_DIAG_READ_LOOP,
    BYEDPI_DIAG_TIMER_LOOP,
    BYEDPI_DIAG_DNS_ENTER,
    BYEDPI_DIAG_DNS_EXIT,
    BYEDPI_DIAG_SYNC_ENTER,
    BYEDPI_DIAG_SYNC_EXIT,
    BYEDPI_DIAG_SESSION_ENTER,
    BYEDPI_DIAG_SESSION_EXIT,
    BYEDPI_DIAG_COUNT
};
#ifdef __ANDROID__
extern unsigned int byedpi_diag_counters[BYEDPI_DIAG_COUNT];
#define BYEDPI_DIAG_INC(n) ((void)__atomic_fetch_add(&byedpi_diag_counters[(n)], 1, __ATOMIC_RELAXED))
#else
#define BYEDPI_DIAG_INC(n) ((void)0)
#endif
#endif
