package hev.htproxy

/**
 * JNI contract expected by hev-socks5-tunnel 2.x. The official Android shared
 * library registers these natives in JNI_OnLoad against
 * hev/htproxy/TProxyService, so this class and its package name must not be
 * changed or renamed by R8 (see proguard-rules.pro).
 */
public final class TProxyService {

    private TProxyService() {
    }

    public static native boolean TProxyStartService(String configPath, int fd);

    public static native boolean TProxyStopService();

    public static native boolean TProxyIsRunning();

    public static native long[] TProxyGetStats();

    static {
        System.loadLibrary("hev-socks5-tunnel");
    }
}
