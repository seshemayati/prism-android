package com.sepehr.prism.core;

import java.net.*;
import java.util.*;

/**
 * Proxy configuration mirroring upstream settings.rs Proxy: mode
 * none|system(default)|http|socks5 (https added per Phase 2 scope: an
 * HTTPS proxy is an HTTP proxy reached over TLS — HttpURLConnection has
 * no API for that, see docs), address host:port, username/password,
 * bypass host list (wildcards), onlyListed/onlyFor host list.
 * Pure matching logic; the engine turns this into java.net.Proxy.
 */
public final class ProxySpec {
    public String mode = "system"; // none|system|http|https|socks5
    public String host = "";
    public int port = 0;
    public String username = "";
    public String password = "";
    public List<String> bypass = new ArrayList<>();
    public boolean onlyListed;
    public List<String> onlyFor = new ArrayList<>();

    public boolean isExplicit() {
        return ("http".equals(mode) || "https".equals(mode) || "socks5".equals(mode))
                && host != null && !host.isEmpty() && port > 0;
    }

    /** Should this URL go through the explicit proxy (bypass/only rules)? */
    public boolean appliesTo(String url) {
        if (!isExplicit()) return false;
        String hostName = hostOf(url);
        if (hostName == null) return false;
        if (onlyListed && !matchesAny(onlyFor, hostName)) return false;
        return !matchesAny(bypass, hostName);
    }

    static boolean matchesAny(List<String> patterns, String host) {
        for (String p : patterns) if (hostMatches(p, host)) return true;
        return false;
    }

    /** "*.example.com", "example.com" (also matches subdomains), "*" patterns. */
    public static boolean hostMatches(String pattern, String host) {
        if (pattern == null || host == null) return false;
        String p = pattern.trim().toLowerCase(Locale.ROOT);
        String h = host.toLowerCase(Locale.ROOT);
        if (p.isEmpty()) return false;
        if (p.startsWith("*.")) {
            String suffix = p.substring(1); // ".example.com"
            return h.endsWith(suffix) || h.equals(p.substring(2));
        }
        if (p.contains("*")) {
            String re = "\\Q" + p.replace("*", "\\E.*\\Q") + "\\E";
            return h.matches(re);
        }
        return h.equals(p) || h.endsWith("." + p);
    }

    public static String hostOf(String url) {
        try { return new URL(url).getHost(); } catch (Exception e) { return null; }
    }

    public static List<String> parseList(String text) {
        List<String> out = new ArrayList<>();
        if (text != null) for (String p : text.split("[,;\\s]+"))
            if (!p.trim().isEmpty()) out.add(p.trim());
        return out;
    }
    public static String joinList(List<String> list) {
        StringBuilder b = new StringBuilder();
        for (String s : list) { if (b.length() > 0) b.append(", "); b.append(s); }
        return b.toString();
    }

    /** java.net.Proxy for HttpURLConnection; null = system default routing. */
    public Proxy toJavaProxy(String url) {
        if ("none".equals(mode)) return Proxy.NO_PROXY;
        if (!appliesTo(url)) return null; // system
        Proxy.Type type = "socks5".equals(mode) ? Proxy.Type.SOCKS : Proxy.Type.HTTP;
        return new Proxy(type, new InetSocketAddress(host, port));
    }

    /** Proxy-Authorization value for HTTP proxies (Basic), or null. */
    public String proxyAuthorization() {
        if (username == null || username.isEmpty()) return null;
        if ("socks5".equals(mode)) return null; // SOCKS auth is in-band, see engine
        return Auth.basic(username, password);
    }
}
