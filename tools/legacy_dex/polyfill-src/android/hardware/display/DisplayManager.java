// 老安卓垫片：系统没有这个类时（见类注释里的 API 级别）顶替它，让继承/引用它的类能加载。
// 系统自带这个类时，启动类路径优先，本文件不生效。只需要类名、继承关系和被调用到的成员。
package android.hardware.display;

/** 只是为了能编译下面的接口；外层这个类不进 dex（见 DROP.txt）。API 16 上 DisplayManager 本身不存在，用到它的代码不会被执行。 */
public final class DisplayManager {
    private DisplayManager() {}

    /** API 17。 */
    public interface DisplayListener {
        void onDisplayAdded(int displayId);
        void onDisplayRemoved(int displayId);
        void onDisplayChanged(int displayId);
    }
}
