
// ---- the console's built-in certificates: a game's own TLS library (MH Rise's gRPC for NPLN) asks for them as its trust roots.
// With OpenPak (PN_NEXTENDO_CA) they are OpenPak's CA; otherwise the call fails as before. Entries, an ID -1 terminator, then the DER.
#include <mbedtls/x509_crt.h>
#include <stdio.h>
typedef struct { int32_t id, status; uint64_t size; const uint8_t *data; } pn_bi_info;
static int pn_bi_load(mbedtls_x509_crt *c, uint32_t *count, uint32_t *need) {
    const char *file = getenv("PN_NEXTENDO_CA");
    mbedtls_x509_crt_init(c);
    *count = 0; *need = sizeof(pn_bi_info);
    if (!file || !*file || mbedtls_x509_crt_parse_file(c, file)) return -1;
    for (const mbedtls_x509_crt *p = c; p && p->raw.len; p = p->next) {
        (*count)++;
        *need += sizeof(pn_bi_info) + (uint32_t)((p->raw.len + 3) & ~(size_t)3);
    }
    return *count ? 0 : -1;
}
static uint32_t pn_bi_size(uint32_t *size) {
    mbedtls_x509_crt c; uint32_t count, need;
    int bad = pn_bi_load(&c, &count, &need);
    mbedtls_x509_crt_free(&c);
    if (size) *size = bad ? 0 : need;
    return bad || !size ? 0x2A2u : 0;
}
static uint32_t pn_bi_get(void **out, uint8_t *buf, uint32_t size) {
    mbedtls_x509_crt c; uint32_t count, need;
    if (out) *out = NULL;
    if (pn_bi_load(&c, &count, &need) || !out || !buf || size < need) { mbedtls_x509_crt_free(&c); return 0x2A2u; }
    uint8_t *der = buf + (count + 1) * sizeof(pn_bi_info);
    uint32_t i = 0;
    for (const mbedtls_x509_crt *p = &c; p && p->raw.len; p = p->next, i++) {
        pn_bi_info e = { (int32_t)(1 + i), 1 /* EnabledTrusted */, p->raw.len, der };
        memcpy(der, p->raw.p, p->raw.len);
        memcpy(buf + i * sizeof e, &e, sizeof e);
        der += (p->raw.len + 3) & ~(size_t)3;
    }
    pn_bi_info end = { -1, -1, 0, NULL };
    memcpy(buf + i * sizeof end, &end, sizeof end);
    *out = buf;
    mbedtls_x509_crt_free(&c);
    fprintf(stderr, "[dm] online: ssl: %u built-in certificate(s) handed to the game (OpenPak's)\n", count);
    return 0;
}
PN_FORCE("_ZN2nn3ssl14BuiltInManager28GetBuiltInCertificateBufSizeEPjPNS0_15CaCertificateIdEj", "online: the built-in certificates' size", uint32_t, pn_bi_size_cpp, uint32_t *size, void *ids, uint32_t n) { (void)ids; (void)n; return pn_bi_size(size); }
PN_FORCE("nnsslGetBuiltInCertificateBufSize", "online: the built-in certificates' size", uint32_t, pn_bi_size_c, uint32_t *size, void *ids, uint32_t n) { (void)ids; (void)n; return pn_bi_size(size); }
PN_FORCE("_ZN2nn3ssl14BuiltInManager22GetBuiltInCertificatesEPPNS1_22BuiltInCertificateInfoEPhjPNS0_15CaCertificateIdEj", "online: the built-in certificates", uint32_t, pn_bi_get_cpp, void **out, uint8_t *buf, uint32_t size, void *ids, uint32_t n) { (void)ids; (void)n; return pn_bi_get(out, buf, size); }
PN_FORCE("_ZN2nn3ssl14BuiltInManager22GetBuiltInCertificatesEPPNS0_26BuiltInCertificateInfoBaseEPhjPNS0_15CaCertificateIdEj", "online: the built-in certificates", uint32_t, pn_bi_get_base, void **out, uint8_t *buf, uint32_t size, void *ids, uint32_t n) { (void)ids; (void)n; return pn_bi_get(out, buf, size); }
PN_FORCE("nnsslGetBuiltInCertificates", "online: the built-in certificates", uint32_t, pn_bi_get_c, void **out, uint8_t *buf, uint32_t size, void *ids, uint32_t n) { (void)ids; (void)n; return pn_bi_get(out, buf, size); }
