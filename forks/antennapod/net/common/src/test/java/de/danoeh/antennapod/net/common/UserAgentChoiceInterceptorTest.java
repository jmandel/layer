package de.danoeh.antennapod.net.common;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class UserAgentChoiceInterceptorTest {
    private ServerSocket server;
    private final List<String> agents = Collections.synchronizedList(new ArrayList<>());

    @Before
    public void setUp() throws IOException {
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread t = new Thread(() -> {
            while (!server.isClosed()) {
                try (Socket s = server.accept()) {
                    serve(s);
                } catch (IOException ignored) {
                    // closed
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private void serve(Socket socket) throws IOException {
        BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                StandardCharsets.ISO_8859_1));
        String path = in.readLine().split(" ")[1];
        String ua = null;
        for (String line = in.readLine(); line != null && !line.isEmpty(); line = in.readLine()) {
            if (line.toLowerCase(Locale.ROOT).startsWith("user-agent:")) {
                ua = line.substring("user-agent:".length()).trim();
            }
        }
        agents.add(ua == null ? "<none>" : ua);
        String status = "200 OK";
        String type = "audio/mpeg";
        String extra = "";
        if (path.equals("/strict") && ua == null) {
            status = "403 Forbidden";
            type = "text/plain";
        } else if (path.equals("/html") && ua == null) {
            type = "text/html; charset=utf-8";
        } else if (path.equals("/redirect")) {
            status = "302 Found";
            extra = "Location: /strict\r\n";
        }
        String response = "HTTP/1.1 " + status + "\r\nContent-Type: " + type + "\r\n" + extra
                + "Content-Length: 2\r\nConnection: close\r\n\r\nok";
        OutputStream out = socket.getOutputStream();
        out.write(response.getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    @After
    public void tearDown() throws IOException {
        server.close();
    }

    private Response get(String mode, String path) throws IOException {
        OkHttpClient client = new OkHttpClient.Builder()
                .addInterceptor(new UserAgentInterceptor())
                .addInterceptor(new UserAgentChoiceInterceptor(() -> mode))
                .addNetworkInterceptor(new UserAgentChoiceInterceptor.Apply())
                .build();
        String url = "http://127.0.0.1:" + server.getLocalPort() + path;
        return client.newCall(new Request.Builder().url(url).build()).execute();
    }

    @Test
    public void autoSendsNoAgent() throws IOException {
        try (Response r = get("auto", "/ok")) {
            assertEquals(200, r.code());
        }
        assertEquals(List.of("<none>"), agents);
    }

    @Test
    public void autoRetriesWithAntennaPodAgentOnError() throws IOException {
        try (Response r = get("auto", "/strict")) {
            assertEquals(200, r.code());
        }
        assertEquals(List.of("<none>", UserAgentInterceptor.USER_AGENT), agents);
    }

    @Test
    public void autoRetriesOnHtml() throws IOException {
        try (Response r = get("auto", "/html")) {
            assertEquals("audio/mpeg", r.header("Content-Type"));
        }
        assertEquals(List.of("<none>", UserAgentInterceptor.USER_AGENT), agents);
    }

    @Test
    public void redirectsKeepTheChoice() throws IOException {
        try (Response r = get("auto", "/redirect")) {
            assertEquals(200, r.code());
        }
        assertEquals(List.of("<none>", "<none>", UserAgentInterceptor.USER_AGENT,
                UserAgentInterceptor.USER_AGENT), agents);
    }

    @Test
    public void noneDoesNotRetry() throws IOException {
        try (Response r = get("none", "/strict")) {
            assertEquals(403, r.code());
        }
        assertEquals(List.of("<none>"), agents);
    }

    @Test
    public void defaultAndBrowser() throws IOException {
        get("default", "/ok").close();
        get("browser", "/ok").close();
        assertEquals(List.of(UserAgentInterceptor.USER_AGENT, UserAgentChoiceInterceptor.BROWSER), agents);
    }

    @Test
    public void retryRule() {
        assertTrue(UserAgentChoiceInterceptor.shouldRetry(404, null));
        assertTrue(UserAgentChoiceInterceptor.shouldRetry(503, "text/plain"));
        assertTrue(UserAgentChoiceInterceptor.shouldRetry(200, "Text/HTML"));
        assertFalse(UserAgentChoiceInterceptor.shouldRetry(200, "audio/mpeg"));
        assertFalse(UserAgentChoiceInterceptor.shouldRetry(206, "application/octet-stream"));
        assertFalse(UserAgentChoiceInterceptor.shouldRetry(304, null));
    }
}
