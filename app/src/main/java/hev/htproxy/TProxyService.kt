package hev.htproxy

/**
 * Exact JNI contract expected by hev-socks5-tunnel 2.x.
 *
 * hev's `JNI_OnLoad` registers the following natives on the class
 * `hev/htproxy/TProxyService` with these exact names and signatures (this is
 * the Kotlin contract documented by hev itself):
 *
 *   TProxyStartService(Ljava/lang/String;I)Z
 *   TProxyStopService()Z
 *   TProxyIsRunning()Z
 *   TProxyGetStats()[J
 *   TProxyLookupMappedDNS(Ljava/lang/String;)Ljava/lang/String;
 *
 * The class must keep this package/name and must not be renamed by R8.
 */
object TProxyService {

    init {
        System.loadLibrary("hev-socks5-tunnel")
    }

    external fun TProxyStartService(config_path: String, fd: Int): Boolean

    external fun TProxyStopService(): Boolean

    external fun TProxyIsRunning(): Boolean

    external fun TProxyGetStats(): LongArray

    external fun TProxyLookupMappedDNS(ip: String): String?
}
