#!/usr/bin/env python3
"""把一个已出包的 QPlay APK 加工成「老安卓（4.1+）兼容测试包」。

流程：
  1. 从 SDK 的 api-versions.xml 导出 API 数据库（每个类/方法/字段从哪个版本开始有）；
  2. javac + d8 把 compat-src 编成兼容 dex；
  3. LegacyDexRewriter 按 rules.txt 改写 APK 里的 classes*.dex，并把兼容 dex 并进主 dex
     （主 dex 在 MultiDex 安装前就要用，兼容类必须在里面）；
  4. 可选：替换 lib/armeabi-v7a 下的原生库（tools/atfork_shim 的产物）；
  5. zipalign + 用 source/key.properties 的发布密钥重签。

这是出测试包的独立工具，不改 Gradle 流程。依赖：JDK 11+、Android SDK（platforms;android-34、
build-tools;34.0.0）、Gradle 缓存里的 dexlib2 2.3.1 + guava（或用 --classpath 指定）。

用法：
  python build_legacy_apk.py --base-apk QPlay-0.9.5.apk --out QPlay-legacy.apk \
      [--native-libs ../../source/app/src/main/jniLibs/armeabi-v7a] [--install emulator-5580]
"""
import argparse
import glob
import os
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.normpath(os.path.join(HERE, "..", ".."))
SDK_PACKAGES = "com/ucar,com/share,com/easy,com/ucarsink,com/andrerinas,com/qplay,com/baidu"


def run(cmd, **kw):
    r = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8",
                       errors="replace", **kw)
    if r.returncode != 0:
        sys.stdout.write(r.stdout)
        raise SystemExit("命令失败（退出码 %d）：%s" % (r.returncode, " ".join(cmd[:4]) + " ..."))
    return r.stdout


def export_api(xml_path, out_path):
    with open(out_path, "w", encoding="utf-8") as w:
        for c in ET.parse(xml_path).getroot().iter("class"):
            cs = c.get("since", "1")
            sup = [e.get("name") for e in list(c.findall("extends")) + list(c.findall("implements"))]
            w.write("C %s %s %s\n" % (c.get("name"), cs, " ".join(sup)))
            for m in c.findall("method"):
                w.write("M %s %s %s\n" % (c.get("name"), m.get("name"), m.get("since", cs)))
            for f in c.findall("field"):
                w.write("F %s %s %s\n" % (c.get("name"), f.get("name"), f.get("since", cs)))


def find_jar(pattern):
    hits = [p for p in glob.glob(os.path.expanduser(pattern), recursive=True) if "sources" not in p and "javadoc" not in p]
    return hits[-1] if hits else None


def main():
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--base-apk", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--sdk", default=os.environ.get("ANDROID_SDK_ROOT") or os.environ.get("ANDROID_HOME") or "D:/Sdk")
    ap.add_argument("--platform", default="android-34")
    ap.add_argument("--build-tools", default="34.0.0")
    ap.add_argument("--work", default=os.path.join(HERE, "build"))
    ap.add_argument("--classpath", help="dexlib2 + guava 的 classpath；默认从 Gradle 缓存里找")
    ap.add_argument("--native-libs", help="用这个目录里的 .so 替换 lib/armeabi-v7a 下的同名文件")
    ap.add_argument("--sdk-dex", default="classes4.dex", help="SDK 所在的 dex（类型改名只对它生效）")
    ap.add_argument("--min-api", default="16")
    ap.add_argument("--install", help="装到这个 adb 设备上")
    a = ap.parse_args()

    work = a.work
    shutil.rmtree(work, ignore_errors=True)
    os.makedirs(work)
    android_jar = os.path.join(a.sdk, "platforms", a.platform, "android.jar")
    bt = os.path.join(a.sdk, "build-tools", a.build_tools)
    d8_jar = os.path.join(bt, "lib", "d8.jar")
    cp = a.classpath
    if not cp:
        g = "~/.gradle/caches/modules-2/files-2.1/"
        jars = [find_jar(g + "org.smali/dexlib2/2.3.1/**/dexlib2-2.3.1.jar"),
                find_jar(g + "com.google.guava/guava/31.1-jre/**/guava-31.1-jre.jar")]
        if None in jars:
            raise SystemExit("Gradle 缓存里找不到 dexlib2 2.3.1 / guava 31.1，用 --classpath 指定")
        cp = os.pathsep.join(jars)

    # 1. API 数据库
    api_txt = os.path.join(work, "api.txt")
    export_api(os.path.join(a.sdk, "platforms", a.platform, "data", "api-versions.xml"), api_txt)

    # 2. 兼容 dex = compat-src（改写目标，对着真 android.jar 编译）+ polyfill-src（顶替系统缺失类的同名垫片，单独编译）
    cls_dir = os.path.join(work, "compat-classes")
    os.makedirs(cls_dir)
    for sub in ("polyfill-src", "compat-src"):
        src_root = os.path.join(HERE, sub)
        sources = glob.glob(os.path.join(src_root, "**", "*.java"), recursive=True)
        if not sources:
            continue
        argfile = os.path.join(work, sub + ".args")
        with open(argfile, "w", encoding="utf-8") as w:
            for s in sources:
                w.write('"%s"\n' % s.replace("\\", "/"))
        out_dir = os.path.join(work, sub + "-classes")
        os.makedirs(out_dir)
        run(["javac", "-nowarn", "-encoding", "UTF-8", "-source", "8", "-target", "8", "-Xlint:-options",
             "-bootclasspath", android_jar, "-cp", os.path.join(bt, "core-lambda-stubs.jar"), "-d", out_dir, "@" + argfile])
        # DROP.txt：只为了让嵌套类能编译而存在的假外层类，不进 dex
        drop = os.path.join(src_root, "DROP.txt")
        if os.path.exists(drop):
            for line in open(drop, encoding="utf-8"):
                line = line.strip()
                if line and not line.startswith("#"):
                    os.remove(os.path.join(out_dir, line))
        shutil.copytree(out_dir, cls_dir, dirs_exist_ok=True)
    compat_jar = os.path.join(work, "compat.jar")
    with zipfile.ZipFile(compat_jar, "w") as z:
        for root, _d, files in os.walk(cls_dir):
            for f in files:
                p = os.path.join(root, f)
                z.write(p, os.path.relpath(p, cls_dir).replace("\\", "/"))
    compat_out = os.path.join(work, "compat-dex")
    os.makedirs(compat_out)
    run(["java", "-cp", d8_jar, "com.android.tools.r8.D8", "--release", "--min-api", a.min_api,
         "--output", compat_out, compat_jar])
    compat_dex = os.path.join(compat_out, "classes.dex")

    # 3. 改写
    tool_cls = os.path.join(work, "tool")
    os.makedirs(tool_cls)
    run(["javac", "-nowarn", "-encoding", "UTF-8", "-cp", cp, "-d", tool_cls, os.path.join(HERE, "LegacyDexRewriter.java")])
    dex_in = os.path.join(work, "dex-in")
    dex_out = os.path.join(work, "dex-out")
    os.makedirs(dex_in)
    zin = zipfile.ZipFile(a.base_apk)
    dex_names = sorted(n for n in zin.namelist() if n.startswith("classes") and n.endswith(".dex"))
    for n in dex_names:
        zin.extract(n, dex_in)
    report = os.path.join(work, "report.txt")
    out = run(["java", "-Dfile.encoding=UTF-8", "-cp", cp + os.pathsep + tool_cls, "LegacyDexRewriter", "--api", api_txt,
               "--rules", os.path.join(HERE, "rules.txt"), "--min-api", a.min_api, "--report", report,
               "--report-prefix", SDK_PACKAGES, "--merge", compat_dex, "--merge-into", "classes.dex",
               "--rename-types", a.sdk_dex, "--out", dex_out] + [os.path.join(dex_in, n) for n in dex_names])
    sys.stdout.write(out)

    # 4. 重新打包
    repl = {n: os.path.join(dex_out, n) for n in dex_names}
    if a.native_libs:
        for f in os.listdir(a.native_libs):
            if f.endswith(".so"):
                repl["lib/armeabi-v7a/" + f] = os.path.join(a.native_libs, f)
    unsigned = os.path.join(work, "unsigned.apk")
    aligned = os.path.join(work, "aligned.apk")
    with zipfile.ZipFile(unsigned, "w") as zout:
        for i in zin.infolist():
            n = i.filename
            if n.startswith("META-INF/") and (n.endswith((".SF", ".RSA", ".DSA", ".EC")) or n == "META-INF/MANIFEST.MF"):
                continue
            data = open(repl[n], "rb").read() if n in repl else zin.read(i)
            zi = zipfile.ZipInfo(n, date_time=i.date_time)
            zi.compress_type = i.compress_type
            zi.external_attr = i.external_attr
            zout.writestr(zi, data, compresslevel=9 if i.compress_type == zipfile.ZIP_DEFLATED else None)
    zin.close()
    run([os.path.join(bt, "zipalign.exe" if os.name == "nt" else "zipalign"), "-p", "-f", "4", unsigned, aligned])

    # 5. 签名（密码走环境变量，不出现在命令行里）
    src = os.path.join(REPO, "source")
    props = dict(l.strip().split("=", 1) for l in open(os.path.join(src, "key.properties"), encoding="utf-8")
                 if "=" in l and not l.lstrip().startswith("#"))
    ks = props["storeFile"]
    if not os.path.isabs(ks):
        ks = next(p for p in (os.path.join(src, ks), os.path.join(src, "app", ks)) if os.path.exists(p))
    env = dict(os.environ, QKS=props["storePassword"], QKEY=props["keyPassword"])
    apksigner = os.path.join(bt, "lib", "apksigner.jar")
    run(["java", "-jar", apksigner, "sign", "--ks", ks, "--ks-key-alias", props["keyAlias"], "--ks-pass", "env:QKS",
         "--key-pass", "env:QKEY", "--min-sdk-version", a.min_api, "--out", a.out, aligned], env=env)
    if os.path.exists(a.out + ".idsig"):
        os.remove(a.out + ".idsig")
    print("已生成 %s（%d 字节），未处理引用报告：%s" % (a.out, os.path.getsize(a.out), report))

    if a.install:
        print(run(["adb", "-s", a.install, "install", "-r", a.out]).strip().splitlines()[-1])


if __name__ == "__main__":
    main()
