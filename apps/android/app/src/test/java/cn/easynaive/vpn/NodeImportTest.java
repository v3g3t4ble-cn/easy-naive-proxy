package cn.easynaive.vpn;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import javax.net.ssl.HttpsURLConnection;

public class NodeImportTest {
    private static final String CONFIG = "https://config.example/nodes?token=secret";
    private static final String LINK = "https://a:b@one.example#一";
    private static final NodeImport.Opener OFFLINE = url -> {
        throw new AssertionError("直链或无效输入不能触发网络请求");
    };

    @Test public void directLinksNormalizeCredentialsAndOverrideLabels() throws Exception {
        for (String scheme : List.of("naive", "naive+https", "https", "quic", "NAIVE+QUIC")) {
            String protocol = scheme.endsWith("https") || scheme.equals("naive") ? "https" : "quic";
            String link = scheme + "://one%40two:pa%25ss%2Ctest+%252B@[::1]:8443/#旧 名称";
            NodeImport.Entry entry = NodeImport.load(" 山 ", link, OFFLINE).get(0);
            assertEquals("山", entry.name);
            assertEquals("[::1]:8443", entry.endpoint);
            assertEquals(protocol + "://one%40two:pa%25ss%2Ctest%2B%252B@[::1]:8443", entry.proxy);
        }
        assertEquals("https://a:b@one.example:443", NodeImport.load("A", LINK).get(0).proxy);
        assertEquals("xn--bcher-kva.example:443",
                NodeImport.load("A", "naive://a:b@Bücher.Example", OFFLINE).get(0).endpoint);
    }

    @Test public void invalidInputNeverDownloadsOrDisclosesCredentials() {
        for (String name : List.of("", "  ", "a\0b", "x".repeat(101))) {
            assertThrows(IllegalArgumentException.class, () -> NodeImport.load(name, CONFIG, OFFLINE));
        }
        for (String input : List.of("", "file:///private", "http://config.example/",
                "http://u:secret@host", "https://u:secret@host/path", "https://u:secret@host:65536",
                "https://u:secret@host:0", "https://u:secret@host?q=x", "https://u:@host",
                "https://u:secret@a,https://b", "https://user:secret@host\\path",
                "https://u:secret%GG@host", "https://u:secret%FF@host", "https://u:secret%0A@host",
                "https://u%3Ax:secret@host", "quic://host", "naive+https://host",
                "https://host/path@other", "{\"proxy\":\"" + LINK + "\"}",
                "NAIVE_DOMAIN=one.example\nNAIVE_USER=a\nNAIVE_PASSWORD=secret",
                Base64.getEncoder().encodeToString(LINK.getBytes(UTF_8)), LINK + "\n" + LINK,
                CONFIG + "a".repeat(8192))) {
            Exception failure = assertThrows(IllegalArgumentException.class,
                    () -> NodeImport.load("A", input, OFFLINE));
            assertRedacted(failure);
        }
    }

    @Test public void acceptsOneProxyAndIgnoresListenersAndOtherSettings() throws Exception {
        for (String value : List.of("\"" + LINK + "\"", "[\"" + LINK + "\"]")) {
            String json = "{\"listen\":\"socks://0.0.0.0:6666\",\"proxy\":" + value + "}";
            NodeImport.Entry node = subscription("自定义", json).get(0);
            assertEquals("自定义", node.name);
            assertEquals("https://a:b@one.example:443", node.proxy);
        }
        String env = "# config\r\nNAIVE_DOMAIN=env.example\r\nNAIVE_USER=u\r\nNAIVE_PASSWORD=p~\r\nNAIVE_IMAGE=no";
        assertEquals("https://u:p~@env.example:443", subscription("A", env).get(0).proxy);
    }

    @Test public void importsPlainAndBase64Utf8ListsWithBoundedNames() throws Exception {
        String body = LINK + "\r\n\nnaive+quic://u:p@two.example:444#二";
        String name = "🍊".repeat(100);
        for (String contents : List.of(body, Base64.getMimeEncoder(16, new byte[]{'\n'}).encodeToString(body.getBytes(UTF_8)),
                Base64.getUrlEncoder().withoutPadding().encodeToString(body.getBytes(UTF_8)))) {
            List<NodeImport.Entry> nodes = subscription(name, contents);
            assertEquals(2, nodes.size());
            assertEquals("🍊".repeat(98) + " 1", nodes.get(0).name);
            assertEquals("🍊".repeat(98) + " 2", nodes.get(1).name);
            assertEquals("https://a:b@one.example:443", nodes.get(0).proxy);
            assertEquals("quic://u:p@two.example:444", nodes.get(1).proxy);
        }
    }

    @Test public void rejectsNestedUrlsMalformedListsAndOverLimitResponses() {
        for (String body : List.of("", CONFIG, "{\"proxy\":\"" + CONFIG + "\"}",
                "{\"proxy\":[\"a\",\"b\"]}", "{\"proxy\":\"secret", "NAIVE_PASSWORD=secret",
                LINK + "\ninvalid", (LINK + "\n").repeat(257), LINK + "x".repeat(512 * 1024),
                "http://u:secret@host", "/w==")) {
            assertRedacted(assertThrows(IllegalArgumentException.class, () -> subscription("A", body)));
        }
    }

    @Test public void followsOnlyBoundedSameOriginHttpsRedirects() throws Exception {
        List<String> requests = new ArrayList<>();
        List<NodeImport.Entry> entries = NodeImport.load("A", CONFIG, url -> {
            requests.add(url.toString());
            return new Response(url, requests.size() == 1 ? "/new" : null, LINK);
        });
        assertEquals(List.of(CONFIG, "https://config.example/new"), requests);
        assertEquals("one.example:443", entries.get(0).endpoint);
        for (String location : List.of("http://config.example", "//other.example", "https://config.example:81",
                "https://u:secret@config.example/", "file:///secret", "https://config.example/path@other")) {
            requests.clear();
            assertRedacted(assertThrows(IllegalArgumentException.class, () -> NodeImport.load("A", CONFIG, url -> {
                requests.add(url.toString());
                return new Response(url, location, LINK);
            })));
            assertEquals(List.of(CONFIG), requests);
        }
        requests.clear();
        assertThrows(IOException.class, () -> NodeImport.load("A", CONFIG, url -> {
            requests.add(url.toString());
            return new Response(url, "/loop", "");
        }));
        assertEquals(4, requests.size());
    }

    @Test public void networkErrorsDoNotExposeSubscriptionTokens() {
        assertRedacted(assertThrows(IOException.class, () -> NodeImport.load("A", CONFIG, url -> {
            throw new IOException(url.toString());
        })));
    }

    private static List<NodeImport.Entry> subscription(String name, String body) throws IOException {
        List<String> requests = new ArrayList<>();
        try {
            return NodeImport.load(name, CONFIG, url -> {
                requests.add(url.toString());
                return new Response(url, null, body);
            });
        } finally {
            assertEquals(List.of(CONFIG), requests);
        }
    }

    private static void assertRedacted(Exception failure) {
        assertFalse(failure.toString().contains("secret"));
        assertNull(failure.getCause());
    }

    private static final class Response extends HttpsURLConnection {
        private final String location;
        private final String body;

        Response(URL url, String location, String body) {
            super(url);
            this.location = location;
            this.body = body;
        }

        @Override public int getResponseCode() {
            assertFalse(getInstanceFollowRedirects());
            assertFalse(getUseCaches());
            return location == null ? 200 : 302;
        }

        @Override public String getHeaderField(String field) { return "Location".equals(field) ? location : null; }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(body.getBytes(UTF_8)); }
        @Override public void connect() {}
        @Override public void disconnect() {}
        @Override public boolean usingProxy() { return false; }
        @Override public String getCipherSuite() { return null; }
        @Override public Certificate[] getLocalCertificates() { return null; }
        @Override public Certificate[] getServerCertificates() { return null; }
    }
}
