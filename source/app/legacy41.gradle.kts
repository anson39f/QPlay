// ============================================================================
// 老安卓（4.1+）兼容包：assembleGithubDebug / assembleGithubRelease 的收尾任务。
//
// 在 injectIccoaDex 把 CarLink SDK dex 注入成品 APK 之后，再对这份 APK 做一遍 dex 改写
// （tools/legacy_dex：把 SDK 里 4.1 没有的 API 调用改到兼容层、并入缺失系统类的垫片），
// 另存为 build/outputs/legacy41/github/<debug|release>/<原名>-legacy41.apk。
//
// 成品 APK 本身不动：改写后的包目前只在 Android 4.1.2 模拟器上验证过，没在新系统上回归，
// 所以先作为单独的产物给老车机用，不替换主包。
//
// 关掉：-Plegacy41=false。单独跑（对 outputs/apk/github 下已有的包）：gradlew :app:legacy41Apk
// 只处理 github 渠道：playstore 渠道 minSdk 21，用不着。
// ============================================================================
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.util.Properties
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

val legacy41Src = rootProject.file("../tools/legacy_dex")
val legacy41MinApi = "16"
/** SDK dex 在 APK 里叫 classesN.dex，N 随构建变化；用「定义了这个类的那个 dex」来指它。 */
val legacy41SdkMarker = "@com/ucar/vehiclesdk/UCarAdapter"
val legacy41ReportPrefixes = "com/ucar,com/share,com/easy,com/ucarsink,com/andrerinas,com/qplay,com/baidu"

// 改写器依赖 dexlib2（guava 由它带进来）
val legacy41Tool by configurations.creating {
    isCanBeConsumed = false
    isCanBeResolved = true
}
dependencies {
    add(legacy41Tool.name, "org.smali:dexlib2:2.3.1")
}

/** 跑一个外部命令；失败时把输出带进异常。env 用来传签名口令，不让它出现在命令行里。 */
fun legacy41Run(cmd: List<String>, env: Map<String, String> = emptyMap()): String {
    val pb = ProcessBuilder(cmd).redirectErrorStream(true)
    pb.environment().putAll(env)
    val proc = pb.start()
    val out = proc.inputStream.readBytes().toString(Charsets.UTF_8)
    val code = proc.waitFor()
    if (code != 0) {
        throw GradleException("legacy41：命令失败（退出码 $code）：${cmd.take(5).joinToString(" ")} ...\n$out")
    }
    return out
}

fun legacy41JdkTool(name: String): String {
    val bin = File(System.getProperty("java.home"), "bin")
    return (listOf("$name.exe", name).map { File(bin, it) }.firstOrNull { it.exists() } ?: File(bin, name)).absolutePath
}

val legacy41Apk = tasks.register("legacy41Apk") {
    group = "build"
    description = "Rewrites the injected github APKs for Android 4.1+ head units (tools/legacy_dex) into outputs/legacy41"
    onlyIf { (findProperty("legacy41") as String?) != "false" }
    // 两个都是 assemble 的收尾任务：必须等 SDK dex 注入完再改写
    mustRunAfter("injectIccoaDex")

    doLast {
        // ---------- 定位 Android SDK 里的工具 ----------
        val sdkHome = listOfNotNull(
            System.getenv("ANDROID_HOME")?.let { File(it) },
            System.getenv("ANDROID_SDK_ROOT")?.let { File(it) },
            Properties().let { p ->
                val lp = rootProject.file("local.properties")
                if (lp.exists()) InputStreamReader(FileInputStream(lp), Charsets.UTF_8).use { p.load(it) }
                p.getProperty("sdk.dir")?.let { File(it) }
            },
            File(System.getProperty("user.home"), "Android/Sdk"),
        ).firstOrNull { it.exists() } ?: throw GradleException("legacy41：找不到 Android SDK（ANDROID_HOME / local.properties 的 sdk.dir）")
        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        val zipalignName = if (isWindows) "zipalign.exe" else "zipalign"
        val buildTools = (sdkHome.resolve("build-tools").listFiles() ?: emptyArray())
            .filter {
                it.resolve("lib/d8.jar").exists() && it.resolve("lib/apksigner.jar").exists() &&
                    it.resolve(zipalignName).exists() && it.resolve("core-lambda-stubs.jar").exists()
            }
            .maxByOrNull { dir -> dir.name.split('.', '-').mapNotNull { it.toIntOrNull() }.fold(0L) { acc, n -> acc * 1000 + n } }
            ?: throw GradleException("legacy41：$sdkHome/build-tools 下没有带 d8 / apksigner / zipalign 的版本")
        // 编译兼容层要对着「带高版本 API」的 android.jar；API 数据库用同一个平台的 api-versions.xml
        val platform = (sdkHome.resolve("platforms").listFiles() ?: emptyArray())
            .filter { it.resolve("android.jar").exists() && it.resolve("data/api-versions.xml").exists() }
            .maxByOrNull { it.name.removePrefix("android-").toIntOrNull() ?: 0 }
            ?: throw GradleException("legacy41：$sdkHome/platforms 下没有带 api-versions.xml 的平台")
        require((platform.name.removePrefix("android-").toIntOrNull() ?: 0) >= 34) {
            "legacy41：需要 android-34 或更高的平台来编译兼容层，找到的最高是 ${platform.name}"
        }
        val androidJar = platform.resolve("android.jar")
        val apiXml = platform.resolve("data/api-versions.xml")
        val javac = legacy41JdkTool("javac")
        val java = legacy41JdkTool("java")

        // ---------- 这次要处理哪些成品 ----------
        // 作为收尾任务时只处理本次构建的变体；单独跑时 debug / release 里有什么处理什么。
        val wanted = listOf("debug" to ":app:assembleGithubDebug", "release" to ":app:assembleGithubRelease")
            .filter { gradle.taskGraph.hasTask(it.second) }.map { it.first }
            .ifEmpty { listOf("debug", "release") }
        val apkRoot = layout.buildDirectory.dir("outputs/apk/github").get().asFile
        val apks = wanted.flatMap { type ->
            (apkRoot.resolve(type).listFiles() ?: emptyArray()).filter {
                it.isFile && it.name.endsWith(".apk") &&
                    !it.name.endsWith("-injected.apk") && !it.name.endsWith("-aligned.apk")
            }.map { type to it }
        }
        if (apks.isEmpty()) {
            logger.warn(">>> legacy41：$apkRoot 下没有 github 渠道的 APK，跳过")
            return@doLast
        }

        val work = layout.buildDirectory.dir("intermediates/legacy41").get().asFile
        work.deleteRecursively()
        work.mkdirs()

        // ---------- 1. 兼容 dex = polyfill-src（顶替系统缺失类的同名垫片）+ compat-src（改写目标） ----------
        // 两部分分开编译：垫片里有和系统类同名的「假外层类」，不能出现在 compat-src 的类路径上。
        val compatClasses = work.resolve("compat-classes").apply { mkdirs() }
        for (sub in listOf("polyfill-src", "compat-src")) {
            val srcRoot = legacy41Src.resolve(sub)
            val sources = srcRoot.walkTopDown().filter { it.isFile && it.name.endsWith(".java") }.toList()
            if (sources.isEmpty()) continue
            val argFile = work.resolve("$sub.args")
            argFile.writeText(sources.joinToString("\n") { "\"${it.absolutePath.replace('\\', '/')}\"" }, Charsets.UTF_8)
            val outDir = work.resolve("$sub-classes").apply { mkdirs() }
            legacy41Run(listOf(
                javac, "-J-Duser.language=en", "-nowarn", "-encoding", "UTF-8", "-source", "8", "-target", "8", "-Xlint:-options",
                "-bootclasspath", androidJar.absolutePath, "-cp", buildTools.resolve("core-lambda-stubs.jar").absolutePath,
                "-d", outDir.absolutePath, "@${argFile.absolutePath}",
            ))
            // DROP.txt：只为了让嵌套类能编译而存在的假外层类，不进 dex
            srcRoot.resolve("DROP.txt").takeIf { it.exists() }?.readLines(Charsets.UTF_8)
                ?.map { it.trim() }?.filter { it.isNotEmpty() && !it.startsWith("#") }
                ?.forEach { rel ->
                    val f = outDir.resolve(rel)
                    require(f.delete()) { "legacy41：$sub/DROP.txt 里的 $rel 没有被编译出来（源码改名了？）" }
                }
            outDir.copyRecursively(compatClasses, overwrite = true)
        }
        val compatJar = work.resolve("compat.jar")
        ZipOutputStream(BufferedOutputStream(FileOutputStream(compatJar))).use { z ->
            compatClasses.walkTopDown().filter { it.isFile }.sortedBy { it.path }.forEach { f ->
                z.putNextEntry(ZipEntry(f.relativeTo(compatClasses).path.replace('\\', '/')))
                z.write(f.readBytes())
                z.closeEntry()
            }
        }
        val compatDexDir = work.resolve("compat-dex").apply { mkdirs() }
        legacy41Run(listOf(
            java, "-cp", buildTools.resolve("lib/d8.jar").absolutePath, "com.android.tools.r8.D8",
            "--release", "--min-api", legacy41MinApi, "--output", compatDexDir.absolutePath, compatJar.absolutePath,
        ))
        val compatDex = compatDexDir.resolve("classes.dex")
        require(compatDex.exists()) { "legacy41：D8 没有产出兼容 dex" }

        // ---------- 2. 编译改写器 ----------
        val toolCp = legacy41Tool.files.joinToString(File.pathSeparator) { it.absolutePath }
        val toolClasses = work.resolve("tool").apply { mkdirs() }
        legacy41Run(listOf(
            javac, "-J-Duser.language=en", "-nowarn", "-encoding", "UTF-8", "-cp", toolCp, "-d", toolClasses.absolutePath,
            legacy41Src.resolve("LegacyDexRewriter.java").absolutePath,
        ))

        // 签名材料：release 用发布密钥，debug 用默认调试密钥（与 injectIccoaDex 一致）
        val keyProps = rootProject.file("key.properties").takeIf { it.exists() }?.let { kf ->
            Properties().apply { InputStreamReader(FileInputStream(kf), Charsets.UTF_8).use { load(it) } }
        }
        val releaseKeystore = keyProps?.getProperty("storeFile")?.let { declared ->
            listOf(rootProject.file(declared), file(declared)).firstOrNull { it.exists() }
        }
        val debugKeystore = File(System.getProperty("user.home"), ".android/debug.keystore")

        for ((type, apk) in apks) {
            val w = work.resolve(type).apply { mkdirs() }
            val dexIn = w.resolve("dex-in").apply { mkdirs() }
            val dexOut = w.resolve("dex-out")
            val outDir = layout.buildDirectory.dir("outputs/legacy41/github/$type").get().asFile.apply { mkdirs() }
            val outApk = outDir.resolve(apk.name.removeSuffix(".apk") + "-legacy41.apk")
            val report = outDir.resolve(apk.name.removeSuffix(".apk") + "-legacy41-report.txt")

            // ---------- 3. 改写 APK 里的全部 dex ----------
            val zin = ZipFile(apk)
            try {
                val entries = zin.entries().toList()
                val dexNames = entries.map { it.name }.filter { it.matches(Regex("classes\\d*\\.dex")) }
                    .sortedBy { it.removePrefix("classes").removeSuffix(".dex").toIntOrNull() ?: 1 }
                for (n in dexNames) dexIn.resolve(n).writeBytes(zin.getInputStream(zin.getEntry(n)).use { it.readBytes() })
                val log = legacy41Run(listOf(
                    java, "-Dfile.encoding=UTF-8", "-cp", toolCp + File.pathSeparator + toolClasses.absolutePath, "LegacyDexRewriter",
                    "--api", apiXml.absolutePath, "--rules", legacy41Src.resolve("rules.txt").absolutePath,
                    "--min-api", legacy41MinApi, "--report", report.absolutePath, "--report-prefix", legacy41ReportPrefixes,
                    // 兼容类并进主 dex：MultiDex 安装之前就会用到
                    "--merge", compatDex.absolutePath, "--merge-into", "classes.dex",
                    "--rename-types", legacy41SdkMarker, "--out", dexOut.absolutePath,
                ) + dexNames.map { dexIn.resolve(it).absolutePath })
                logger.info(log)

                // ---------- 4. 重新打包（保留原压缩方式，剥掉旧签名） ----------
                val unsigned = w.resolve("unsigned.apk")
                val aligned = w.resolve("aligned.apk")
                ZipOutputStream(BufferedOutputStream(FileOutputStream(unsigned))).use { zout ->
                    for (e in entries) {
                        val fn = e.name
                        if (fn.startsWith("META-INF/") &&
                            (fn.endsWith(".RSA") || fn.endsWith(".SF") || fn.endsWith(".MF") ||
                                fn.endsWith(".DSA") || fn.endsWith(".EC"))) continue
                        val replaced = fn in dexNames
                        val data = if (replaced) dexOut.resolve(fn).readBytes() else zin.getInputStream(e).use { it.readBytes() }
                        val ne = ZipEntry(fn)
                        ne.method = e.method
                        ne.time = e.time
                        if (e.method == ZipEntry.STORED) {
                            // STORED 条目必须事先给出长度和校验
                            ne.size = data.size.toLong()
                            ne.compressedSize = data.size.toLong()
                            ne.crc = CRC32().apply { update(data) }.value
                        }
                        zout.putNextEntry(ne)
                        zout.write(data)
                        zout.closeEntry()
                    }
                }
                legacy41Run(listOf(buildTools.resolve(zipalignName).absolutePath, "-p", "-f", "4", unsigned.absolutePath, aligned.absolutePath))

                // ---------- 5. 签名 ----------
                fun prop(key: String): String = requireNotNull(keyProps?.getProperty(key)) {
                    "key.properties 缺 $key（需 storeFile/storePassword/keyAlias/keyPassword 四项）"
                }
                val signing: Triple<File, String, Pair<String, String>>? = when {
                    type == "release" && releaseKeystore != null -> Triple(releaseKeystore, prop("keyAlias"), prop("storePassword") to prop("keyPassword"))
                    type != "release" && debugKeystore.exists() -> Triple(debugKeystore, "androiddebugkey", "android" to "android")
                    else -> null
                }
                if (signing != null) {
                    legacy41Run(
                        listOf(
                            java, "-jar", buildTools.resolve("lib/apksigner.jar").absolutePath, "sign",
                            "--ks", signing.first.absolutePath, "--ks-key-alias", signing.second,
                            "--ks-pass", "env:LEGACY41_KS_PASS", "--key-pass", "env:LEGACY41_KEY_PASS",
                            "--min-sdk-version", legacy41MinApi, "--out", outApk.absolutePath, aligned.absolutePath,
                        ),
                        mapOf("LEGACY41_KS_PASS" to signing.third.first, "LEGACY41_KEY_PASS" to signing.third.second),
                    )
                    File(outApk.path + ".idsig").delete()
                    logger.lifecycle(">>> legacy41：${outApk.absolutePath}（${outApk.length()} B，已签名）")
                } else {
                    // 没有密钥也要把改写后的包交出去：完整但未签名，补签后才能安装
                    aligned.copyTo(outApk, overwrite = true)
                    logger.warn(">>> legacy41：没有可用的签名密钥 → ${outApk.absolutePath} 未签名，补签后才能安装")
                }
                logger.lifecycle(">>> legacy41：未处理的高版本引用见 ${report.absolutePath}")
            } finally {
                zin.close()
            }
        }
    }
}

// AGP 在配置后期才生成变体任务 → 放进 afterEvaluate 再挂收尾任务（与 injectIccoaDex 相同的做法）。
afterEvaluate {
    tasks.matching { it.name in setOf("assembleGithubDebug", "assembleGithubRelease") }
        .configureEach { finalizedBy(legacy41Apk) }
}
