package cn.easynaive.vpn;

import static java.nio.charset.StandardCharsets.UTF_8;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.IDN;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

final class NodeImport {
    private static final int MAX_BYTES = 512 * 1024;
    private static final Pattern LINK = Pattern.compile("^(?:naive|(?:naive\\+)?(?:https|quic))://",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ENV = Pattern.compile("NAIVE_(USER|DOMAIN|PASSWORD)=([a-zA-Z0-9._~-]+)");
    private static final Pattern CONTROL = Pattern.compile("\\p{Cc}");

    private NodeImport() {}

    static final class Entry {
        public final String name;
        public final String proxy;
        public final String endpoint;

        private Entry(String name, String proxy, String endpoint) {
            this.name = name;
            this.proxy = proxy;
            this.endpoint = endpoint;
        }
    }

    interface Opener {
        HttpsURLConnection open(URL url) throws IOException;
    }

    static List<Entry> load(String name, String url) throws IOException, IllegalArgumentException {
        return load(name, url, address -> (HttpsURLConnection) address.openConnection());
    }

    static List<Entry> load(String name, String url, Opener opener) throws IOException {
        name = name == null ? "" : name.trim();
        int length = name.codePointCount(0, name.length());
        if (length == 0 || length > 100 || CONTROL.matcher(name).find()) {
            throw new IllegalArgumentException("节点名称需要 1 至 100 个字符");
        }
        url = url == null ? "" : url.trim();
        if (!LINK.matcher(url).find() || url.length() > 8192 || CONTROL.matcher(url).find()) {
            throw new IllegalArgumentException("URL 无效");
        }
        try {
            // Only a top-level HTTPS URL without credentials may trigger a request.
            String source = url.split("#", 2)[0];
            if (!source.regionMatches(true, 0, "https://", 0, 8) || source.split("\\?", 2)[0].contains("@")) {
                return Collections.singletonList(node(name, source));
            }
            List<String> links = parseConfig(download(URI.create(source), opener));
            List<Entry> entries = new ArrayList<>(links.size());
            for (int i = 0; i < links.size(); i++) {
                String suffix = links.size() == 1 ? "" : " " + (i + 1);
                int end = name.offsetByCodePoints(0, Math.min(length, 100 - suffix.length()));
                entries.add(node(name.substring(0, end) + suffix, links.get(i)));
            }
            return entries;
        } catch (IOException failure) {
            // Native network and parser exceptions may contain the URL or a subscription token.
            throw new IOException("无法下载节点配置");
        } catch (Exception failure) {
            throw new IllegalArgumentException("节点配置无效或缺少凭据");
        }
    }

    private static int port(URI uri) {
        int port = uri.getPort();
        if (port == 0 || port > 65535 || uri.getRawAuthority().endsWith(":")) {
            throw new IllegalArgumentException();
        }
        return port < 0 ? 443 : port;
    }

    private static String download(URI origin, Opener opener) throws IOException {
        URI uri = origin;
        long start = System.nanoTime();
        for (int redirects = 0; redirects <= 3; redirects++) {
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null
                    || !uri.getHost().equalsIgnoreCase(origin.getHost()) || port(uri) != port(origin)
                    || uri.getRawUserInfo() != null || uri.getRawPath().contains("@")
                    || uri.toString().length() > 8192) {
                throw new IllegalArgumentException();
            }
            HttpsURLConnection connection = opener.open(uri.toURL());
            try {
                connection.setInstanceFollowRedirects(false);
                connection.setUseCaches(false);
                connection.setConnectTimeout(5000);
                connection.setReadTimeout(8000);
                int status = connection.getResponseCode();
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null || location.isEmpty()) throw new IOException();
                    uri = uri.resolve(location);
                    continue;
                }
                if (status < 200 || status >= 300) throw new IOException();
                if (connection.getContentLengthLong() > MAX_BYTES) throw new IllegalArgumentException();
                try (InputStream stream = connection.getInputStream()) {
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    byte[] chunk = new byte[8192];
                    for (int count; (count = stream.read(chunk)) != -1; ) {
                        if (System.nanoTime() - start > 12_000_000_000L) throw new IOException();
                        if (output.size() + count > MAX_BYTES) throw new IllegalArgumentException();
                        output.write(chunk, 0, count);
                    }
                    return utf8(output.toByteArray());
                }
            } finally {
                connection.disconnect();
            }
        }
        throw new IOException();
    }

    private static String utf8(byte[] data) {
        try {
            return UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString();
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException();
        }
    }

    private static List<String> parseConfig(String contents) throws JSONException {
        String body = contents.trim();
        if (!LINK.matcher(body).find() && !body.startsWith("NAIVE_")
                && body.matches("[A-Za-z0-9+/_\\s-]+={0,2}")) {
            String encoded = body.replace('-', '+').replace('_', '/').replaceAll("\\s", "");
            body = utf8(Base64.getDecoder().decode(encoded)).trim();
        }
        if (body.startsWith("{")) {
            // Ignore listeners, executables and all other fields in downloaded configurations.
            JSONTokener json = new JSONTokener(body);
            Object proxy = new JSONObject(json).get("proxy");
            if (json.nextClean() != 0) throw new IllegalArgumentException();
            if (proxy instanceof JSONArray list && list.length() == 1) proxy = list.get(0);
            if (!(proxy instanceof String link)) throw new IllegalArgumentException();
            return Collections.singletonList(link);
        }
        if (body.startsWith("NAIVE_") || body.startsWith("#")) {
            String domain = null, user = null, password = null;
            for (String line : body.split("\\r?\\n")) {
                Matcher field = ENV.matcher(line);
                if (!field.matches()) continue;
                switch (field.group(1)) {
                    case "DOMAIN" -> domain = field.group(2);
                    case "USER" -> user = field.group(2);
                    case "PASSWORD" -> password = field.group(2);
                }
            }
            if (domain == null || user == null || password == null) throw new IllegalArgumentException();
            return Collections.singletonList("https://" + user + ":" + password + "@" + domain);
        }
        List<String> links = new ArrayList<>();
        for (String line : body.split("\\r?\\n")) {
            line = line.trim();
            if (line.isEmpty()) continue;
            if (links.size() == 256 || !LINK.matcher(line).find()) throw new IllegalArgumentException();
            links.add(line);
        }
        if (links.isEmpty()) throw new IllegalArgumentException();
        return links;
    }

    private static Entry node(String name, String link) throws IOException {
        String source = link.split("#", 2)[0];
        if (!LINK.matcher(source).find() || source.contains(",") || source.contains("\\")) {
            throw new IllegalArgumentException();
        }
        URI uri = URI.create(source);
        String authority = uri.getRawAuthority();
        if (authority == null || uri.getRawQuery() != null
                || !(uri.getRawPath().isEmpty() || uri.getRawPath().equals("/"))) {
            throw new IllegalArgumentException();
        }
        int at = authority.indexOf('@');
        int colon = authority.indexOf(':');
        if (colon < 1 || colon + 1 >= at || at != authority.lastIndexOf('@')) {
            throw new IllegalArgumentException();
        }
        String user = credential(authority.substring(0, colon), true);
        String password = credential(authority.substring(colon + 1, at), false);
        String address = authority.substring(at + 1);
        int separator = address.lastIndexOf(':');
        int end = separator > address.lastIndexOf(']') ? separator : address.length();
        String host = address.substring(0, end);
        if (!host.startsWith("[")) host = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES);
        host = host.toLowerCase(Locale.ROOT);
        URI server = URI.create("https://" + host + address.substring(end));
        if (server.getHost() == null || host.contains("%")) throw new IllegalArgumentException();
        String endpoint = host + ":" + port(server);
        String protocol = uri.getScheme().toLowerCase(Locale.ROOT).endsWith("quic") ? "quic" : "https";
        return new Entry(name, protocol + "://" + user + ":" + password + "@" + endpoint, endpoint);
    }

    private static String credential(String raw, boolean username) throws IOException {
        // Decode exactly once. A plus sign is literal in URI userinfo, unlike form data.
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] input = raw.getBytes(UTF_8);
        for (int i = 0; i < input.length; i++) {
            if (input[i] == '%') {
                bytes.write(Integer.parseInt(new String(input, i + 1, 2, UTF_8), 16));
                i += 2;
            } else {
                bytes.write(input[i]);
            }
        }
        String value = utf8(bytes.toByteArray());
        if (bytes.size() > (username ? 256 : 1024) || CONTROL.matcher(value).find()
                || (username && (value.trim().isEmpty() || value.contains(":")))) {
            throw new IllegalArgumentException();
        }
        return URLEncoder.encode(value, "UTF-8").replace("+", "%20").replace("*", "%2A").replace("%7E", "~");
    }
}
