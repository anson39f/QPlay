// 老安卓垫片：系统没有这个类时（见类注释里的 API 级别）顶替它，让继承/引用它的类能加载。
// 系统自带这个类时，启动类路径优先，本文件不生效。只需要类名、继承关系和被调用到的成员。
package android.bluetooth;

/** API 18。4.1/4.2 上 getSystemService("bluetooth") 返回 null，所以永远不会有实例。 */
public final class BluetoothManager {
    private BluetoothManager() {}
    public BluetoothAdapter getAdapter() { return BluetoothAdapter.getDefaultAdapter(); }
}
