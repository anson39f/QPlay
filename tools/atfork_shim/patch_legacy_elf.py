#!/usr/bin/env python3
"""给预编译的 32 位 ARM .so 打「老加载器兼容」补丁（Android 4.1~5.x）。

做两件事，都只追加、不挪动原有内容：

1. 补 DT_HASH（SysV 哈希表）。Android 6.0 以前的加载器不认 DT_GNU_HASH，
   只带 GNU 哈希的库会被直接拒载（"empty/missing DT_HASH ... built with --hash-style=gnu?"）。
   已有 DT_HASH 但表是坏的也会重做：原版 libusbio.so 的表把空桶/链尾写成了 0xFFFFFFFF
   （应为 0），新系统不用这张表所以没事，4.1 的加载器查不到符号时会沿着它越界、直接段错误。
2. 追加一条 DT_NEEDED（默认 libqatfork.so）。4.x 的加载器只在「库自身 + 它的 DT_NEEDED」
   里解析符号，兼容库必须在依赖表里才帮得上忙；排在最后，libc 有的符号仍然用 libc 的。

实现方式：
  * 新数据（哈希表 + 加了新库名的 .dynstr 副本）追加到文件末尾，页对齐；
  * 把 PT_NOTE 程序头改成一个 PT_LOAD 来映射它（加载器不需要 PT_NOTE；程序头表
    后面紧跟着别的内容，没法再加一项）。这个段必须标成可读写：4.1 的加载器把
    「所有不可写 PT_LOAD」当成一个连续区间，重定位完整段 mprotect 成只读，追加段排在
    数据段后面，标只读会把 .data/.bss 一起写保护（库的初始化函数一写就崩）；
  * 动态段里原有的空闲 DT_NULL 槽位写入 DT_HASH / DT_NEEDED，DT_STRTAB / DT_STRSZ 指向新副本；
  * 同步 .dynstr 的节头——Android 7.0+ 的加载器是按节头读 DT_NEEDED 名字的。

用法：
  python patch_legacy_elf.py libovmsink.so                  # 原地修改
  python patch_legacy_elf.py in.so -o out.so --needed libqatfork.so
  python patch_legacy_elf.py --verify libovmsink.so         # 只校验，不修改
已打过补丁的文件再跑一遍是空操作。只支持 ELF32 小端。
"""
import argparse
import struct
import sys

PT_LOAD, PT_DYNAMIC, PT_NOTE = 1, 2, 4
DT_NULL, DT_NEEDED, DT_HASH, DT_STRTAB, DT_SYMTAB, DT_STRSZ = 0, 1, 4, 5, 6, 10
DT_GNU_HASH = 0x6FFFFEF5
SHT_STRTAB, SHT_DYNSYM = 3, 11
PAGE = 0x1000
PF_R, PF_W = 4, 2


class ElfError(Exception):
    pass


def elf_hash(name: bytes) -> int:
    h = 0
    for c in name:
        h = ((h << 4) + c) & 0xFFFFFFFF
        g = h & 0xF0000000
        h ^= g
        h ^= g >> 24
    return h


class Elf32:
    def __init__(self, data: bytes):
        self.d = bytearray(data)
        d = self.d
        if d[:4] != b"\x7fELF" or d[4] != 1 or d[5] != 1:
            raise ElfError("只支持 ELF32 小端")
        self.phoff, self.shoff = struct.unpack_from("<II", d, 0x1C)
        self.phentsize, self.phnum, self.shentsize, self.shnum, _ = struct.unpack_from("<HHHHH", d, 0x2A)
        if self.phentsize != 32:
            raise ElfError("异常的 e_phentsize")
        self.phdrs = [list(struct.unpack_from("<8I", d, self.phoff + i * 32)) for i in range(self.phnum)]
        dyn = [p for p in self.phdrs if p[0] == PT_DYNAMIC]
        if len(dyn) != 1:
            raise ElfError("没有唯一的 PT_DYNAMIC")
        self.dyn_off, self.dyn_size = dyn[0][1], dyn[0][4]
        self.dyn = [list(struct.unpack_from("<II", d, self.dyn_off + i * 8)) for i in range(self.dyn_size // 8)]

    # ---- 基础访问 ----
    def v2o(self, vaddr: int) -> int:
        for t, off, va, _pa, fsz, _msz, _fl, _al in self.phdrs:
            if t == PT_LOAD and va <= vaddr < va + fsz:
                return off + (vaddr - va)
        raise ElfError("地址 %#x 不在任何 PT_LOAD 的文件范围内" % vaddr)

    def used_dyn(self):
        out = []
        for tag, val in self.dyn:
            if tag == DT_NULL:
                break
            out.append((tag, val))
        return out

    def dt(self, tag):
        for t, v in self.used_dyn():
            if t == tag:
                return v
        return None

    def cstr(self, off: int) -> bytes:
        return bytes(self.d[off:self.d.index(b"\0", off)])

    def needed(self):
        st = self.v2o(self.dt(DT_STRTAB))
        return [self.cstr(st + v).decode() for t, v in self.used_dyn() if t == DT_NEEDED]

    def nsyms(self) -> int:
        """动态符号个数：优先取 .dynsym 节头，并用哈希表交叉核对。"""
        from_sh = None
        if self.shoff and self.shnum:
            for i in range(self.shnum):
                sh = struct.unpack_from("<10I", self.d, self.shoff + i * self.shentsize)
                if sh[1] == SHT_DYNSYM:
                    from_sh = sh[5] // 16
        from_hash = None
        if self.dt(DT_HASH) is not None:
            from_hash = struct.unpack_from("<II", self.d, self.v2o(self.dt(DT_HASH)))[1]
        elif self.dt(DT_GNU_HASH) is not None:
            o = self.v2o(self.dt(DT_GNU_HASH))
            nb, symoff, bloom, _shift = struct.unpack_from("<4I", self.d, o)
            buckets = struct.unpack_from("<%dI" % nb, self.d, o + 16 + bloom * 4)
            last = max(buckets) if buckets else 0
            if last < symoff:
                from_hash = symoff
            else:
                chain = o + 16 + bloom * 4 + nb * 4
                while not struct.unpack_from("<I", self.d, chain + (last - symoff) * 4)[0] & 1:
                    last += 1
                from_hash = last + 1
        if from_sh is not None and from_hash is not None and from_sh != from_hash:
            raise ElfError("符号个数对不上：节头 %d / 哈希表 %d" % (from_sh, from_hash))
        n = from_sh if from_sh is not None else from_hash
        if not n:
            raise ElfError("无法确定动态符号个数")
        return n

    def symbols(self):
        """[(name, st_shndx)]，下标即符号下标。"""
        sym = self.v2o(self.dt(DT_SYMTAB))
        st = self.v2o(self.dt(DT_STRTAB))
        out = []
        for i in range(self.nsyms()):
            st_name, _v, _s, _info, _other, shndx = struct.unpack_from("<IIIBBH", self.d, sym + i * 16)
            out.append((self.cstr(st + st_name), shndx))
        return out

    def sysv_lookup(self, name: bytes):
        """按老加载器的方式查符号，返回符号下标或 None。"""
        o = self.v2o(self.dt(DT_HASH))
        nbucket, nchain = struct.unpack_from("<II", self.d, o)
        syms = self.symbols()
        n = struct.unpack_from("<I", self.d, o + 8 + (elf_hash(name) % nbucket) * 4)[0]
        steps = 0
        while n != 0:
            if n >= nchain or steps > nchain:
                raise ElfError("哈希链损坏")
            if syms[n][0] == name:
                return n
            n = struct.unpack_from("<I", self.d, o + 8 + (nbucket + n) * 4)[0]
            steps += 1
        return None


def hash_problem(e):
    """现有 DT_HASH 的毛病（字符串），没毛病返回 None。"""
    o = e.v2o(e.dt(DT_HASH))
    nbucket, nchain = struct.unpack_from("<II", e.d, o)
    if nbucket == 0:
        return "nbucket 为 0"
    entries = struct.unpack_from("<%dI" % (nbucket + nchain), e.d, o + 8)
    bad = sum(1 for x in entries if x >= nchain)
    if bad:
        return "%d 个桶/链项越界（如 %#x）" % (bad, next(x for x in entries if x >= nchain))
    return None


def build_sysv_hash(names) -> bytes:
    nsyms = len(names)
    nbucket = max(1, nsyms // 2) | 1
    bucket = [0] * nbucket
    chain = [0] * nsyms
    for i in range(1, nsyms):
        h = elf_hash(names[i]) % nbucket
        chain[i] = bucket[h]
        bucket[h] = i
    return struct.pack("<II%dI%dI" % (nbucket, nsyms), nbucket, nsyms, *bucket, *chain)


def patch(data: bytes, needed: str):
    """返回 (新内容, 做了什么的说明列表)。无事可做时返回 (None, [...])。"""
    e = Elf32(data)
    old_hash = e.dt(DT_HASH)
    bad_hash = hash_problem(e) if old_hash is not None else None
    add_hash = old_hash is None or bad_hash is not None
    add_needed = needed not in e.needed()
    if not add_hash and not add_needed:
        return None, ["已有可用的 DT_HASH 且已依赖 %s，无需修改" % needed]

    used = len(e.used_dyn())
    spare = len(e.dyn) - used - 1  # 留一个 DT_NULL 结尾
    want = int(old_hash is None) + int(add_needed)
    if spare < want:
        raise ElfError("动态段空闲槽位不够：要 %d 个，只有 %d 个" % (want, spare))
    note = [i for i, p in enumerate(e.phdrs) if p[0] == PT_NOTE]
    if not note:
        raise ElfError("没有可改用的 PT_NOTE 程序头")
    loads = [p for p in e.phdrs if p[0] == PT_LOAD]
    if note[0] < max(i for i, p in enumerate(e.phdrs) if p[0] == PT_LOAD):
        raise ElfError("PT_NOTE 排在 PT_LOAD 之前，改用后 PT_LOAD 不再按地址升序")

    old_strtab_va, old_strsz = e.dt(DT_STRTAB), e.dt(DT_STRSZ)
    old_strtab_off = e.v2o(old_strtab_va)

    blob = bytearray()
    hash_rel = None
    if add_hash:
        hash_rel = 0
        blob += build_sysv_hash([n for n, _ in e.symbols()])
    str_rel = len(blob)
    blob += e.d[old_strtab_off:old_strtab_off + old_strsz]
    needed_stroff = None
    if add_needed:
        needed_stroff = old_strsz
        blob += needed.encode() + b"\0"
    new_strsz = len(blob) - str_rel
    blob += b"\0" * (-len(blob) % 4)

    d = e.d
    d += b"\0" * (-len(d) % PAGE)
    seg_off = len(d)
    seg_va = (max(p[2] + p[5] for p in loads) + PAGE - 1) & ~(PAGE - 1)
    d += blob
    # 4.1 的加载器会读文件最后 8 字节找 "PRE " 预链接标记；补一段 0 结尾，保证碰不上。
    d += b"\0" * 8

    # PT_NOTE -> PT_LOAD(RW)，为什么不能只读见文件头
    struct.pack_into("<8I", d, e.phoff + note[0] * 32,
                     PT_LOAD, seg_off, seg_va, seg_va, len(blob), len(blob), PF_R | PF_W, PAGE)

    # 动态段
    slot = used
    done = []
    for i, (tag, _val) in enumerate(e.dyn[:used]):
        if tag == DT_STRTAB:
            struct.pack_into("<II", d, e.dyn_off + i * 8, DT_STRTAB, seg_va + str_rel)
        elif tag == DT_STRSZ:
            struct.pack_into("<II", d, e.dyn_off + i * 8, DT_STRSZ, new_strsz)
        elif tag == DT_HASH and add_hash:
            struct.pack_into("<II", d, e.dyn_off + i * 8, DT_HASH, seg_va + hash_rel)
            done.append("重做 DT_HASH（原表损坏：%s）" % bad_hash)
    if old_hash is None:
        struct.pack_into("<II", d, e.dyn_off + slot * 8, DT_HASH, seg_va + hash_rel)
        slot += 1
        done.append("补 DT_HASH（%d 个符号）" % len(e.symbols()))
    if add_needed:
        struct.pack_into("<II", d, e.dyn_off + slot * 8, DT_NEEDED, needed_stroff)
        slot += 1
        done.append("追加 DT_NEEDED %s" % needed)

    # .dynstr 节头同步
    fixed = False
    for i in range(e.shnum if e.shoff else 0):
        o = e.shoff + i * e.shentsize
        sh = list(struct.unpack_from("<10I", d, o))
        if sh[1] == SHT_STRTAB and sh[3] == old_strtab_va:
            sh[3], sh[4], sh[5] = seg_va + str_rel, seg_off + str_rel, new_strsz
            struct.pack_into("<10I", d, o, *sh)
            fixed = True
    if e.shoff and not fixed:
        raise ElfError("没找到 .dynstr 节头，Android 7.0+ 会读不到新依赖名")
    done.append("新增段：文件偏移 %#x，地址 %#x，%d 字节" % (seg_off, seg_va, len(blob)))
    return bytes(d), done


def verify(data: bytes, needed: str):
    """自检：每个有名字的动态符号都能经 SysV 哈希查到，依赖名可读。失败抛 ElfError。"""
    e = Elf32(data)
    if e.dt(DT_HASH) is None:
        raise ElfError("没有 DT_HASH")
    if needed not in e.needed():
        raise ElfError("DT_NEEDED 里没有 %s（现有：%s）" % (needed, e.needed()))
    bad = hash_problem(e)
    if bad:
        raise ElfError("DT_HASH 损坏：" + bad)
    w = [p[2] for p in e.phdrs if p[0] == PT_LOAD and p[6] & PF_W]
    if w and any(p[0] == PT_LOAD and not p[6] & PF_W and p[2] > min(w) for p in e.phdrs):
        raise ElfError("可写段后面还有不可写的 PT_LOAD：4.1 的加载器会把中间的数据段一起写保护")
    syms = e.symbols()
    for i, (name, _shndx) in enumerate(syms):
        if i == 0 or not name:
            continue
        hit = e.sysv_lookup(name)
        if hit is None or syms[hit][0] != name:
            raise ElfError("符号 %r 经 SysV 哈希查不到" % name)
    loads = sorted((p[2], p[2] + p[5]) for p in e.phdrs if p[0] == PT_LOAD)
    for (_a0, a1), (b0, _b1) in zip(loads, loads[1:]):
        if b0 < a1:
            raise ElfError("PT_LOAD 地址重叠")
    for p in e.phdrs:
        if p[0] == PT_LOAD and (p[1] - p[2]) % PAGE:
            raise ElfError("PT_LOAD 的文件偏移与地址不同余")
    return len(syms), e.needed()


def main() -> int:
    ap = argparse.ArgumentParser(description="给 32 位 ARM .so 补 DT_HASH 并追加 DT_NEEDED")
    ap.add_argument("input")
    ap.add_argument("-o", "--output", help="默认原地修改")
    ap.add_argument("--needed", default="libqatfork.so")
    ap.add_argument("--verify", action="store_true", help="只校验，不修改")
    a = ap.parse_args()
    try:
        data = open(a.input, "rb").read()
        if a.verify:
            n, deps = verify(data, a.needed)
            print("OK %s：%d 个符号全部可经 SysV 哈希查到，依赖 %s" % (a.input, n, deps))
            return 0
        out, notes = patch(data, a.needed)
        for line in notes:
            print("%s: %s" % (a.input, line))
        if out is None:
            return 0
        verify(out, a.needed)
        with open(a.output or a.input, "wb") as f:
            f.write(out)
        print("%s: 已写入 %s（%d -> %d 字节）" % (a.input, a.output or a.input, len(data), len(out)))
        return 0
    except (ElfError, OSError) as ex:
        print("失败 %s: %s" % (a.input, ex), file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
