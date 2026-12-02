/*
 ============================================================================
 Name        : hev-mapped-dns.c
 Author      : hev <r@hev.cc>
 Copyright   : Copyright (c) 2025 hev
 Description : Mapped DNS
 ============================================================================
 */

#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <unistd.h>

#include <hev-compiler.h>
#include <hev-memory-allocator.h>

#include "hev-logger.h"

#include "hev-mapped-dns.h"
#include "byedpi-diag.h"

static HevMappedDNS *singleton;

typedef struct _DNSHdr DNSHdr;

struct _DNSHdr
{
    uint16_t id;
    uint16_t fl;
    uint16_t qd;
    uint16_t an;
    uint16_t ns;
    uint16_t ar;
};

struct _HevMappedDNSNode
{
    HevRBTreeNode tree;
    HevListNode list;
    char *name;
    int idx;
};

static int registry_open (HevMappedDNS *self, const char *path);
static int registry_append (HevMappedDNS *self, const char *name, int idx);

HevMappedDNS *
hev_mapped_dns_new (int net, int mask, int max, const char *registry_path)
{
    HevMappedDNS *self;
    int res;

    if (max < 1 || max > 65535)
        return NULL;
    self = hev_malloc0 (sizeof (HevMappedDNS) + sizeof (void *) * (size_t)max);
    if (!self)
        return NULL;

    self->registry_fd = -1;
    res = hev_mapped_dns_construct (self, net, mask, max);
    if (res < 0) {
        hev_free (self);
        return NULL;
    }
    if (registry_path && registry_open (self, registry_path) < 0) {
        hev_object_unref (HEV_OBJECT (self));
        return NULL;
    }

    LOG_D ("%p mapped dns new", self);

    return self;
}

HevMappedDNS *
hev_mapped_dns_get (void)
{
    return singleton;
}

void
hev_mapped_dns_put (HevMappedDNS *self)
{
    singleton = self;
}

static HevMappedDNSNode *
hev_mapped_dns_node_alloc (const char *name)
{
    HevMappedDNSNode *node;

    node = hev_malloc0 (sizeof (HevMappedDNSNode));
    if (!node)
        return NULL;

    node->name = strdup (name);
    if (!node->name) {
        hev_free (node);
        return NULL;
    }
    return node;
}

static void
hev_mapped_dns_node_free (HevMappedDNSNode *node)
{
    free (node->name);
    hev_free (node);
}

static int
hev_mapped_dns_find (HevMappedDNS *self, const char *name)
{
    HevRBTreeNode **new = &self->tree.root, *parent = NULL;
    HevMappedDNSNode *node;
    int idx = self->use;

    if (self->registry_failed)
        return -1;
    while (*new) {
        int res;

        node = container_of (*new, HevMappedDNSNode, tree);
        res = strcmp (node->name, name);
        parent = *new;

        if (res < 0) {
            new = &((*new)->left);
        } else if (res > 0) {
            new = &((*new)->right);
        } else {
            hev_list_del (&self->list, &node->list);
            hev_list_add_tail (&self->list, &node->list);
            return node->idx;
        }
    }

    /* Never recycle an address within a tunnel lifetime: a client may retain it. */
    if (self->use >= self->max)
        return -1;
    node = hev_mapped_dns_node_alloc (name);
    if (!node)
        return -1;
    if (self->registry_fd >= 0 && !self->registry_loading &&
        registry_append (self, name, idx) < 0) {
        self->registry_failed = 1;
        hev_mapped_dns_node_free (node);
        return -1;
    }

    hev_rbtree_node_link (&node->tree, parent, new);
    hev_rbtree_insert_color (&self->tree, &node->tree);
    hev_list_add_tail (&self->list, &node->list);

    self->use++;

    self->records[idx] = node;
    node->idx = idx;

    return node->idx;
}

static inline uint16_t
read_u16 (const uint8_t *p)
{
    return ((uint16_t)p[0] << 8) | p[1];
}

static inline void
write_u16 (uint8_t *p, uint16_t v)
{
    p[0] = v >> 8;
    p[1] = v;
}

static inline void
write_u32 (uint8_t *p, uint32_t v)
{
    p[0] = v >> 24;
    p[1] = v >> 16;
    p[2] = v >> 8;
    p[3] = v;
}

/* Fixed endian, bounded format: header then sequential checksummed records.
 * A partial append is deliberately fatal on the next open, never repaired. */
static uint32_t
registry_checksum (const uint8_t *p, size_t len, uint32_t h)
{
    while (len--) h = (h ^ *p++) * 16777619u;
    return h;
}

static uint32_t
registry_u32 (const uint8_t *p)
{
    return ((uint32_t)p[0] << 24) | ((uint32_t)p[1] << 16) |
           ((uint32_t)p[2] << 8) | p[3];
}

static int
registry_io (int fd, void *buf, size_t len, int writing)
{
    uint8_t *p = buf;
    while (len) {
        ssize_t n = writing ? write (fd, p, len) : read (fd, p, len);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return -1;
        p += n; len -= (size_t)n;
    }
    return 0;
}

static int
registry_append (HevMappedDNS *self, const char *name, int idx)
{
    uint8_t buf[12 + 253];
    size_t len = strlen (name);
    uint32_t sum;
    if (!len || len > 253) return -1;
    write_u32 (buf, (uint32_t)idx);
    write_u32 (buf + 4, (uint32_t)len);
    memcpy (buf + 12, name, len);
    sum = registry_checksum (buf, 8, 2166136261u);
    sum = registry_checksum (buf + 12, len, sum);
    write_u32 (buf + 8, sum);
    if (registry_io (self->registry_fd, buf, 12 + len, 1) < 0)
        return -1;
    BYEDPI_DIAG_INC (BYEDPI_DIAG_SYNC_ENTER);
    int sync_result = fdatasync (self->registry_fd);
    BYEDPI_DIAG_INC (BYEDPI_DIAG_SYNC_EXIT);
    if (sync_result < 0)
        return -1;
    return 0;
}

static int
registry_valid_name (const uint8_t *p, size_t n)
{
    size_t label = 0;
    if (!n || n > 253) return 0;
    for (size_t i = 0; i < n; i++) {
        unsigned char c = p[i];
        if (c == '.') {
            if (!label || label > 63) return 0;
            label = 0;
        } else {
            if (c <= 32 || c >= 127 || (c >= 'A' && c <= 'Z')) return 0;
            label++;
        }
    }
    return label && label <= 63;
}

static int
registry_open (HevMappedDNS *self, const char *path)
{
    uint8_t hdr[24], expected[24] = { 'H','E','V','M','D','N','S',1 };
    struct stat st;
    char *dir, *slash;
    int dirfd, fd, created = 0;
    if (!path || path[0] != '/' || !(dir = strdup (path))) return -1;
    slash = strrchr (dir, '/');
    if (!slash || !slash[1]) { free (dir); return -1; }
    if (slash == dir) slash[1] = 0; else *slash = 0;
    dirfd = open (dir, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    free (dir);
    if (dirfd < 0) return -1;
    fd = open (path, O_RDWR | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
    if (fd >= 0) created = 1;
    else if (errno == EEXIST) fd = open (path, O_RDWR | O_NOFOLLOW | O_CLOEXEC);
    if (fd < 0) { close (dirfd); return -1; }
    self->registry_fd = fd;
    if (flock (fd, LOCK_EX | LOCK_NB) < 0 || fstat (fd, &st) < 0 ||
        !S_ISREG (st.st_mode) || st.st_uid != geteuid () ||
        (st.st_mode & 0777) != 0600 || st.st_nlink != 1) {
        close (dirfd); return -1;
    }
    write_u32 (expected + 8, (uint32_t)self->net);
    write_u32 (expected + 12, (uint32_t)self->mask);
    write_u32 (expected + 16, (uint32_t)self->max);
    write_u32 (expected + 20, registry_checksum (expected, 20, 2166136261u));
    if (created) {
        if (registry_io (fd, expected, sizeof expected, 1) < 0 ||
            fdatasync (fd) < 0 || fsync (dirfd) < 0) {
            close (dirfd); return -1;
        }
    } else {
        if (st.st_size < (off_t)sizeof hdr ||
            st.st_size > (off_t)(sizeof hdr + (size_t)self->max * (12 + 253)) ||
            registry_io (fd, hdr, sizeof hdr, 0) < 0 ||
            memcmp (hdr, expected, sizeof hdr)) {
            close (dirfd); return -1;
        }
        self->registry_loading = 1;
        off_t remaining = st.st_size - sizeof hdr;
        while (remaining) {
            uint8_t rec[12], name[254];
            uint32_t len, sum;
            if (remaining < 12 || registry_io (fd, rec, 12, 0) < 0) {
                close (dirfd); return -1;
            }
            remaining -= 12;
            len = registry_u32 (rec + 4);
            if (registry_u32 (rec) != (uint32_t)self->use ||
                self->use >= self->max || !len || len > 253 ||
                remaining < (off_t)len || registry_io (fd, name, len, 0) < 0 ||
                !registry_valid_name (name, len)) {
                close (dirfd); return -1;
            }
            remaining -= len;
            sum = registry_checksum (rec, 8, 2166136261u);
            sum = registry_checksum (name, len, sum);
            if (sum != registry_u32 (rec + 8)) { close (dirfd); return -1; }
            name[len] = 0;
            int idx = self->use;
            if (hev_mapped_dns_find (self, (char *)name) != idx || self->use != idx + 1) {
                close (dirfd); return -1;
            }
        }
        self->registry_loading = 0;
    }
    /* Also sync on reopen: a previous creator may have failed its directory sync. */
    if (fdatasync (fd) < 0 || fsync (dirfd) < 0) {
        close (dirfd); return -1;
    }
    close (dirfd);
    return 0;
}

int
hev_mapped_dns_handle (HevMappedDNS *self, void *req, int qlen, void *res,
                       int slen)
{
    const uint8_t *rb = req;
    uint8_t *sb = res;
    char name[256];
    int off = 12, n = 0, idx, answer = 0;
    uint16_t flags, type, class;

    /* One uncompressed question only. Never inspect untrusted bytes unchecked. */
    if (!self || qlen < 17 || slen < 12 || read_u16 (rb + 4) != 1)
        return -1;
    flags = read_u16 (rb + 2);
    if ((flags & 0xf800) || read_u16 (rb + 6) || read_u16 (rb + 8))
        return -1;
    while (1) {
        unsigned int len;
        if (off >= qlen) return -1;
        len = rb[off++];
        if (!len) break;
        if (len > 63 || off + (int)len > qlen || n + (n != 0) + (int)len > 253)
            return -1;
        if (n) name[n++] = '.';
        for (unsigned int i = 0; i < len; i++) {
            unsigned char c = rb[off++];
            if (c <= 32 || c >= 127 || c == '.') return -1;
            name[n++] = c >= 'A' && c <= 'Z' ? c + ('a' - 'A') : c;
        }
    }
    if (!n || off + 4 > qlen) return -1;
    name[n] = 0;
    type = read_u16 (rb + off);
    class = read_u16 (rb + off + 2);
    off += 4;
    if (off > slen) return -1;
    memcpy (sb, rb, off);
    /* Ignore EDNS/additional data; send a conventional non-authoritative reply. */
    write_u16 (sb + 2, 0x8080 | (flags & 0x0100));
    write_u16 (sb + 6, 0);
    write_u16 (sb + 8, 0);
    write_u16 (sb + 10, 0);
    if (class == 1 && type == 1) {
        if (off + 16 > slen) return -1;
        idx = hev_mapped_dns_find (self, name);
        if (idx < 0) {
            write_u16 (sb + 2, 0x8082 | (flags & 0x0100));
            return off;
        }
        sb[off] = 0xc0; sb[off + 1] = 12;
        write_u16 (sb + off + 2, 1);
        write_u16 (sb + off + 4, 1);
        write_u32 (sb + off + 6, 1);
        write_u16 (sb + off + 10, 4);
        write_u32 (sb + off + 12, (uint32_t)self->net | ((uint32_t)idx + 1));
        off += 16;
        answer = 1;
    }
    /* AAAA, HTTPS/SVCB and other types receive NOERROR/NODATA. */
    write_u16 (sb + 6, answer);
    return off;
}

const char *
hev_mapped_dns_lookup (HevMappedDNS *self, int ip)
{
    HevMappedDNSNode *node;
    uint32_t host;

    if (!self || self->registry_failed || ((uint32_t)ip & (uint32_t)self->mask) != (uint32_t)self->net)
        return NULL;
    host = (uint32_t)ip & ~(uint32_t)self->mask;
    if (host == 0 || host > (uint32_t)self->max)
        return NULL;

    node = self->records[host - 1];
    if (!node)
        return NULL;

    hev_list_del (&self->list, &node->list);
    hev_list_add_tail (&self->list, &node->list);

    return node->name;
}

int
hev_mapped_dns_construct (HevMappedDNS *self, int net, int mask, int max)
{
    int res;

    res = hev_object_construct (&self->base);
    if (res < 0)
        return res;

    LOG_D ("%p mapped dns construct", self);

    HEV_OBJECT (self)->klass = HEV_MAPPED_DNS_TYPE;

    uint32_t host = ~(uint32_t)mask;
    if (max < 1 || host < 2 || (uint32_t)max > host - 1 || (host & (host + 1)) ||
        ((uint32_t)net & host))
        return -1;

    self->max = max;
    self->net = net;
    self->mask = mask;

    return 0;
}

static void
hev_mapped_dns_destruct (HevObject *base)
{
    HevMappedDNS *self = HEV_MAPPED_DNS (base);
    HevListNode *n;

    LOG_D ("%p mapped dns destruct", self);

    n = hev_list_first (&self->list);
    while (n) {
        HevMappedDNSNode *t;

        t = container_of (n, HevMappedDNSNode, list);
        n = hev_list_node_next (n);
        hev_mapped_dns_node_free (t);
    }

    if (self->registry_fd >= 0)
        close (self->registry_fd);
    HEV_OBJECT_TYPE->destruct (base);
    hev_free (base);
}

HevObjectClass *
hev_mapped_dns_class (void)
{
    static HevMappedDNSClass klass;
    HevMappedDNSClass *kptr = &klass;
    HevObjectClass *okptr = HEV_OBJECT_CLASS (kptr);

    if (!okptr->name) {
        memcpy (kptr, HEV_OBJECT_TYPE, sizeof (HevObjectClass));

        okptr->name = "HevMappedDNS";
        okptr->destruct = hev_mapped_dns_destruct;
    }

    return okptr;
}
