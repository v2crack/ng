/* Policy for the isolated ByeDPI transport; addresses are in network order. */
#ifndef BYEDPI_DNS_POLICY_H
#define BYEDPI_DNS_POLICY_H
#include <stdint.h>
static inline int
byedpi_reject_tcp_dns (int uds, int mapped_dns_enabled, int ipv4,
                       uint32_t destination, uint16_t port,
                       uint32_t dns_address, uint16_t dns_port)
{
    return uds && mapped_dns_enabled && ipv4 && destination == dns_address &&
           port == dns_port;
}
/* Destination is in host byte order. Retire the pre-registry pool. */
static inline int
byedpi_reject_legacy_pool (int uds, uint32_t destination)
{
    return uds && (destination & 0xffff0000u) == 0xc6130000u;
}
#endif
