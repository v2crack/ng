/* Host regression test for the isolated synthetic DNS implementation. */
#include <assert.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <sys/wait.h>
#include "hev-mapped-dns.h"
#include "hev-logger.h"
#include "byedpi-dns-policy.h"
void *hev_malloc0(size_t n) { return calloc(1, n); }
void hev_free(void *p) { free(p); }
void hev_logger_log(HevLoggerLevel l, const char *f, ...) { (void)l; (void)f; }
static int query(HevMappedDNS *d, const char *name, int type, unsigned char *out) {
    unsigned char q[512] = { 0x12,0x34,0x01,0,0,1 }; int n = 12;
    while (*name) { const char *p = strchr(name, '.'); size_t len = p ? (size_t)(p-name) : strlen(name); q[n++] = len; memcpy(q+n,name,len); n += len; if (!p) break; name = p+1; }
    q[n++]=0; q[n++]=type>>8; q[n++]=type; q[n++]=0; q[n++]=1;
    return hev_mapped_dns_handle(d,q,n,out,512);
}
int main(void) {
    unsigned char r[512], bad[20]={0}; int n;
    HevMappedDNS *d=hev_mapped_dns_new(0xc6130000,0xffff0000,2,NULL); assert(d);
    n=query(d,"example.org",1,r); assert(n>16 && r[7]==1 && r[n-4]==198 && r[n-3]==19 && r[n-2]==0 && r[n-1]==1);
    assert(!hev_mapped_dns_lookup(d,0xc6130000));
    assert(!strcmp(hev_mapped_dns_lookup(d,0xc6130001),"example.org"));
    n=query(d,"EXAMPLE.ORG",1,r); assert(n>0 && r[n-1]==1);
    assert(!hev_mapped_dns_lookup(d,0x01010000));
    n=query(d,"example.org",28,r); assert(n>0 && r[7]==0 && (r[3]&15)==0);
    n=query(d,"example.org",65,r); assert(n>0 && r[7]==0 && (r[3]&15)==0);
    n=query(d,"second.org",1,r); assert(n>0 && r[n-1]==2);
    n=query(d,"third.org",1,r); assert(n>0 && (r[3]&15)==2 && r[7]==0);
    assert(!strcmp(hev_mapped_dns_lookup(d,0xc6130001),"example.org"));
    assert(!hev_mapped_dns_lookup(d,0xc613ffff));
    assert(!hev_mapped_dns_new(0xc6130000,0xfffffffc,3,NULL));
    assert(!hev_mapped_dns_new(0xc6130000,0xfffffffe,1,NULL));
    HevMappedDNS *small=hev_mapped_dns_new(0xc6130000,0xfffffffc,2,NULL); assert(small);
    n=query(small,"first.test",1,r); assert(n>0 && r[n-1]==1);
    n=query(small,"last.test",1,r); assert(n>0 && r[n-1]==2);
    assert(!hev_mapped_dns_lookup(small,0xc6130003));
    assert(!strcmp(hev_mapped_dns_lookup(small,0xc6130002),"last.test"));
    n=query(small,"overflow.test",1,r); assert(n>0 && (r[3]&15)==2);
    n=query(small,"FIRST.TEST",1,r); assert(n>0 && r[n-1]==1);
    assert(hev_mapped_dns_handle(d,bad,1,r,sizeof(r))<0);
    bad[5]=1; bad[12]=0xc0; bad[13]=12; assert(hev_mapped_dns_handle(d,bad,sizeof(bad),r,sizeof(r))<0);
    bad[5]=2; assert(hev_mapped_dns_handle(d,bad,sizeof(bad),r,sizeof(r))<0);
    assert(byedpi_reject_legacy_pool(1,0xc6130001));
    assert(byedpi_reject_legacy_pool(1,0xc613ffff));
    assert(!byedpi_reject_legacy_pool(0,0xc6130001));
    assert(!byedpi_reject_legacy_pool(1,0xc6120001));
    assert(byedpi_reject_tcp_dns(1,1,1,0x12345678,53,0x12345678,53));
    assert(!byedpi_reject_tcp_dns(1,1,1,0x12345678,443,0x12345678,53));
    assert(!byedpi_reject_tcp_dns(1,1,1,0x12345679,53,0x12345678,53));
    assert(!byedpi_reject_tcp_dns(0,1,1,0x12345678,53,0x12345678,53));
    assert(!byedpi_reject_tcp_dns(1,0,1,0x12345678,53,0x12345678,53));
    assert(!byedpi_reject_tcp_dns(1,1,0,0,53,0,53));
    hev_object_unref(HEV_OBJECT(small));
    hev_object_unref(HEV_OBJECT(d));
    char dir[] = "/tmp/hev-mapdns-XXXXXX", path[256];
    assert(mkdtemp(dir)); snprintf(path,sizeof path,"%s/registry",dir);
    d=hev_mapped_dns_new(0xc6120000,0xffff0000,3,path); assert(d);
    n=query(d,"first.test",1,r); assert(n>0 && r[7]==1 && r[n-1]==1);
    assert(!hev_mapped_dns_new(0xc6120000,0xffff0000,3,path));
    pid_t pid=fork(); assert(pid>=0);
    if (!pid) _exit(hev_mapped_dns_new(0xc6120000,0xffff0000,3,path) ? 1 : 0);
    int status; assert(waitpid(pid,&status,0)==pid && WIFEXITED(status) && !WEXITSTATUS(status));
    hev_object_unref(HEV_OBJECT(d));
    d=hev_mapped_dns_new(0xc6120000,0xffff0000,3,path); assert(d);
    n=query(d,"second.test",1,r); assert(n>0 && r[7]==1 && r[n-1]==2);
    assert(!strcmp(hev_mapped_dns_lookup(d,0xc6120001),"first.test"));
    /* A storage failure must poison the live instance, including reverse lookup. */
    assert(close(d->registry_fd)==0);
    n=query(d,"third.test",1,r); assert(n>0 && (r[3]&15)==2 && !r[7]);
    assert(!hev_mapped_dns_lookup(d,0xc6120001));
    d->registry_fd=-1;
    hev_object_unref(HEV_OBJECT(d));
    assert(!hev_mapped_dns_new(0xc6120000,0xffff0000,2,path));
    int fd=open(path,O_WRONLY|O_APPEND); assert(fd>=0 && write(fd,"x",1)==1); close(fd);
    assert(!hev_mapped_dns_new(0xc6120000,0xffff0000,3,path));
    assert(unlink(path)==0 && rmdir(dir)==0);
    puts("PASS mapped DNS and TCP DNS rejection policy");
    return 0;
}
