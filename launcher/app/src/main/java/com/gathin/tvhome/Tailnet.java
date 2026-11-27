package com.gathin.tvhome;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.util.Log;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Enumeration;

/**
 * The TV's Tailscale side: its 100.x address, and keeping Tailscale switched on.
 *
 * Fire OS has no Always-on VPN setting and Tailscale doesn't start itself at boot, so after a restart or power cut the
 * TV would be unreachable from outside the home. Tailscale accepts an exported "connect" broadcast (IPNReceiver, the
 * same one Tasker uses), which brings it back in about 10 s with nothing on screen (tested 2026-11-23, changes.md 35).
 * HomeRedirectService calls {@link #keepConnected} at boot and every few minutes.
 */
final class Tailnet {

    private static final String TAG = "Tailnet";
    static final String TAILSCALE = "com.tailscale.ipn";
    private static final long RETRY_MS = 60_000;
    private static long lastNudge = -RETRY_MS;

    private Tailnet() {
    }

    /** The TV's Tailscale IPv4 address (100.64.0.0/10 on a tun interface), or null while Tailscale is off. */
    static Inet4Address address() {
        try {
            Enumeration<NetworkInterface> all = NetworkInterface.getNetworkInterfaces();
            while (all != null && all.hasMoreElements()) {
                NetworkInterface ni = all.nextElement();
                if (!ni.isUp() || !ni.getName().startsWith("tun")) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && isTailnet(a)) return (Inet4Address) a;
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "can't list interfaces", e);
        }
        return null;
    }

    /** True for Tailscale's address range, 100.64.0.0/10. */
    static boolean isTailnet(InetAddress a) {
        byte[] b = a.getAddress();
        return b.length == 4 && (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64;
    }

    /** Switches Tailscale on when it's installed and off. At most once a minute. */
    static void keepConnected(Context ctx) {
        if (address() != null) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastNudge < RETRY_MS) return;
        lastNudge = now;
        try {
            ctx.getPackageManager().getPackageInfo(TAILSCALE, 0);
        } catch (Exception notInstalled) {
            return;
        }
        Log.i(TAG, "Tailscale is off: asking it to connect");
        ctx.sendBroadcast(new Intent("com.tailscale.ipn.CONNECT_VPN")
                .setComponent(new ComponentName(TAILSCALE, TAILSCALE + ".IPNReceiver")));
    }
}
