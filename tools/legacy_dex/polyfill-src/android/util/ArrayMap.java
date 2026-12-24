// 老安卓垫片：系统没有这个类时（见类注释里的 API 级别）顶替它，让继承/引用它的类能加载。
// 系统自带这个类时，启动类路径优先，本文件不生效。只需要类名、继承关系和被调用到的成员。
package android.util;

/** API 19。SDK 只把它当普通 Map 用（DebugTools 的打点表），HashMap 的行为足够。 */
public final class ArrayMap<K, V> extends java.util.HashMap<K, V> {
    public ArrayMap() {}
    public ArrayMap(int capacity) { super(capacity < 1 ? 1 : capacity); }
}
