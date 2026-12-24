// 老安卓垫片：系统没有这个类时（见类注释里的 API 级别）顶替它，让继承/引用它的类能加载。
// 系统自带这个类时，启动类路径优先，本文件不生效。只需要类名、继承关系和被调用到的成员。
package android.util;

/** API 21。 */
public final class Range<T extends Comparable<? super T>> {
    private final T lower;
    private final T upper;

    public Range(T lower, T upper) {
        if (lower == null || upper == null) throw new NullPointerException("lower/upper must not be null");
        if (lower.compareTo(upper) > 0) throw new IllegalArgumentException("lower must be less than or equal to upper");
        this.lower = lower;
        this.upper = upper;
    }

    public static <T extends Comparable<? super T>> Range<T> create(T lower, T upper) { return new Range<T>(lower, upper); }
    public T getLower() { return lower; }
    public T getUpper() { return upper; }
    public boolean contains(T value) { return value.compareTo(lower) >= 0 && value.compareTo(upper) <= 0; }
    public T clamp(T value) { return value.compareTo(lower) < 0 ? lower : value.compareTo(upper) > 0 ? upper : value; }

    @Override
    public boolean equals(Object o) {
        return o instanceof Range && lower.equals(((Range) o).lower) && upper.equals(((Range) o).upper);
    }

    @Override public int hashCode() { return 31 * lower.hashCode() + upper.hashCode(); }
    @Override public String toString() { return "[" + lower + ", " + upper + "]"; }
}
