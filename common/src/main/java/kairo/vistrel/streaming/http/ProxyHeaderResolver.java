package kairo.vistrel.streaming.http;

import com.google.common.net.InetAddresses;
import io.netty.channel.Channel;
import io.netty.handler.codec.http.FullHttpRequest;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;
import kairo.vistrel.util.Addresses;

/**
 * 反向代理转发头解析：仅信任回环代理写入的 RFC 7239 {@code Forwarded} 与 {@code X-Forwarded-*}
 *
 * <p>标准 {@code Forwarded} 存在对应参数时优先，否则退回 {@code X-Forwarded-*}；
 * 非回环对端一律按直连请求处理。
 */
final class ProxyHeaderResolver {
    private ProxyHeaderResolver() {
    }

    /**
     * 解析请求的客户端 IP，供按 IP 限流使用
     *
     * @param req     原始 HTTP 请求
     * @param channel 请求所在连接
     * @return 客户端 IP；无法解析时为 {@code unknown}
     */
    static String clientIp(FullHttpRequest req, Channel channel) {
        String forwarded = String.join(",", req.headers().getAll(ForwardedHeader.NAME));
        String forwardedFor = String.join(",", req.headers().getAll(ClientIpResolver.FORWARDED_FOR_HEADER));
        return ClientIpResolver.resolve(channel.remoteAddress(), forwarded, forwardedFor);
    }

    /**
     * 解析请求是否经可信回环代理以 HTTPS 到达
     *
     * @param req     原始 HTTP 请求
     * @param channel 请求所在连接
     * @return HTTPS 到达时为 {@code true}
     */
    static boolean isSecure(FullHttpRequest req, Channel channel) {
        String forwarded = String.join(",", req.headers().getAll(RequestSchemeResolver.FORWARDED_HEADER));
        String forwardedProto = String.join(",", req.headers().getAll(RequestSchemeResolver.FORWARDED_PROTO_HEADER));
        return RequestSchemeResolver.isSecure(channel.remoteAddress(), forwarded, forwardedProto);
    }

    /**
     * RFC 7239 {@code Forwarded} 头解析辅助：按引号感知拆分元素与参数，提取指定参数值
     */
    private static final class ForwardedHeader {
        static final String NAME = "forwarded";

        private ForwardedHeader() {
        }

        static List<String> elements(String header) {
            return splitOutsideQuotes(header, ',');
        }

        static String param(String element, String name) {
            for (String param : splitOutsideQuotes(element, ';')) {
                int eq = param.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                if (name.equalsIgnoreCase(param.substring(0, eq).trim())) {
                    return unquote(param.substring(eq + 1).trim());
                }
            }
            return null;
        }

        static List<String> splitOutsideQuotes(String value, char separator) {
            List<String> parts = new ArrayList<>();
            StringBuilder current = new StringBuilder();
            boolean quoted = false;
            boolean escaped = false;
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (escaped) {
                    current.append(c);
                    escaped = false;
                } else if (quoted && c == '\\') {
                    current.append(c);
                    escaped = true;
                } else if (c == '"') {
                    quoted = !quoted;
                    current.append(c);
                } else if (!quoted && c == separator) {
                    parts.add(current.toString());
                    current.setLength(0);
                } else {
                    current.append(c);
                }
            }
            parts.add(current.toString());
            return parts;
        }

        private static String unquote(String value) {
            if (value.length() < 2 || value.charAt(0) != '"' || value.charAt(value.length() - 1) != '"') {
                return value;
            }
            String inner = value.substring(1, value.length() - 1);
            StringBuilder result = new StringBuilder(inner.length());
            for (int i = 0; i < inner.length(); i++) {
                char c = inner.charAt(i);
                if (c == '\\' && i + 1 < inner.length()) {
                    result.append(inner.charAt(++i));
                } else {
                    result.append(c);
                }
            }
            return result.toString();
        }
    }

    /**
     * 限流用客户端地址解析：仅当 TCP 对端是回环代理时信任 {@code Forwarded}（RFC 7239）与
     * {@code X-Forwarded-For}。{@code Forwarded} 存在 {@code for} 参数时优先，从右向左跳过回环
     * 节点取第一个合法非回环 IP；未声明 {@code for} 时退回 {@code X-Forwarded-For} 的同类规则。
     * 非回环对端、空值或非法条目均回退为 TCP 对端地址
     */
    static final class ClientIpResolver {
        static final String FORWARDED_FOR_HEADER = "x-forwarded-for";

        private ClientIpResolver() {
        }

        static String resolve(SocketAddress remoteAddress, String forwarded, String forwardedFor) {
            InetAddress peer = peerAddress(remoteAddress);
            if (peer == null) {
                return "unknown";
            }
            if (!peer.isLoopbackAddress()) {
                return Addresses.host(peer);
            }
            String resolved = resolveForwarded(forwarded, peer);
            if (resolved != null) {
                return resolved;
            }
            return resolveForwardedFor(forwardedFor, peer);
        }

        private static String resolveForwarded(String forwarded, InetAddress peer) {
            if (forwarded == null || forwarded.isBlank()) {
                return null;
            }
            List<String> elements = ForwardedHeader.elements(forwarded);
            boolean sawFor = false;
            for (int i = elements.size() - 1; i >= 0; i--) {
                String element = elements.get(i).trim();
                if (element.isEmpty()) {
                    continue;
                }
                String node = ForwardedHeader.param(element, "for");
                if (node == null) {
                    continue;
                }
                sawFor = true;
                InetAddress address = parseNode(node);
                if (address == null) {
                    return Addresses.host(peer);
                }
                if (address.isLoopbackAddress()) {
                    continue;
                }
                return Addresses.host(address);
            }
            return sawFor ? Addresses.host(peer) : null;
        }

        private static String resolveForwardedFor(String forwardedFor, InetAddress peer) {
            if (forwardedFor == null || forwardedFor.isBlank()) {
                return Addresses.host(peer);
            }
            String[] entries = forwardedFor.split(",", -1);
            for (int i = entries.length - 1; i >= 0; i--) {
                String token = entries[i].trim();
                if (token.isEmpty()) {
                    continue;
                }
                InetAddress address = parseIpLiteral(token);
                if (address == null) {
                    return Addresses.host(peer);
                }
                if (address.isLoopbackAddress()) {
                    continue;
                }
                return Addresses.host(address);
            }
            return Addresses.host(peer);
        }

        static boolean isLoopbackPeer(SocketAddress remoteAddress) {
            InetAddress peer = peerAddress(remoteAddress);
            return peer != null && peer.isLoopbackAddress();
        }

        private static InetAddress peerAddress(SocketAddress address) {
            if (address instanceof InetSocketAddress inet && inet.getAddress() != null) {
                return inet.getAddress();
            }
            return null;
        }

        private static InetAddress parseNode(String node) {
            String value = node.trim();
            if (value.isEmpty()) {
                return null;
            }
            if (value.startsWith("[")) {
                int close = value.indexOf(']');
                if (close < 0) {
                    return null;
                }
                String suffix = value.substring(close + 1).trim();
                if (!suffix.isEmpty() && !suffix.startsWith(":")) {
                    return null;
                }
                if (suffix.startsWith(":") && !isValidPort(suffix.substring(1).trim())) {
                    return null;
                }
                return parseIpLiteral(value.substring(1, close));
            }
            InetAddress direct = parseIpLiteral(value);
            if (direct != null) {
                return direct;
            }
            int colon = value.lastIndexOf(':');
            if (colon > 0 && value.indexOf(':') == colon) {
                if (!isValidPort(value.substring(colon + 1).trim())) {
                    return null;
                }
                return parseIpLiteral(value.substring(0, colon).trim());
            }
            return null;
        }

        private static boolean isValidPort(String port) {
            if (port.isEmpty() || port.length() > 5) {
                return false;
            }
            for (int i = 0; i < port.length(); i++) {
                if (!Character.isDigit(port.charAt(i))) {
                    return false;
                }
            }
            return Integer.parseInt(port) <= 65535;
        }

        private static InetAddress parseIpLiteral(String token) {
            try {
                return InetAddresses.forString(token);
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }

    /**
     * 请求协议解析：仅当 TCP 对端是回环代理时信任 {@code Forwarded}（RFC 7239）与
     * {@code X-Forwarded-Proto}。优先取最靠服务端的 {@code Forwarded} 元素中的 {@code proto} 参数；
     * 未声明时退回 {@code X-Forwarded-Proto} 最靠服务端的非空值。非回环对端、空值与非法条目均按明文处理
     */
    static final class RequestSchemeResolver {
        static final String FORWARDED_HEADER = ForwardedHeader.NAME;
        static final String FORWARDED_PROTO_HEADER = "x-forwarded-proto";

        private RequestSchemeResolver() {
        }

        static boolean isSecure(SocketAddress remoteAddress, String forwarded, String forwardedProto) {
            if (!ClientIpResolver.isLoopbackPeer(remoteAddress)) {
                return false;
            }
            String proto = forwardedProtoParam(forwarded);
            if (proto == null) {
                proto = lastNonEmptyToken(forwardedProto);
            }
            return "https".equalsIgnoreCase(proto);
        }

        private static String forwardedProtoParam(String forwarded) {
            if (forwarded == null || forwarded.isEmpty()) {
                return null;
            }
            List<String> elements = ForwardedHeader.elements(forwarded);
            for (int i = elements.size() - 1; i >= 0; i--) {
                String element = elements.get(i).trim();
                if (element.isEmpty()) {
                    continue;
                }
                return ForwardedHeader.param(element, "proto");
            }
            return null;
        }

        private static String lastNonEmptyToken(String value) {
            if (value == null || value.isEmpty()) {
                return null;
            }
            String[] entries = value.split(",", -1);
            for (int i = entries.length - 1; i >= 0; i--) {
                String token = entries[i].trim();
                if (!token.isEmpty()) {
                    return token;
                }
            }
            return null;
        }
    }
}
