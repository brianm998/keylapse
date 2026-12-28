/*
 * TEST ONLY. A stand-in for rawtherapee-cli that CI puts beside an installed package, so the package can render
 * a generated sequence on a runner that has no RawTherapee. It is compiled by .github/workflows/package.yml into
 * a folder outside the package and is never part of a released package or of the Gradle build.
 *
 * It follows the command line and the .pp3 sidecar that Keylapse writes (exposure compensation and white-balance
 * temperature) and writes a generated 16-bit gradient TIFF per input, so the 16-bit and settings checks have
 * real data to measure. It makes no previews: Keylapse then records the preview match as not checked.
 */
#include <math.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

enum { W = 2000, H = 100, CH = 3, RPS = 10 };

static void p16(uint8_t *p, unsigned v) { p[0] = v & 255; p[1] = (v >> 8) & 255; }
static void p32(uint8_t *p, uint32_t v) { p16(p, v & 65535); p16(p + 2, v >> 16); }

static char *slurp(const char *path) {
    FILE *f = fopen(path, "rb");
    if (!f) return NULL;
    size_t cap = 1 << 16, n = 0;
    char *buf = malloc(cap);
    size_t got;
    while ((got = fread(buf + n, 1, cap - n - 1, f)) > 0) {
        n += got;
        if (n + 1 >= cap) buf = realloc(buf, cap *= 2);
    }
    fclose(f);
    buf[n] = 0;
    return buf;
}

static double value_of(const char *text, const char *key, double fallback) {
    size_t len = strlen(key);
    for (const char *p = text; (p = strstr(p, key)); p += len) {
        if (p == text || p[-1] == '\n') return atof(p + len);
    }
    return fallback;
}

static int write_tiff(const char *path, double ev, double kelvin) {
    uint32_t rowBytes = W * CH * 2, dataLen = rowBytes * H, strips = (H + RPS - 1) / RPS;
    uint32_t off = 8 + dataLen, cnt = off + strips * 4, bits = cnt + strips * 4, ifd = bits + CH * 2;
    if (ifd & 1) ifd++;
    uint32_t total = ifd + 2 + 9 * 12 + 4;
    uint8_t *b = calloc(total, 1);
    b[0] = 'I'; b[1] = 'I'; p16(b + 2, 42); p32(b + 4, ifd);
    double gain = pow(2.0, ev), warm = sqrt(kelvin / 5500.0);
    double g[3] = {gain * warm, gain, gain / warm};
    uint8_t *q = b + 8;
    for (int y = 0; y < H; y++)
        for (int x = 0; x < W; x++)
            for (int c = 0; c < CH; c++, q += 2) {
                double v = (6000.0 + x * 8.0 + y) * g[c];
                p16(q, v < 1 ? 1 : v > 65534 ? 65534 : (unsigned)v);
            }
    for (uint32_t i = 0; i < strips; i++) {
        p32(b + off + i * 4, 8 + i * RPS * rowBytes);
        p32(b + cnt + i * 4, RPS * rowBytes);
    }
    for (int c = 0; c < CH; c++) p16(b + bits + c * 2, 16);
    uint8_t *e = b + ifd;
    p16(e, 9); e += 2;
#define ENTRY(tag, type, count, value)                         \
    p16(e, tag); p16(e + 2, type); p32(e + 4, count);          \
    if ((type) == 3 && (count) == 1) p16(e + 8, value); else p32(e + 8, value); \
    e += 12;
    ENTRY(256, 4, 1, W) ENTRY(257, 4, 1, H) ENTRY(258, 3, CH, bits) ENTRY(259, 3, 1, 1) ENTRY(262, 3, 1, 2)
    ENTRY(273, 4, strips, off) ENTRY(277, 3, 1, CH) ENTRY(278, 4, 1, RPS) ENTRY(279, 4, strips, cnt)
    FILE *f = fopen(path, "wb");
    if (!f) return 0;
    int ok = fwrite(b, 1, total, f) == total;
    ok = fclose(f) == 0 && ok;
    free(b);
    return ok;
}

int main(int argc, char **argv) {
    if (argc == 1) {
        puts("RawTherapee, version 5.13, command line.");
        return 0;
    }
    const char *out = NULL;
    int preview = 0, first = argc;
    for (int i = 1; i < argc; i++) {
        if (!strcmp(argv[i], "-f")) preview = 1;
        else if (!strcmp(argv[i], "-o") && i + 1 < argc) out = argv[++i];
        else if (!strcmp(argv[i], "-c")) { first = i + 1; break; }
    }
    if (!out || first >= argc) { fputs("fake rawtherapee-cli: unexpected arguments\n", stderr); return 255; }
    if (preview) return 0;
    for (int i = first; i < argc; i++) {
        char sidecar[4096], target[4096];
        snprintf(sidecar, sizeof sidecar, "%s.pp3", argv[i]);
        char *pp3 = slurp(sidecar);
        if (!pp3) { fprintf(stderr, "missing %s\n", sidecar); return 255; }
        double ev = value_of(pp3, "Compensation=", 0.0);
        double kelvin = strstr(pp3, "Setting=Custom") ? value_of(pp3, "Temperature=", 5500.0) : 5500.0;
        free(pp3);
        const char *name = argv[i], *s;
        while ((s = strpbrk(name, "/\\"))) name = s + 1;
        char stem[1024];
        snprintf(stem, sizeof stem, "%s", name);
        char *dot = strrchr(stem, '.');
        if (dot) *dot = 0;
        snprintf(target, sizeof target, "%s/%s.tif", out, stem);
        if (!write_tiff(target, ev, kelvin)) { fprintf(stderr, "cannot write %s\n", target); return 255; }
    }
    return 0;
}
