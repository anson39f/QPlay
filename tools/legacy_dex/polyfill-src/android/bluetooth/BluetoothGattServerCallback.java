// 老安卓垫片：系统没有这个类时（见类注释里的 API 级别）顶替它，让继承/引用它的类能加载。
// 系统自带这个类时，启动类路径优先，本文件不生效。只需要类名、继承关系和被调用到的成员。
package android.bluetooth;

/** API 18。 */
public abstract class BluetoothGattServerCallback {
    public BluetoothGattServerCallback() {}
}
