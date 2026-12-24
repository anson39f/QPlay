/*
 * qlegacy_compat.c —— Android 4.1~4.4（API 16~19）缺失的 bionic 符号补齐，只编进
 * armeabi-v7a 的 libqatfork.so。
 *
 * 背景：ICCOA SDK 的 libovmsink.so（静态链了 libc++，按 API 27 编译）在 API 16 的 libc 上
 * 除 __register_atfork 外还缺 20 个符号（FORTIFY 的 _chk、locale、宽字符、posix_memalign、
 * rand）；libusbio.so 缺 posix_memalign。4.x 的加载器只在「库自身 + 它的 DT_NEEDED」里找
 * 符号，所以光 System.loadLibrary 这个 shim 不够，还要 tools/atfork_shim/patch_legacy_elf.py
 * 把 libqatfork.so 写进这两个库的 DT_NEEDED（排在 libc 之后）。
 *
 * 解析顺序保证了「谁有用谁的」：API 21+ 上 libc 排在前面，这里的实现不会被选中；
 * 只有 libc 里确实没有的符号才落到这里。
 *
 * 故意不 include 任何 libc 头：API 16 的头文件对这些名字要么不声明、要么给了 static inline
 * （rand），自己声明最干净。本文件只依赖 API 16 libc 里确有的函数。
 */
#if defined(__arm__)

typedef unsigned int q_size_t;
typedef __WCHAR_TYPE__ q_wchar_t;
typedef __builtin_va_list q_va_list;

extern q_size_t strlen(const char *);
extern int vsnprintf(char *, q_size_t, const char *, q_va_list);
extern int vsprintf(char *, const char *, q_va_list);
extern void *memalign(q_size_t, q_size_t);
extern double strtod(const char *, char **);
extern long long strtoll(const char *, char **, int);
extern unsigned long long strtoull(const char *, char **, int);
extern long lrand48(void);

#define Q_EXPORT __attribute__((visibility("default")))
#define Q_EINVAL 22
#define Q_ENOMEM 12

/* ---------- FORTIFY（API 17 / 21 起） ---------- */

Q_EXPORT q_size_t __strlen_chk(const char *s, q_size_t s_len) {
    (void)s_len;
    return strlen(s);
}

Q_EXPORT int __vsnprintf_chk(char *dst, q_size_t supplied_size, int flags,
                             q_size_t dst_len_from_compiler, const char *fmt, q_va_list va) {
    (void)flags;
    (void)dst_len_from_compiler;
    return vsnprintf(dst, supplied_size, fmt, va);
}

Q_EXPORT int __vsprintf_chk(char *dst, int flags, q_size_t dst_len_from_compiler,
                            const char *fmt, q_va_list va) {
    (void)flags;
    (void)dst_len_from_compiler;
    return vsprintf(dst, fmt, va);
}

/* bionic 的 fd_set 是 unsigned long fds_bits[1024/32]。 */
Q_EXPORT void __FD_SET_chk(int fd, void *set, q_size_t set_size) {
    (void)set_size;
    if (fd < 0 || fd >= 1024) return;
    ((unsigned long *)set)[fd / 32] |= 1UL << (fd % 32);
}

Q_EXPORT int __FD_ISSET_chk(int fd, const void *set, q_size_t set_size) {
    (void)set_size;
    if (fd < 0 || fd >= 1024) return 0;
    return (((const unsigned long *)set)[fd / 32] & (1UL << (fd % 32))) != 0;
}

/* ---------- stdlib ---------- */

Q_EXPORT int posix_memalign(void **memptr, q_size_t alignment, q_size_t size) {
    if (alignment < sizeof(void *) || (alignment & (alignment - 1)) != 0) return Q_EINVAL;
    void *p = memalign(alignment, size);
    if (p == 0) return Q_ENOMEM;
    *memptr = p;
    return 0;
}

/* API 21 以前 rand 是头文件里的 inline，实现就是 lrand48。 */
Q_EXPORT int rand(void) {
    return (int)lrand48();
}

/* ---------- locale（API 21 起）：只有 "C" 一种，给 libc++ 一个稳定的非空句柄 ---------- */

static int q_c_locale_storage;
#define Q_C_LOCALE ((void *)&q_c_locale_storage)

Q_EXPORT void *newlocale(int category_mask, const char *locale, void *base) {
    (void)category_mask;
    (void)locale;
    (void)base;
    return Q_C_LOCALE;
}

Q_EXPORT void *uselocale(void *new_locale) {
    (void)new_locale;
    return Q_C_LOCALE;
}

Q_EXPORT void freelocale(void *l) {
    (void)l;
}

struct q_lconv {
    char *decimal_point, *thousands_sep, *grouping, *int_curr_symbol, *currency_symbol;
    char *mon_decimal_point, *mon_thousands_sep, *mon_grouping, *positive_sign, *negative_sign;
    char int_frac_digits, frac_digits, p_cs_precedes, p_sep_by_space, n_cs_precedes;
    char n_sep_by_space, p_sign_posn, n_sign_posn, int_p_cs_precedes, int_p_sep_by_space;
    char int_n_cs_precedes, int_n_sep_by_space, int_p_sign_posn, int_n_sign_posn;
};

Q_EXPORT struct q_lconv *localeconv(void) {
    static char dot[] = ".";
    static char empty[] = "";
    static struct q_lconv c = {
        dot, empty, empty, empty, empty, empty, empty, empty, empty, empty,
        127, 127, 127, 127, 127, 127, 127, 127, 127, 127, 127, 127, 127, 127,
    };
    return &c;
}

Q_EXPORT long double strtold_l(const char *s, char **end, void *l) {
    (void)l;
    return (long double)strtod(s, end); /* 32 位 ARM 上 long double 就是 double */
}

Q_EXPORT long long strtoll_l(const char *s, char **end, int base, void *l) {
    (void)l;
    return strtoll(s, end, base);
}

Q_EXPORT unsigned long long strtoull_l(const char *s, char **end, int base, void *l) {
    (void)l;
    return strtoull(s, end, base);
}

/* ---------- 宽字符（API 21 起）：按 UTF-8 编解码，不依赖 4.x 那套残缺的 wchar 实现 ---------- */

static int q_utf8_decode(const unsigned char *s, q_size_t n, q_wchar_t *out) {
    if (n == 0) return -2;
    unsigned c = s[0];
    if (c < 0x80) { *out = (q_wchar_t)c; return 1; }
    int len;
    unsigned v, min;
    if ((c & 0xE0) == 0xC0) { len = 2; v = c & 0x1F; min = 0x80; }
    else if ((c & 0xF0) == 0xE0) { len = 3; v = c & 0x0F; min = 0x800; }
    else if ((c & 0xF8) == 0xF0) { len = 4; v = c & 0x07; min = 0x10000; }
    else return -1;
    if (n < (q_size_t)len) return -2;
    for (int i = 1; i < len; i++) {
        if ((s[i] & 0xC0) != 0x80) return -1;
        v = (v << 6) | (s[i] & 0x3F);
    }
    if (v < min || v > 0x10FFFF || (v >= 0xD800 && v <= 0xDFFF)) return -1;
    *out = (q_wchar_t)v;
    return len;
}

static int q_utf8_encode(unsigned v, char *out) {
    if (v < 0x80) { out[0] = (char)v; return 1; }
    if (v < 0x800) { out[0] = (char)(0xC0 | (v >> 6)); out[1] = (char)(0x80 | (v & 0x3F)); return 2; }
    if (v < 0x10000) {
        if (v >= 0xD800 && v <= 0xDFFF) return -1;
        out[0] = (char)(0xE0 | (v >> 12)); out[1] = (char)(0x80 | ((v >> 6) & 0x3F));
        out[2] = (char)(0x80 | (v & 0x3F)); return 3;
    }
    if (v > 0x10FFFF) return -1;
    out[0] = (char)(0xF0 | (v >> 18)); out[1] = (char)(0x80 | ((v >> 12) & 0x3F));
    out[2] = (char)(0x80 | ((v >> 6) & 0x3F)); out[3] = (char)(0x80 | (v & 0x3F));
    return 4;
}

Q_EXPORT int mbtowc(q_wchar_t *pwc, const char *s, q_size_t n) {
    if (s == 0) return 0; /* 无状态编码 */
    q_wchar_t wc;
    int r = q_utf8_decode((const unsigned char *)s, n, &wc);
    if (r < 0) return -1;
    if (pwc) *pwc = wc;
    return wc == 0 ? 0 : r;
}

Q_EXPORT q_size_t mbsnrtowcs(q_wchar_t *dst, const char **src, q_size_t nmc, q_size_t len, void *ps) {
    (void)ps;
    const unsigned char *s = (const unsigned char *)*src;
    q_size_t count = 0;
    while (dst == 0 || count < len) {
        q_wchar_t wc;
        int r = q_utf8_decode(s, nmc, &wc);
        if (r == -2) break;                 /* 输入用完（或截在半个字符上） */
        if (r < 0) { if (dst) *src = (const char *)s; return (q_size_t)-1; }
        if (dst) dst[count] = wc;
        if (wc == 0) { if (dst) *src = 0; return count; }
        s += r;
        nmc -= (q_size_t)r;
        count++;
    }
    if (dst) *src = (const char *)s;
    return count;
}

Q_EXPORT q_size_t wcsnrtombs(char *dst, const q_wchar_t **src, q_size_t nwc, q_size_t len, void *ps) {
    (void)ps;
    const q_wchar_t *s = *src;
    q_size_t count = 0;
    while (nwc > 0) {
        char buf[4];
        int r = q_utf8_encode((unsigned)*s, buf);
        if (r < 0) { if (dst) *src = s; return (q_size_t)-1; }
        if (dst) {
            if (count + (q_size_t)r > len) break;
            for (int i = 0; i < r; i++) dst[count + i] = buf[i];
        }
        if (*s == 0) { if (dst) *src = 0; return count; }
        count += (q_size_t)r;
        s++;
        nwc--;
    }
    if (dst) *src = s;
    return count;
}

/* 数字只会是 ASCII：把宽串里的 ASCII 前缀抄进窄缓冲，交给窄字符版本解析，再换算 end。 */
#define Q_NUMBUF 128
static q_size_t q_narrow(const q_wchar_t *s, char *buf) {
    q_size_t i = 0;
    while (i < Q_NUMBUF - 1 && s[i] != 0 && (unsigned)s[i] < 0x80) { buf[i] = (char)s[i]; i++; }
    buf[i] = 0;
    return i;
}

Q_EXPORT float wcstof(const q_wchar_t *s, q_wchar_t **end) {
    char buf[Q_NUMBUF], *e;
    q_narrow(s, buf);
    double v = strtod(buf, &e);
    if (end) *end = (q_wchar_t *)s + (e - buf);
    return (float)v;
}

Q_EXPORT long long wcstoll(const q_wchar_t *s, q_wchar_t **end, int base) {
    char buf[Q_NUMBUF], *e;
    q_narrow(s, buf);
    long long v = strtoll(buf, &e, base);
    if (end) *end = (q_wchar_t *)s + (e - buf);
    return v;
}

Q_EXPORT unsigned long long wcstoull(const q_wchar_t *s, q_wchar_t **end, int base) {
    char buf[Q_NUMBUF], *e;
    q_narrow(s, buf);
    unsigned long long v = strtoull(buf, &e, base);
    if (end) *end = (q_wchar_t *)s + (e - buf);
    return v;
}

#endif /* __arm__ */
