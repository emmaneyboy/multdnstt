package com.emmaneyboy.multdnstt.vpn;

import com.emmaneyboy.multdnstt.core.SocketProtector;

/**
 * Java shim for the gomobile-generated SocketProtector interface.
 *
 * gomobile maps Go integer types to Java primitives; the fd is declared as
 * int32 on the Go side, but this shim provides both int and long overloads so
 * it keeps compiling even if the binding widens the parameter. Neither method
 * uses @Override, which is legal in Java and avoids a hard dependency on the
 * exact generated signature.
 */
public final class VpnSocketProtector implements SocketProtector {

    private final MultDnsttVpnService service;

    public VpnSocketProtector(MultDnsttVpnService service) {
        this.service = service;
    }

    public boolean protect(int fd) {
        return service.protectFd(fd);
    }

    public boolean protect(long fd) {
        return service.protectFd((int) fd);
    }

    // Defensive aliases in case a gomobile release keeps the Go-style name.
    public boolean Protect(int fd) {
        return service.protectFd(fd);
    }

    public boolean Protect(long fd) {
        return service.protectFd((int) fd);
    }
}
