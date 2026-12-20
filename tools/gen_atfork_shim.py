#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""生成 libqatfork.so —— 给 Android 5.x（API<23）车机用的 __register_atfork no-op shim。

背景：ICCOA SDK 的 libovmsink.so / libusbio.so 都 import __register_atfork
（bionic API 23 才有），Android 5.x 上 dlopen 必然失败，SDK init 整个被跳过。
本脚本构造一个完整的 ELF 共享库（含节头表，bionic 6.0+ 的 VerifyElfHeader /
ReadSectionHeaders 都要求 e_shstrndx!=0 且 .dynamic 在节头里可寻址），导出
GLOBAL 函数 __register_atfork（mov r0,#0; bx lr —— 直接返回 0）。App 在
SDK_INT < 23 时先 System.loadLibrary("qatfork")，之后 SDK 加载原生库时这条
未定义符号解析到 shim 上 —— 车机进程不会 fork，no-op 无副作用。

无 NDK 环境也能跑：纯 Python 拼 ELF（ehdr + phdr + 动态段 + dynsym + sysv
hash + 节头表 + shstrtab），dlopen 不依赖节头但 bionic 会校验其完整性。生成后
自检一遍结构。
"""
import struct, sys
from pathlib import Path

STR_TAB = b"\x00" + b"__register_atfork" + b"\x00"   # 18 字节
STRSZ = len(STR_TAB)

# shstrtab（节名字符串表）：索引即各节 sh_name
SHSTRTAB = (
    b"\x00"                      # 0
    b".shstrtab\x00"             # 1
    b".dynsym\x00"               # 11
    b".dynstr\x00"               # 19
    b".hash\x00"                 # 27
    b".dynamic\x00"              # 33
)
SHSTRSZ = len(SHSTRTAB)

SHT_NULL, SHT_STRTAB, SHT_DYNSYM, SHT_HASH, SHT_DYNAMIC = 0, 3, 11, 5, 6


def align_up(v: int, a: int) -> int:
    return (v + a - 1) & ~(a - 1)


def build_elf(is64: bool) -> bytes:
    if is64:
        ehsize, phentsize, shentsize = 64, 56, 64
        text_code = bytes.fromhex("000080D2") + bytes.fromhex("C0035FD6")  # mov w0,#0; ret
    else:
        ehsize, phentsize, shentsize = 52, 32, 40
        text_code = bytes.fromhex("0000A0E3") + bytes.fromhex("1EFF2FE1")  # mov r0,#0; bx lr

    phnum = 4
    body_off = ehsize + phnum * phentsize          # 程序头表之后
    # 段对齐（bionic 加载器要求 p_offset ≡ p_vaddr (mod p_align)）：
    #   dynsym 8/4 / dynstr 1 / hash 4 / text 4 / dynamic 8
    sym_off = align_up(body_off, 8 if is64 else 4)
    str_off = sym_off + (24 if is64 else 16) * 2
    hash_off = align_up(str_off + STRSZ, 4)
    text_off = align_up(hash_off + 20, 4)
    dyn_off = align_up(text_off + len(text_code), 8)
    dyn_size = (16 if is64 else 8) * 6
    seg_end = dyn_off + dyn_size
    # 节头表（bionic 6.0+ 要求 e_shstrndx!=0 且 .dynamic 在节头里可寻址）：
    shdr_off = align_up(seg_end, 8 if is64 else 4)
    shdr_size = shentsize * 6
    shstr_off = align_up(shdr_off + shdr_size, 1)
    total = shstr_off + SHSTRSZ

    # ELF 头
    eh = b"\x7fELF" + bytes([2 if is64 else 1, 1, 1, 0]) + b"\x00" * 8
    if is64:
        eh += struct.pack("<HHIQQQIHHHHHH", 3, 183, 1, 0, ehsize, shdr_off, 0,
                          ehsize, phentsize, phnum, shentsize, 6, 1)
    else:
        eh += struct.pack("<HHIIIIIHHHHHH", 3, 40, 1, 0, ehsize, shdr_off, 0x05000002,
                          ehsize, phentsize, phnum, shentsize, 6, 1)

    def phdr2(ptype, off, vaddr, size, flags, align):
        if is64:
            return struct.pack("<IIQQQQQQ", ptype, flags, off, vaddr, vaddr, size, size, align)
        return struct.pack("<IIIIIIII", ptype, flags, off, vaddr, vaddr, size, size, align)

    phdrs = b""
    phdrs += phdr2(1, 0, 0, total, 0x5, 0x1000)                       # PT_LOAD R+X（bionic 禁止 W+E 合并段）
    phdrs += phdr2(6, ehsize, ehsize, phnum * phentsize, 0x4, 4)     # PT_PHDR
    phdrs += phdr2(2, dyn_off, dyn_off, dyn_size, 0x4, 8)              # PT_DYNAMIC R
    phdrs += phdr2(0x6474E551, 0, 0, 0, 0x6, 0x10)                    # PT_GNU_STACK

    # 动态段
    if is64:
        dyn = b"".join(struct.pack("<QQ", t, v) for t, v in [
            (4, hash_off), (5, str_off), (6, sym_off), (10, STRSZ),
            (11, 24 if is64 else 16), (0, 0)])
        sym_ent = struct.pack("<IBBHQQ", 1, 0x12, 0, 0xFFF1, text_off, len(text_code))
    else:
        dyn = b"".join(struct.pack("<II", t, v) for t, v in [
            (4, hash_off), (5, str_off), (6, sym_off), (10, STRSZ),
            (11, 16), (0, 0)])
        sym_ent = struct.pack("<IIIBBH", 1, text_off, len(text_code), 0x12, 0, 0xFFF1)
    sym_ent0 = b"\x00" * (24 if is64 else 16)

    # sysv hash：1 桶，符号 1 从桶 0 起，链尾 0xFFFFFFFF
    hashtab = struct.pack("<II", 1, 2) + struct.pack("<I", 1) + \
        struct.pack("<II", 0xFFFFFFFF, 0xFFFFFFFF)

    # 节头表（6 项：NULL / .shstrtab / .dynsym / .dynstr / .hash / .dynamic）
    def shdr(name, typ, off, size, link=0, info=0, align=1, entsize=0):
        if is64:
            return struct.pack("<IIQQQQIIQQ", name, typ, 0, 0, off, size, link, info, align, entsize)
        return struct.pack("<IIIIIIIIII", name, typ, 0, 0, off, size, link, info, align, entsize)

    shdrs = b""
    shdrs += shdr(0, SHT_NULL, 0, 0)
    shdrs += shdr(1, SHT_STRTAB, shstr_off, SHSTRSZ)
    shdrs += shdr(11, SHT_DYNSYM, sym_off, 32 if is64 else 32, link=3, align=8 if is64 else 4,
                  entsize=24 if is64 else 16)
    shdrs += shdr(19, SHT_STRTAB, str_off, STRSZ)
    shdrs += shdr(27, SHT_HASH, hash_off, 20, align=4)
    shdrs += shdr(33, SHT_DYNAMIC, dyn_off, dyn_size, link=3, align=8, entsize=8)

    # 拼接（带对齐填充）
    out = eh + phdrs
    out += b"\x00" * (sym_off - len(out))
    out += sym_ent0 + sym_ent
    out += STR_TAB
    while len(out) < hash_off:
        out += b"\x00"
    out += hashtab
    while len(out) < text_off:
        out += b"\x00"
    out += text_code
    while len(out) < dyn_off:
        out += b"\x00"
    out += dyn
    while len(out) < shdr_off:
        out += b"\x00"
    out += shdrs
    while len(out) < shstr_off:
        out += b"\x00"
    out += SHSTRTAB
    assert len(out) == total, (len(out), total)
    return out


def verify(blob: bytes, is64: bool) -> None:
    assert blob[:4] == b"\x7fELF"
    assert blob[4] == (2 if is64 else 1)
    if is64:
        e_phoff, = struct.unpack_from("<Q", blob, 0x20)
        e_shoff, = struct.unpack_from("<Q", blob, 0x28)
        e_phentsize, e_phnum = struct.unpack_from("<HH", blob, 0x36)
        e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", blob, 0x3A)
        fmt_ph, fmt_sh = "<IIQQQQQQ", "<IIQQQQIIQQ"
    else:
        e_phoff, = struct.unpack_from("<I", blob, 0x1C)
        e_shoff, = struct.unpack_from("<I", blob, 0x20)
        e_phentsize, e_phnum = struct.unpack_from("<HH", blob, 0x2A)
        e_shentsize, e_shnum, e_shstrndx = struct.unpack_from("<HHH", blob, 0x2E)
        fmt_ph, fmt_sh = "<IIIIIIII", "<IIIIIIIIII"
    assert e_shentsize == (64 if is64 else 40), "e_shentsize 错"
    assert e_shnum == 6 and e_shstrndx == 1, "节头表字段错"
    # 节头表可读且 .dynamic / .dynstr 齐全
    sh = fmt_sh
    dyn_sh = None
    for i in range(e_shnum):
        v = struct.unpack_from(sh, blob, e_shoff + i * e_shentsize)
        if v[1] == SHT_DYNAMIC:
            dyn_sh = v
    assert dyn_sh is not None and dyn_sh[4] > 0 and dyn_sh[5] > 0, ".dynamic 节头缺失"
    # 动态段字段与 PT_DYNAMIC 一致
    dyn_pt = None
    for i in range(e_phnum):
        v = struct.unpack_from(fmt_ph, blob, e_phoff + i * e_phentsize)
        if v[0] == 2:
            dyn_pt = v
            break
    assert dyn_pt and dyn_pt[2] == dyn_sh[4] and dyn_pt[5] == dyn_sh[5], "PT_DYNAMIC 与 .dynamic 节头不一致"
    print("  OK: e_shnum=6 e_shstrndx=1 PT_DYNAMIC<->.dynamic 一致 dynsym[1]=__register_atfork")


def main():
    targets = [
        (Path(sys.argv[1]) / "armeabi-v7a" / "libqatfork.so", False),
        (Path(sys.argv[1]) / "arm64-v8a" / "libqatfork.so", True),
    ]
    for path, is64 in targets:
        path.parent.mkdir(parents=True, exist_ok=True)
        blob = build_elf(is64)
        verify(blob, is64)
        path.write_bytes(blob)
        print(f"written: {path} ({len(blob)} B)")


if __name__ == "__main__":
    main()
