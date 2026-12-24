// 老安卓垫片：系统没有这个类时（见类注释里的 API 级别）顶替它，让继承/引用它的类能加载。
// 系统自带这个类时，启动类路径优先，本文件不生效。只需要类名、继承关系和被调用到的成员。
package android.util;

/**
 * API 21。SDK 的「车机摄像头共享」用它描述分辨率；4.1 没有 camera2，这个功能本身用不了，
 * 但相关的类（UCarCommon$CameraInfo、camera.CameraManager 等）签名里带着它，缺了会被虚拟机整类拒绝，
 * 而 UCarAdapter 在连接流程里会碰到这些类。
 */
public final class Size {
    private final int width;
    private final int height;

    public Size(int width, int height) {
        this.width = width;
        this.height = height;
    }

    public int getWidth() { return width; }
    public int getHeight() { return height; }

    @Override
    public boolean equals(Object o) {
        return o instanceof Size && width == ((Size) o).width && height == ((Size) o).height;
    }

    @Override public int hashCode() { return height ^ ((width << 16) | (width >>> 16)); }
    @Override public String toString() { return width + "x" + height; }

    public static Size parseSize(String s) throws NumberFormatException {
        int i = s.indexOf('*');
        if (i < 0) i = s.indexOf('x');
        if (i < 0) throw new NumberFormatException("Invalid Size: \"" + s + "\"");
        return new Size(Integer.parseInt(s.substring(0, i)), Integer.parseInt(s.substring(i + 1)));
    }
}
