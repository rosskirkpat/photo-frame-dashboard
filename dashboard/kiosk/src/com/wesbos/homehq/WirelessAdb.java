package com.wesbos.homehq;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.util.Log;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A 5-minute window of ADB over Wi-Fi, for updating the kiosk without a cable. ADB can control the whole
 * frame, so only someone at the frame can open it (the two-finger menu), never a web page. It stays
 * closed until your networks are saved, and only those can reach it:
 *   adb shell am start -n com.wesbos.homehq/.MainActivity --es adbfrom 192.168.1.0/24,10.0.0.0/24    # none removes them
 * One root script does it all, in an order that never leaves the port open without its firewall rules and
 * its timer. The timer is a root shell of its own, so it survives an update or a crash of the kiosk. A
 * restart also closes ADB. The idea is from sambartle's fork (MIT).
 */
final class WirelessAdb {
  static final String EXTRA = "adbfrom";
  static final int WINDOW_SECONDS = 5 * 60;
  private static final String CHAIN = "homehq_adb";
  private static final String RULE = "INPUT -p tcp --dport 5555 -j ";
  private static final String TOKEN = "debug.homehq.adb";
  private static final Pattern SUBNET = Pattern.compile("(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})/(\\d{1,2})");

  private static final String CLOSE = "setprop service.adb.tcp.port -1; stop adbd; start adbd; setprop " + TOKEN + " ''; "
      + "iptables -D " + RULE + CHAIN + "; iptables -F " + CHAIN + "; iptables -X " + CHAIN + "; ip6tables -D " + RULE + "DROP; true";

  private WirelessAdb() {}

  /** One or more networks, separated by commas. */
  static boolean areSubnets(String value) {
    for (String subnet : value.split(",", -1)) if (!isSubnet(subnet)) return false;
    return true;
  }

  /** A real IPv4 network of /16 or smaller. It goes into a root command, so nothing else gets through. */
  private static boolean isSubnet(String value) {
    Matcher m = SUBNET.matcher(value);
    if (!m.matches()) return false;
    for (int i = 1; i <= 4; i++) if (Integer.parseInt(m.group(i)) > 255) return false;
    int prefix = Integer.parseInt(m.group(5));
    return prefix >= 16 && prefix <= 32;
  }

  static void applyFlag(Context context, Intent intent) {
    String from = intent == null ? null : intent.getStringExtra(EXTRA);
    if (from == null) return;
    SharedPreferences.Editor prefs = prefs(context).edit();
    if (from.equals("none")) prefs.remove(EXTRA).apply();
    else if (areSubnets(from)) prefs.putString(EXTRA, from).apply();
    else Log.w(MainActivity.TAG, "Ignoring adbfrom: use networks such as 192.168.1.0/24,10.0.0.0/24, or none");
  }

  static String from(Context context) {
    String from = prefs(context).getString(EXTRA, "");
    return areSubnets(from) ? from : null;
  }

  static String openScript(String from, String token) {
    StringBuilder accept = new StringBuilder();
    for (String subnet : from.split(",")) accept.append(" && iptables -A " + CHAIN + " -s " + subnet + " -j ACCEPT");
    return "iptables -N " + CHAIN + " 2>/dev/null; iptables -F " + CHAIN
        + accept + " && iptables -A " + CHAIN + " -j DROP"
        + " && { iptables -D " + RULE + CHAIN + " 2>/dev/null; iptables -I " + RULE.replace("INPUT", "INPUT 1") + CHAIN + "; }"
        + " && { [ ! -e /proc/net/if_inet6 ] || { ip6tables -D " + RULE + "DROP 2>/dev/null; ip6tables -I " + RULE.replace("INPUT", "INPUT 1") + "DROP; }; }"
        + " && setprop " + TOKEN + " " + token
        + " && { (sleep " + WINDOW_SECONDS + "; [ \"$(getprop " + TOKEN + ")\" = " + token + " ] && { " + CLOSE + "; }) </dev/null >/dev/null 2>&1 & }"
        + " && setprop service.adb.tcp.port 5555 && stop adbd; start adbd; [ \"$(getprop service.adb.tcp.port)\" = 5555 ]";
  }

  /** Opens the window, or leaves everything closed. Call it off the UI thread. */
  static boolean open(Context context) {
    String from = from(context);
    if (from == null) return false;
    boolean ok = Root.run(openScript(from, Long.toString(System.currentTimeMillis()))) != null;
    if (!ok) close();
    Log.i(MainActivity.TAG, ok ? "Wireless ADB open for 5 minutes" : "Wireless ADB could not open");
    return ok;
  }

  /** Call it off the UI thread. */
  static boolean close() {
    return Root.run(CLOSE) != null;
  }

  private static SharedPreferences prefs(Context context) {
    return context.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
  }
}
