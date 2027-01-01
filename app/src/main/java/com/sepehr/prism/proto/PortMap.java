package com.sepehr.prism.proto;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Best-effort incoming-port mapping for torrent peers: NAT-PMP (RFC 6886)
 * first, then UPnP IGD (SSDP discovery + SOAP AddPortMapping). Pure Java,
 * no dependencies. Failures are silent — most home routers and all carrier
 * NATs will simply not answer, and outgoing connections still work; the
 * settings screen documents this. Packet/SOAP building is unit-tested.
 */
public final class PortMap {
    private PortMap() {}

    public static final class Mapping {
        public int externalPort;
        public String method = "";   // nat-pmp | upnp
        public String gateway = "";
    }

    // ------------------------------------------------------------ NAT-PMP
    public static byte[] natPmpMapRequest(int internalPort, int externalPort,
                                          int lifetimeSeconds) {
        byte[] out = new byte[12];
        out[0] = 0;          // version
        out[1] = 2;          // opcode: map TCP (1 = UDP)
        // reserved 2 bytes
        out[4] = (byte) (internalPort >> 8);
        out[5] = (byte) internalPort;
        out[6] = (byte) (externalPort >> 8);
        out[7] = (byte) externalPort;
        Trackers.putInt(out, 8, lifetimeSeconds);
        return out;
    }

    public static int parseNatPmpMapResponse(byte[] data) throws IOException {
        if (data.length < 16) throw new IOException("short NAT-PMP reply");
        if (data[1] != (byte) 130) throw new IOException("unexpected NAT-PMP opcode");
        int result = ((data[2] & 0xff) << 8) | (data[3] & 0xff);
        if (result != 0) throw new IOException("NAT-PMP result " + result);
        return ((data[10] & 0xff) << 8) | (data[11] & 0xff);
    }

    // ------------------------------------------------------------ UPnP
    public static String ssdpSearch() {
        return "M-SEARCH * HTTP/1.1\r\n"
                + "HOST: 239.255.255.250:1900\r\n"
                + "MAN: \"ssdp:discover\"\r\n"
                + "MX: 2\r\n"
                + "ST: urn:schemas-upnp-org:device:InternetGatewayDevice:1\r\n"
                + "\r\n";
    }

    public static String locationOf(String ssdpResponse) {
        for (String line : ssdpResponse.split("\r\n")) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim()
                    .equalsIgnoreCase("LOCATION"))
                return line.substring(colon + 1).trim();
        }
        return null;
    }

    /** Find the WANIPConnection/WANPPPConnection control URL in a device
     *  description (deliberately a small text scan, not a full UPnP stack). */
    public static String controlUrlOf(String deviceXml, String descriptionUrl) {
        String[] services = {"WANIPConnection", "WANPPPConnection"};
        for (String service : services) {
            int at = deviceXml.indexOf(service);
            while (at >= 0) {
                int control = deviceXml.indexOf("<controlURL>", at);
                int end = control < 0 ? -1
                        : deviceXml.indexOf("</controlURL>", control);
                if (control >= 0 && end > control) {
                    String path = deviceXml.substring(control + 12, end).trim();
                    return Proto.resolve(descriptionUrl, path);
                }
                at = deviceXml.indexOf(service, at + 1);
            }
        }
        return null;
    }

    public static String addPortMappingSoap(int externalPort, String internalIp,
                                            int internalPort, String description) {
        return "<?xml version=\"1.0\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body>"
                + "<u:AddPortMapping xmlns:u=\"urn:schemas-upnp-org:service:WANIPConnection:1\">"
                + "<NewRemoteHost></NewRemoteHost>"
                + "<NewExternalPort>" + externalPort + "</NewExternalPort>"
                + "<NewProtocol>TCP</NewProtocol>"
                + "<NewInternalPort>" + internalPort + "</NewInternalPort>"
                + "<NewInternalClient>" + internalIp + "</NewInternalClient>"
                + "<NewEnabled>1</NewEnabled>"
                + "<NewPortMappingDescription>" + description
                + "</NewPortMappingDescription>"
                + "<NewLeaseDuration>0</NewLeaseDuration>"
                + "</u:AddPortMapping>"
                + "</s:Body></s:Envelope>";
    }

    // ------------------------------------------------------------ runtime
    /** Try NAT-PMP then UPnP; returns null when neither answers. Blocking —
     *  call from a background thread. */
    public static Mapping mapTcpPort(int port) {
        Mapping mapping = tryNatPmp(port);
        if (mapping != null) return mapping;
        return tryUpnp(port);
    }

    private static String gatewayGuess() {
        // The default gateway is usually x.x.x.1 on the local subnet.
        try {
            Enumeration<NetworkInterface> interfaces =
                    NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addresses = ni.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (address instanceof Inet4Address
                            && address.isSiteLocalAddress()) {
                        byte[] bytes = address.getAddress();
                        bytes[3] = 1;
                        return InetAddress.getByAddress(bytes).getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static String localIp() {
        try {
            Enumeration<NetworkInterface> interfaces =
                    NetworkInterface.getNetworkInterfaces();
            while (interfaces.hasMoreElements()) {
                NetworkInterface ni = interfaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addresses = ni.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress address = addresses.nextElement();
                    if (address instanceof Inet4Address
                            && address.isSiteLocalAddress())
                        return address.getHostAddress();
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static Mapping tryNatPmp(int port) {
        String gateway = gatewayGuess();
        if (gateway == null) return null;
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(3000);
            byte[] request = natPmpMapRequest(port, port, 7200);
            socket.send(new DatagramPacket(request, request.length,
                    InetAddress.getByName(gateway), 5351));
            byte[] buffer = new byte[64];
            DatagramPacket reply = new DatagramPacket(buffer, buffer.length);
            socket.receive(reply);
            Mapping mapping = new Mapping();
            mapping.externalPort = parseNatPmpMapResponse(
                    Arrays.copyOf(reply.getData(), reply.getLength()));
            mapping.method = "nat-pmp";
            mapping.gateway = gateway;
            return mapping;
        } catch (Exception e) {
            return null;
        }
    }

    private static Mapping tryUpnp(int port) {
        String internalIp = localIp();
        if (internalIp == null) return null;
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(3000);
            byte[] search = ssdpSearch().getBytes(StandardCharsets.UTF_8);
            socket.send(new DatagramPacket(search, search.length,
                    InetAddress.getByName("239.255.255.250"), 1900));
            byte[] buffer = new byte[4096];
            DatagramPacket reply = new DatagramPacket(buffer, buffer.length);
            socket.receive(reply);
            String location = locationOf(new String(reply.getData(), 0,
                    reply.getLength(), StandardCharsets.UTF_8));
            if (location == null) return null;
            String description = httpGet(location);
            String controlUrl = controlUrlOf(description, location);
            if (controlUrl == null) return null;
            String soap = addPortMappingSoap(port, internalIp, port, "Prism");
            HttpURLConnection connection =
                    (HttpURLConnection) new URL(controlUrl).openConnection();
            try {
                connection.setRequestMethod("POST");
                connection.setConnectTimeout(5000);
                connection.setReadTimeout(5000);
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "text/xml; charset=utf-8");
                connection.setRequestProperty("SOAPAction",
                        "\"urn:schemas-upnp-org:service:WANIPConnection:1#AddPortMapping\"");
                try (OutputStream out = connection.getOutputStream()) {
                    out.write(soap.getBytes(StandardCharsets.UTF_8));
                }
                if (connection.getResponseCode() != 200) return null;
                Mapping mapping = new Mapping();
                mapping.externalPort = port;
                mapping.method = "upnp";
                mapping.gateway = new URL(location).getHost();
                return mapping;
            } finally {
                connection.disconnect();
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static final int MAX_UPNP_BYTES = 256 * 1024;

    private static String httpGet(String url) throws IOException {
        HttpURLConnection connection =
                (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(5000);
        try (InputStream in = connection.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n, total = 0;
            while ((n = in.read(buf)) >= 0) {
                if (n == 0) continue;
                total += n;
                if (total > MAX_UPNP_BYTES) throw new IOException("UPnP response too large");
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            connection.disconnect();
        }
    }
}
