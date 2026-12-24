import java.io.BufferedReader;
import java.io.File;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.jf.dexlib2.DexFileFactory;
import org.jf.dexlib2.Opcode;
import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.ReferenceType;
import org.jf.dexlib2.iface.ClassDef;
import org.jf.dexlib2.iface.DexFile;
import org.jf.dexlib2.iface.ExceptionHandler;
import org.jf.dexlib2.iface.Method;
import org.jf.dexlib2.iface.MethodImplementation;
import org.jf.dexlib2.iface.TryBlock;
import org.jf.dexlib2.iface.instruction.Instruction;
import org.jf.dexlib2.iface.instruction.ReferenceInstruction;
import org.jf.dexlib2.iface.instruction.formats.Instruction21c;
import org.jf.dexlib2.iface.instruction.formats.Instruction35c;
import org.jf.dexlib2.iface.instruction.formats.Instruction3rc;
import org.jf.dexlib2.iface.reference.FieldReference;
import org.jf.dexlib2.iface.reference.MethodReference;
import org.jf.dexlib2.iface.reference.Reference;
import org.jf.dexlib2.iface.reference.TypeReference;
import org.jf.dexlib2.immutable.ImmutableExceptionHandler;
import org.jf.dexlib2.immutable.instruction.ImmutableInstruction21c;
import org.jf.dexlib2.immutable.instruction.ImmutableInstruction35c;
import org.jf.dexlib2.immutable.instruction.ImmutableInstruction3rc;
import org.jf.dexlib2.immutable.reference.ImmutableFieldReference;
import org.jf.dexlib2.immutable.reference.ImmutableMethodReference;
import org.jf.dexlib2.rewriter.DexRewriter;
import org.jf.dexlib2.rewriter.InstructionRewriter;
import org.jf.dexlib2.rewriter.Rewriter;
import org.jf.dexlib2.rewriter.RewriterModule;
import org.jf.dexlib2.rewriter.Rewriters;
import org.jf.dexlib2.rewriter.TypeRewriter;
import org.jf.dexlib2.writer.io.FileDataStore;
import org.jf.dexlib2.writer.pool.DexPool;

/**
 * 把 dex 里「目标系统没有的框架接口」改写到兼容类上，让应用和闭源 SDK 能在老安卓（默认 API 16）上跑。
 *
 * 规则（rules.txt，一行一条，# 开头为注释）：
 *   M 类 方法名 描述符 -> 兼容类 方法名      实例/接口/静态调用 → 兼容类的同参静态方法（实例调用的接收者变成第一个参数）
 *   F 类 字段名 -> 兼容类 字段名              静态字段读取 → 兼容类的同类型静态字段
 *   T 旧类 -> 新类                            整个 dex 内的类型改名（仅 --rename-types 指定的 dex 生效）
 *   P 类                                      声明「这个类由兼容 dex 垫上同名实现」，只用于从报告里消掉它
 *   X 调用方前缀 类 方法名 描述符 -> 兼容类 方法名   强制替换：不看 API 级别，只要调用方类名以该前缀开头、
 *                                             且引用的类/方法/描述符完全一致就换（用于老系统上「有这个方法但行为不够」的场合）
 * 类名一律写成 android/app/Activity 这种斜杠形式。
 *
 * 判定「是否需要改」靠 API 数据库（由 SDK 的 api-versions.xml 导出）：引用沿着 dex 内的继承链 +
 * 框架继承链解析到声明处，起始版本 > minApi 才动；应用自己重写过的方法不动。
 * 没有规则覆盖的高版本引用不改写，全部写进报告，逐条人工判断。
 *
 * 用法：
 *   java LegacyDexRewriter --api api-versions.xml（或导出的 api.txt） --rules rules.txt --min-api 16 --report report.txt
 *        [--merge compat.dex --merge-into classes.dex] [--rename-types classes4.dex]
 *        [--report-prefix com/ucar,com/share] --out outDir classes.dex classes2.dex ...
 */
public class LegacyDexRewriter {

    // ---------- API 数据库 ----------
    static final Map<String, Integer> apiClass = new HashMap<>();
    static final Map<String, String[]> apiSupers = new HashMap<>();
    static final Map<String, Integer> apiMethod = new HashMap<>();
    static final Map<String, Integer> apiField = new HashMap<>();

    // ---------- dex 内的类 ----------
    static final class DexCls {
        String sup;
        List<String> ifs = new ArrayList<>();
        Set<String> methods = new HashSet<>();
    }
    static final Map<String, DexCls> dexClasses = new HashMap<>();

    // ---------- 规则 ----------
    static final class MRule { String cls, compat, name, caller; boolean used; String line; }
    static final Map<String, MRule> mRules = new LinkedHashMap<>();   // "cls name desc"
    static final Map<String, String[]> fRules = new LinkedHashMap<>(); // "cls name" -> {compat, name}
    static final Map<String, String> tRules = new LinkedHashMap<>();   // Lold; -> Lnew;
    static final Set<String> polyfilled = new HashSet<>();
    static final Map<String, List<MRule>> xRules = new LinkedHashMap<>(); // "cls name desc" -> 规则（MRule.caller = 调用方前缀）
    /** 被改名的类型上实际用到的成员："新类 方法名"，最后核对兼容 dex 里是否都有。 */
    static final Set<String> renamedRefs = new TreeSet<>();
    static String currentRaw = "?";

    static int minApi = 16;
    static final Map<String, TreeSet<String>> report = new TreeMap<>();
    static final Map<String, Integer> rewrites = new TreeMap<>();
    static String currentClass = "?";
    static boolean renameTypesHere = false;

    static String slash(String desc) {
        String t = desc;
        while (t.startsWith("[")) t = t.substring(1);
        return t.startsWith("L") ? t.substring(1, t.length() - 1) : null;
    }

    /** 直接读 SDK 的 platforms/android-NN/data/api-versions.xml。 */
    static void loadApiXml(File f) throws Exception {
        javax.xml.parsers.SAXParserFactory.newInstance().newSAXParser().parse(f, new org.xml.sax.helpers.DefaultHandler() {
            String cls;
            int clsSince;
            List<String> supers;

            @Override
            public void startElement(String uri, String local, String q, org.xml.sax.Attributes a) {
                String since = a.getValue("since");
                switch (q) {
                    case "class":
                        cls = a.getValue("name");
                        clsSince = since == null ? 1 : Integer.parseInt(since);
                        supers = new ArrayList<>();
                        apiClass.put(cls, clsSince);
                        break;
                    case "extends":
                    case "implements":
                        if (supers != null) supers.add(a.getValue("name"));
                        break;
                    case "method":
                        apiMethod.put(cls + " " + a.getValue("name"), since == null ? clsSince : Integer.parseInt(since));
                        break;
                    case "field":
                        apiField.put(cls + " " + a.getValue("name"), since == null ? clsSince : Integer.parseInt(since));
                        break;
                    default:
                        break;
                }
            }

            @Override
            public void endElement(String uri, String local, String q) {
                if (q.equals("class")) {
                    apiSupers.put(cls, supers.toArray(new String[0]));
                    supers = null;
                }
            }
        });
    }

    static void loadApi(File f) throws Exception {
        if (f.getName().endsWith(".xml")) {
            loadApiXml(f);
            return;
        }
        try (BufferedReader r = Files.newBufferedReader(f.toPath(), StandardCharsets.UTF_8)) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] p = line.split(" ");
                switch (p[0]) {
                    case "C":
                        apiClass.put(p[1], Integer.parseInt(p[2]));
                        apiSupers.put(p[1], p.length > 3 ? Arrays.copyOfRange(p, 3, p.length) : new String[0]);
                        break;
                    case "M": apiMethod.put(p[1] + " " + p[2], Integer.parseInt(p[3])); break;
                    case "F": apiField.put(p[1] + " " + p[2], Integer.parseInt(p[3])); break;
                    default: break;
                }
            }
        }
    }

    static void loadRules(File f) throws Exception {
        for (String raw : Files.readAllLines(f.toPath(), StandardCharsets.UTF_8)) {
            String line = raw.trim();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] p = line.split("\\s+");
            if (p[0].equals("M") && p.length == 7 && p[4].equals("->")) {
                MRule m = new MRule();
                m.cls = p[1]; m.compat = p[5]; m.name = p[6]; m.line = line;
                mRules.put(p[1] + " " + p[2] + " " + p[3], m);
            } else if (p[0].equals("F") && p.length == 6 && p[3].equals("->")) {
                fRules.put(p[1] + " " + p[2], new String[] {p[4], p[5]});
            } else if (p[0].equals("T") && p.length == 4 && p[2].equals("->")) {
                tRules.put("L" + p[1] + ";", "L" + p[3] + ";");
            } else if (p[0].equals("X") && p.length == 8 && p[5].equals("->")) {
                MRule m = new MRule();
                m.caller = p[1]; m.cls = p[2]; m.compat = p[6]; m.name = p[7]; m.line = line;
                xRules.computeIfAbsent(p[2] + " " + p[3] + " " + p[4], k -> new ArrayList<>()).add(m);
            } else if (p[0].equals("P") && p.length == 2) {
                polyfilled.add(p[1]);
            } else {
                throw new IllegalArgumentException("规则写法不对: " + line);
            }
        }
    }

    static String stripArray(String t) {
        int dims = 0;
        while (dims < t.length() && t.charAt(dims) == '[') dims++;
        return t.substring(dims);
    }

    static String mapType(String t) {
        if (!renameTypesHere || tRules.isEmpty()) return t;
        String base = stripArray(t);
        String mapped = tRules.get(base);
        return mapped == null ? t : t.substring(0, t.length() - base.length()) + mapped;
    }

    static boolean isRenamed(String desc) {
        return renameTypesHere && tRules.containsKey(stripArray(desc));
    }

    static int classSince(String desc) {
        String n = slash(desc);
        if (n == null || dexClasses.containsKey(n)) return 0;
        Integer s = apiClass.get(n);
        if (s != null) return s;
        // 不在数据库里的框架包名 = 隐藏类或更新的类，按「不存在」算
        if (n.startsWith("android/") || n.startsWith("java/") || n.startsWith("javax/")) return 999;
        return 0;
    }

    /** 解析结果：{声明处的框架类, 起始版本}；应用自己定义了该方法或解析不到时返回 null。 */
    static Object[] resolveMember(String ownerDesc, String key, boolean method) {
        String owner = slash(ownerDesc);
        if (owner == null || ownerDesc.startsWith("[")) return null;
        ArrayDeque<String> queue = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        queue.add(owner);
        String bestCls = null;
        int best = Integer.MAX_VALUE;
        while (!queue.isEmpty()) {
            String c = queue.poll();
            if (c == null || !seen.add(c)) continue;
            DexCls dc = dexClasses.get(c);
            if (dc != null) {
                if (method && dc.methods.contains(key)) return null; // 应用自己实现的，不归我们管
                if (dc.sup != null) queue.add(dc.sup);
                for (String i : dc.ifs) if (i != null) queue.add(i);
                continue;
            }
            Integer cs = apiClass.get(c);
            if (cs == null) continue;
            Integer ms = (method ? apiMethod : apiField).get(c + " " + key);
            if (ms != null) {
                int since = Math.max(cs, ms);
                if (since < best) { best = since; bestCls = c; }
            } else {
                queue.addAll(Arrays.asList(apiSupers.get(c)));
            }
        }
        return bestCls == null ? null : new Object[] {bestCls, best};
    }

    /** 从声明类和引用类往上找一条方法规则。 */
    static MRule findRule(String ownerDesc, String declCls, String nameDesc) {
        ArrayDeque<String> queue = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        queue.add(declCls);
        String owner = slash(ownerDesc);
        if (owner != null) queue.add(owner);
        while (!queue.isEmpty()) {
            String c = queue.poll();
            if (c == null || !seen.add(c)) continue;
            MRule r = mRules.get(c + " " + nameDesc);
            if (r != null) return r;
            DexCls dc = dexClasses.get(c);
            if (dc != null) {
                if (dc.sup != null) queue.add(dc.sup);
                for (String i : dc.ifs) if (i != null) queue.add(i);
                continue;
            }
            String[] sup = apiSupers.get(c);
            if (sup != null) queue.addAll(Arrays.asList(sup));
        }
        return null;
    }

    static void note(String what) {
        report.computeIfAbsent(what, k -> new TreeSet<>()).add(currentClass);
    }

    static void count(String what) {
        rewrites.merge(what, 1, Integer::sum);
    }

    static String protoOf(MethodReference m) {
        StringBuilder sb = new StringBuilder("(");
        for (CharSequence p : m.getParameterTypes()) sb.append(p);
        return sb.append(")").append(m.getReturnType()).toString();
    }

    static Instruction rewriteInvoke(Instruction ins, MethodReference m, Opcode op) {
        String ownerDesc = m.getDefiningClass();
        if (isRenamed(ownerDesc)) {
            renamedRefs.add(slash(mapType(ownerDesc)) + " " + m.getName());
            return null;
        }
        String proto = protoOf(m);
        boolean isStaticOp = op == Opcode.INVOKE_STATIC || op == Opcode.INVOKE_STATIC_RANGE;
        List<MRule> forced = xRules.get(slash(ownerDesc) + " " + m.getName() + " " + proto);
        if (forced != null && (isStaticOp || op == Opcode.INVOKE_VIRTUAL || op == Opcode.INVOKE_VIRTUAL_RANGE
                || op == Opcode.INVOKE_INTERFACE || op == Opcode.INVOKE_INTERFACE_RANGE)) {
            for (MRule x : forced) {
                if (currentRaw.startsWith(x.caller)) return redirect(ins, m, x, isStaticOp);
            }
        }
        Object[] res = resolveMember(ownerDesc, m.getName() + proto, true);
        boolean isCtor = m.getName().equals("<init>");
        if (res == null) {
            int cs = classSince(ownerDesc);
            if (cs > minApi && !polyfilled.contains(slash(ownerDesc))) {
                note("调用 " + slash(ownerDesc) + "." + m.getName() + " @" + (cs == 999 ? "?" : cs));
            }
            return null;
        }
        int since = (Integer) res[1];
        if (since <= minApi) return null;
        String decl = (String) res[0];
        if (polyfilled.contains(decl)) return null;
        boolean isStatic = op == Opcode.INVOKE_STATIC || op == Opcode.INVOKE_STATIC_RANGE;
        boolean redirectable = isStatic || op == Opcode.INVOKE_VIRTUAL || op == Opcode.INVOKE_VIRTUAL_RANGE
                || op == Opcode.INVOKE_INTERFACE || op == Opcode.INVOKE_INTERFACE_RANGE;
        MRule rule = redirectable && !isCtor ? findRule(ownerDesc, decl, m.getName() + " " + proto) : null;
        if (rule == null) {
            note("调用 " + decl + "." + m.getName() + proto + " @" + since
                    + (redirectable && !isCtor ? "" : "（构造/super 调用，无法改成静态）"));
            return null;
        }
        return redirect(ins, m, rule, isStatic);
    }

    static Instruction redirect(Instruction ins, MethodReference m, MRule rule, boolean isStatic) {
        rule.used = true;
        List<String> params = new ArrayList<>();
        if (!isStatic) params.add("L" + rule.cls + ";");
        for (CharSequence p : m.getParameterTypes()) params.add(mapType(p.toString()));
        MethodReference target = new ImmutableMethodReference("L" + rule.compat + ";", rule.name, params,
                mapType(m.getReturnType()));
        count(rule.cls + "." + m.getName());
        if (ins instanceof Instruction35c) {
            Instruction35c i = (Instruction35c) ins;
            return new ImmutableInstruction35c(Opcode.INVOKE_STATIC, i.getRegisterCount(), i.getRegisterC(),
                    i.getRegisterD(), i.getRegisterE(), i.getRegisterF(), i.getRegisterG(), target);
        }
        Instruction3rc i = (Instruction3rc) ins;
        return new ImmutableInstruction3rc(Opcode.INVOKE_STATIC_RANGE, i.getStartRegister(), i.getRegisterCount(), target);
    }

    static Instruction rewriteField(Instruction ins, FieldReference f, Opcode op) {
        String ownerDesc = f.getDefiningClass();
        if (isRenamed(ownerDesc)) return null;
        Object[] res = resolveMember(ownerDesc, f.getName(), false);
        int since;
        String decl;
        if (res == null) {
            since = classSince(ownerDesc);
            decl = slash(ownerDesc);
        } else {
            since = (Integer) res[1];
            decl = (String) res[0];
        }
        if (since <= minApi || decl == null || polyfilled.contains(decl)) return null;
        String[] rule = fRules.get(decl + " " + f.getName());
        boolean staticGet = op.name.startsWith("sget");
        if (rule == null || !staticGet || !(ins instanceof Instruction21c)) {
            note("字段 " + decl + "#" + f.getName() + " @" + (since == 999 ? "?" : since));
            return null;
        }
        count(decl + "#" + f.getName());
        Instruction21c i = (Instruction21c) ins;
        return new ImmutableInstruction21c(op, i.getRegisterA(),
                new ImmutableFieldReference("L" + rule[0] + ";", rule[1], mapType(f.getType())));
    }

    static void noteType(String desc, String how) {
        if (isRenamed(desc)) return;
        int cs = classSince(desc);
        String n = slash(desc);
        if (cs > minApi && !polyfilled.contains(n)) note(how + " " + n + " @" + (cs == 999 ? "?" : cs));
    }

    /**
     * catch 的异常类在目标系统上不存在时，Dalvik 会拒掉整个类。把它换成最近的、目标系统上有的父类
     * （例如 ReflectiveOperationException(19) → Exception）。代价：catch 范围变宽，新系统上也一样。
     */
    static String widenCatch(String desc) {
        String c = slash(desc);
        Set<String> seen = new HashSet<>();
        while (c != null && seen.add(c) && !dexClasses.containsKey(c)) {
            Integer since = apiClass.get(c);
            if (since == null) return null;
            if (since <= minApi) return "L" + c + ";";
            String[] sup = apiSupers.get(c);
            c = sup.length > 0 ? sup[0] : null;
        }
        return null;
    }

    static DexRewriter newRewriter() {
        return new DexRewriter(new RewriterModule() {
            @Override
            public Rewriter<ExceptionHandler> getExceptionHandlerRewriter(Rewriters rewriters) {
                return new Rewriter<ExceptionHandler>() {
                    @Override
                    public ExceptionHandler rewrite(ExceptionHandler h) {
                        String t = h.getExceptionType();
                        if (t == null) return h;
                        if (classSince(t) > minApi && !isRenamed(t) && !polyfilled.contains(slash(t))) {
                            String w = widenCatch(t);
                            if (w != null) {
                                count("catch " + slash(t) + " → " + slash(w));
                                return new ImmutableExceptionHandler(w, h.getHandlerCodeAddress());
                            }
                        }
                        return new ImmutableExceptionHandler(mapType(t), h.getHandlerCodeAddress());
                    }
                };
            }

            @Override
            public Rewriter<String> getTypeRewriter(Rewriters rewriters) {
                return new TypeRewriter() {
                    @Override
                    public String rewrite(String value) {
                        return mapType(value);
                    }
                };
            }

            @Override
            public Rewriter<Instruction> getInstructionRewriter(Rewriters rewriters) {
                return new InstructionRewriter(rewriters) {
                    @Override
                    public Instruction rewrite(Instruction ins) {
                        if (ins instanceof ReferenceInstruction) {
                            Opcode op = ins.getOpcode();
                            Reference ref = ((ReferenceInstruction) ins).getReference();
                            Instruction replaced = null;
                            if (op.referenceType == ReferenceType.METHOD && ref instanceof MethodReference
                                    && (ins instanceof Instruction35c || ins instanceof Instruction3rc)) {
                                replaced = rewriteInvoke(ins, (MethodReference) ref, op);
                            } else if (op.referenceType == ReferenceType.FIELD && ref instanceof FieldReference) {
                                replaced = rewriteField(ins, (FieldReference) ref, op);
                            } else if (op.referenceType == ReferenceType.TYPE && ref instanceof TypeReference) {
                                noteType(((TypeReference) ref).getType(), "类型");
                            }
                            if (replaced != null) return replaced;
                        }
                        return super.rewrite(ins);
                    }
                };
            }
        });
    }

    /** 把改写后的类的方法体（指令、try 块）一次性求值并缓存，其余原样转发。 */
    static final class EagerClassDef extends org.jf.dexlib2.base.reference.BaseTypeReference implements ClassDef {
        private final ClassDef c;
        private final List<Method> direct = new ArrayList<>();
        private final List<Method> virtual = new ArrayList<>();
        private final List<Method> all = new ArrayList<>();

        EagerClassDef(ClassDef c) {
            this.c = c;
            for (Method m : c.getDirectMethods()) direct.add(new EagerMethod(m));
            for (Method m : c.getVirtualMethods()) virtual.add(new EagerMethod(m));
            all.addAll(direct);
            all.addAll(virtual);
        }

        @Override public String getType() { return c.getType(); }
        @Override public int getAccessFlags() { return c.getAccessFlags(); }
        @Override public String getSuperclass() { return c.getSuperclass(); }
        @Override public List<String> getInterfaces() { return c.getInterfaces(); }
        @Override public String getSourceFile() { return c.getSourceFile(); }
        @Override public Set<? extends org.jf.dexlib2.iface.Annotation> getAnnotations() { return c.getAnnotations(); }
        @Override public Iterable<? extends org.jf.dexlib2.iface.Field> getStaticFields() { return c.getStaticFields(); }
        @Override public Iterable<? extends org.jf.dexlib2.iface.Field> getInstanceFields() { return c.getInstanceFields(); }
        @Override public Iterable<? extends org.jf.dexlib2.iface.Field> getFields() { return c.getFields(); }
        @Override public Iterable<? extends Method> getDirectMethods() { return direct; }
        @Override public Iterable<? extends Method> getVirtualMethods() { return virtual; }
        @Override public Iterable<? extends Method> getMethods() { return all; }
    }

    static final class EagerMethod extends org.jf.dexlib2.base.reference.BaseMethodReference implements Method {
        private final Method m;
        private final MethodImplementation impl;

        EagerMethod(Method m) {
            this.m = m;
            final MethodImplementation src = m.getImplementation();
            if (src == null) {
                impl = null;
                return;
            }
            final List<Instruction> ins = new ArrayList<>();
            for (Instruction i : src.getInstructions()) ins.add(i);
            final List<TryBlock<? extends ExceptionHandler>> tries = new ArrayList<>();
            for (TryBlock<? extends ExceptionHandler> t : src.getTryBlocks()) {
                final List<ExceptionHandler> hs = new ArrayList<>();
                for (ExceptionHandler h : t.getExceptionHandlers()) hs.add(h);
                tries.add(new org.jf.dexlib2.immutable.ImmutableTryBlock(t.getStartCodeAddress(), t.getCodeUnitCount(), hs));
            }
            impl = new MethodImplementation() {
                @Override public int getRegisterCount() { return src.getRegisterCount(); }
                @Override public Iterable<? extends Instruction> getInstructions() { return ins; }
                @Override public List<? extends TryBlock<? extends ExceptionHandler>> getTryBlocks() { return tries; }
                @Override public Iterable<? extends org.jf.dexlib2.iface.debug.DebugItem> getDebugItems() { return src.getDebugItems(); }
            };
        }

        @Override public String getDefiningClass() { return m.getDefiningClass(); }
        @Override public String getName() { return m.getName(); }
        @Override public List<? extends CharSequence> getParameterTypes() { return m.getParameterTypes(); }
        @Override public String getReturnType() { return m.getReturnType(); }
        @Override public List<? extends org.jf.dexlib2.iface.MethodParameter> getParameters() { return m.getParameters(); }
        @Override public int getAccessFlags() { return m.getAccessFlags(); }
        @Override public Set<? extends org.jf.dexlib2.iface.Annotation> getAnnotations() { return m.getAnnotations(); }
        @Override public MethodImplementation getImplementation() { return impl; }
    }

    public static void main(String[] args) throws Exception {
        File api = null, rules = null, outDir = null, reportFile = null, merge = null;
        String mergeInto = null;
        Set<String> renameIn = new HashSet<>();
        List<String> reportPrefixes = new ArrayList<>();
        List<File> inputs = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--api": api = new File(args[++i]); break;
                case "--rules": rules = new File(args[++i]); break;
                case "--out": outDir = new File(args[++i]); break;
                case "--report": reportFile = new File(args[++i]); break;
                case "--min-api": minApi = Integer.parseInt(args[++i]); break;
                case "--merge": merge = new File(args[++i]); break;
                case "--merge-into": mergeInto = args[++i]; break;
                case "--rename-types": renameIn.add(args[++i]); break;
                case "--report-prefix": reportPrefixes.addAll(Arrays.asList(args[++i].split(","))); break;
                default: inputs.add(new File(args[i]));
            }
        }
        if (api == null || rules == null || outDir == null || inputs.isEmpty()) {
            System.err.println("用法见文件头注释");
            System.exit(2);
        }
        loadApi(api);
        loadRules(rules);
        Opcodes opcodes = Opcodes.forApi(minApi);

        Map<File, DexFile> loaded = new LinkedHashMap<>();
        for (File f : inputs) {
            DexFile d = DexFileFactory.loadDexFile(f, opcodes);
            loaded.put(f, d);
            for (ClassDef c : d.getClasses()) {
                DexCls dc = new DexCls();
                dc.sup = c.getSuperclass() == null ? null : slash(c.getSuperclass());
                for (String itf : c.getInterfaces()) dc.ifs.add(slash(itf));
                for (Method m : c.getMethods()) dc.methods.add(m.getName() + protoOf(m));
                dexClasses.put(slash(c.getType()), dc);
            }
        }
        // --rename-types @某个类：指「定义了这个类的那个 dex」。SDK dex 在 APK 里叫 classesN.dex，N 随构建变化。
        for (String r : new ArrayList<>(renameIn)) {
            if (!r.startsWith("@")) continue;
            renameIn.remove(r);
            String want = "L" + r.substring(1) + ";";
            boolean found = false;
            for (Map.Entry<File, DexFile> e : loaded.entrySet()) {
                for (ClassDef c : e.getValue().getClasses()) {
                    if (c.getType().equals(want)) {
                        renameIn.add(e.getKey().getName());
                        found = true;
                        break;
                    }
                }
            }
            if (!found) throw new IllegalStateException("--rename-types " + r + "：没有哪个 dex 定义了这个类");
        }
        DexFile compat = merge == null ? null : DexFileFactory.loadDexFile(merge, opcodes);
        Set<String> compatMethods = new HashSet<>();
        Set<String> compatFields = new HashSet<>();
        if (compat != null) {
            for (ClassDef c : compat.getClasses()) {
                for (Method m : c.getMethods()) compatMethods.add(slash(c.getType()) + " " + m.getName());
                for (org.jf.dexlib2.iface.Field fld : c.getFields()) compatFields.add(slash(c.getType()) + " " + fld.getName());
            }
        }

        outDir.mkdirs();
        boolean filter = !reportPrefixes.isEmpty();
        // 同名类出现在多个 dex 里时只留第一个：运行时本来就只会用到第一个；留着重复的那份，
        // Dalvik 的 dexopt 会拿它给同 dex 的类做预校验，运行时发现「预校验用的不是同一个类」而拒绝链接。
        Set<String> emitted = new HashSet<>();
        for (Map.Entry<File, DexFile> e : loaded.entrySet()) {
            String name = e.getKey().getName();
            renameTypesHere = renameIn.contains(name);
            DexRewriter rw = newRewriter();
            DexPool pool = new DexPool(opcodes);
            int n = 0;
            for (ClassDef c : e.getValue().getClasses()) {
                String cn = slash(c.getType());
                if (!emitted.add(cn)) { count("去掉重复类（" + name + "）"); continue; }
                boolean reportThis = !filter;
                for (String p : reportPrefixes) if (cn.startsWith(p)) { reportThis = true; break; }
                currentClass = reportThis ? cn : "\u0000";
                currentRaw = cn;
                if (reportThis) {
                    if (c.getSuperclass() != null) noteType(c.getSuperclass(), "父类");
                    for (String itf : c.getInterfaces()) noteType(itf, "接口");
                    for (Method m : c.getMethods()) {
                        MethodImplementation impl = m.getImplementation();
                        if (impl == null) continue;
                        for (TryBlock<? extends ExceptionHandler> tb : impl.getTryBlocks()) {
                            for (ExceptionHandler h : tb.getExceptionHandlers()) {
                                String ht = h.getExceptionType();
                                if (ht != null && classSince(ht) > minApi && widenCatch(ht) == null) {
                                    noteType(ht, "catch（Dalvik 会拒掉整个类）");
                                }
                            }
                        }
                    }
                }
                // dexlib2 的改写是惰性的：同一条指令在登记常量池和真正写出时各算一遍。改写结果依赖
                // 「当前正在处理哪个类」（X 规则的调用方过滤），所以这里立刻把指令表固化下来，只算一次。
                pool.internClass(new EagerClassDef(rw.getClassDefRewriter().rewrite(c)));
                n++;
            }
            if (compat != null && name.equals(mergeInto)) {
                for (ClassDef c : compat.getClasses()) { pool.internClass(c); n++; }
            }
            File out = new File(outDir, name);
            pool.writeTo(new FileDataStore(out));
            System.out.println(name + ": " + n + " 个类 -> " + out.length() + " 字节" + (renameTypesHere ? "（含类型改名）" : ""));
        }

        // 规则自检：目标方法/字段必须真的在兼容 dex 里
        List<String> bad = new ArrayList<>();
        if (compat != null) {
            List<MRule> all = new ArrayList<>(mRules.values());
            for (List<MRule> l : xRules.values()) all.addAll(l);
            for (MRule r : all) {
                if (!compatMethods.contains(r.compat + " " + r.name)) bad.add("兼容类里没有这个方法: " + r.line);
            }
            for (String ref : renamedRefs) {
                if (!compatMethods.contains(ref)) bad.add("改名后的类型缺成员: " + ref);
            }
            for (Map.Entry<String, String[]> e : fRules.entrySet()) {
                if (!compatFields.contains(e.getValue()[0] + " " + e.getValue()[1])) bad.add("兼容类里没有这个字段: F " + e.getKey());
            }
        }
        System.out.println("改写统计：");
        for (Map.Entry<String, Integer> e : rewrites.entrySet()) System.out.println("  " + e.getValue() + " 处  " + e.getKey());
        for (MRule r : mRules.values()) if (!r.used) System.out.println("  未命中的规则: " + r.line);
        for (List<MRule> l : xRules.values()) for (MRule r : l) if (!r.used) System.out.println("  未命中的规则: " + r.line);
        if (reportFile != null) {
            try (PrintWriter w = new PrintWriter(reportFile, "UTF-8")) {
                for (Map.Entry<String, TreeSet<String>> e : report.entrySet()) {
                    TreeSet<String> users = e.getValue();
                    users.remove("\u0000");
                    if (users.isEmpty()) continue;
                    List<String> sample = new ArrayList<>(users);
                    w.println(e.getKey() + "    <- " + users.size() + " 个类: "
                            + String.join(", ", sample.subList(0, Math.min(4, sample.size()))));
                }
            }
            System.out.println("未处理的高版本引用已写入 " + reportFile);
        }
        if (!bad.isEmpty()) {
            for (String b : bad) System.err.println(b);
            System.exit(1);
        }
    }
}
