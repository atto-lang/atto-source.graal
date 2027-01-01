package dev.oreslang.runtime;

import dev.oreslang.compiler.HttpRootAotCompiler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/** One Atto proxy, run by the evaluator and by the direct compiler, against an origin that misbehaves on request. */
@Timeout(90)
final class HttpProxyGuestTest {
    enum Engine { EVALUATED, COMPILED }

    private static final String POLICY = """
            define pub module policy as
              pub fnc media(String target): String {
                if target.ends_with(".json") do return "application/json"; fi
                return "text/plain";
              }
            end
            """;
    /** ORIGIN is granted, DENIED is configured but not granted. */
    private static final String PROXY = """
            import namespace http as client from std.http;
            import module policy from "./policy.atto";

            define actor Worker as
              state { let int seen = 0; }
              susp receive(ActorMail<String> mail): void using state.read, state.write {
                val request = http.claim(mail.value);
                val target = request.target;
                val int seen = self.handle_state(critical-write |s| -> { set s.seen <- s.seen + 1; return s.seen; });
                if request.method eq "CONNECT" do
                  val done = trap! await request.tunnel(target, 3000);
                  if done.is_err() && request.can_respond do
                    await request.respond(502, "text/plain", "no tunnel");
                  fi
                  return;
                fi
                if target.starts_with("/bytes/") do
                  val opened = trap! await client.request("GET", "http://ORIGIN" + target, Array.of(Tuple.of("X-From", "atto")));
                  if opened.is_err() do
                    await request.respond(502, "text/plain", "no origin");
                    return;
                  fi
                  val response = (take! opened).unwrap();
                  val body = response.take_body();
                  val copied = new Array<int>();
                  let int total = 0;
                  loop {
                    val Array<int> chunk = await body.read_chunk(1000);
                    if chunk.size == 0 do break; fi
                    for (const value of chunk) {
                      if value == 10 do continue; fi
                      copied.add(value);
                      set total <- total + 1;
                    }
                  }
                  await body.close();
                  await response.close();
                  request.set_header("X-Total", to_string(total));
                  await request.respond_bytes(200, policy.media(target), borrow! copied);
                  return;
                elif target.starts_with("/relay/") do
                  val opened = trap! await client.request("GET", "http://ORIGIN" + target, Array.of(Tuple.of("X-From", "atto")));
                  if opened.is_err() do
                    await request.respond(502, "text/plain", "no origin");
                    return;
                  fi
                  val response = (take! opened).unwrap();
                  val body = response.take_body();
                  val sent = trap! await request.relay(203, policy.media(target), take! body, 1000);
                  await response.close();
                  if sent.is_err() && request.can_respond do
                    await request.respond(502, "text/plain", "too large");
                  fi
                  return;
                fi
                let String origin = "http://ORIGIN";
                if target eq "/denied" do set origin <- "http://DENIED"; fi
                val headers = Array.of(Tuple.of("X-Replaced", "by guest"), Tuple.of("X-Removed", ""), Tuple.of("X-Added", "1"));
                val opened = trap! await client.forward(borrow! request, request.method, origin + target, headers, 2000);
                if opened.is_err() do
                  await request.respond(502, "text/plain", "origin unavailable");
                  return;
                fi
                val response = (take! opened).unwrap();
                request.set_header("Via", "1.1 atto");
                val sent = trap! await request.relay_response(take! response, 300000);
                if sent.is_err() && request.can_respond do
                  await request.respond(502, "text/plain", "origin failed");
                fi
                return;
              }
            end

            pub susp fnc main(): void {
              val granted = client.configure_pool("http://ORIGIN", 2, 16, 30000, 600000, 5000);
              val other = client.configure_pool("http://DENIED", 2, 16, 30000, 600000, 5000);
              val invalid = client.configure_pool("http://ORIGIN", 0, 16, 30000, 600000, 5000);
              if granted.is_err() || other.is_err() || !invalid.is_err() do
                stdio.log("unexpected pool configuration result");
                return;
              fi
              val server = http.listen_proxy("127.0.0.1", 0, 64, 4096, 10000);
              val handler = http.handler("Worker").pooled(8);
              stdio.println(server.port);
              loop {
                val request = await server.accept();
                handler.dispatch(take! request);
              }
            }
            """;

    /** A server that gives every accepted socket to a script on its own thread. */
    private static final class Peer implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0, 64, InetAddress.getLoopbackAddress());
        final List<String> heads = new CopyOnWriteArrayList<>();
        final List<Integer> connections = new CopyOnWriteArrayList<>();
        final CountDownLatch broken = new CountDownLatch(1);

        Peer(Consumer<Socket> script) throws IOException {
            Thread.ofVirtual().start(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket socket = server.accept();
                        connections.add(socket.getPort());
                        Thread.ofVirtual().start(() -> { try (socket) { script.accept(socket); } catch (IOException ignored) { } });
                    } catch (IOException closed) { return; }
                }
            });
        }
        String address() { return "127.0.0.1:" + server.getLocalPort(); }
        @Override public void close() throws IOException { server.close(); }
    }

    private record Answer(int status, String head, byte[] body, boolean complete) {
        String text() { return new String(body, StandardCharsets.ISO_8859_1); }
    }

    @TempDir Path root;
    private Peer origin, denied, echo;
    private Process proxy;
    private int port;

    private void start(Engine engine) throws Exception {
        origin = new Peer(this::answer);
        denied = new Peer(socket -> { });
        // Answers only after the client has finished sending.
        echo = new Peer(socket -> {
            try {
                byte[] all = socket.getInputStream().readAllBytes();
                socket.getOutputStream().write(("got " + all.length + ":").getBytes(StandardCharsets.ISO_8859_1));
                socket.getOutputStream().write(all);
            } catch (IOException ignored) { echo.broken.countDown(); }
        });
        Path entry = root.resolve("main.atto");
        Files.writeString(root.resolve("policy.atto"), POLICY);
        Files.writeString(entry, PROXY.replace("ORIGIN", origin.address()).replace("DENIED", denied.address()));
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-cp"));
        if (engine == Engine.COMPILED) {
            Path classes = root.resolve("classes");
            var generated = HttpRootAotCompiler.compile(entry, Map.of(), classes);
            for (String java : generated.javaSources().values()) {
                assertFalse(java.contains("OresEvalRootNode"));
                assertFalse(java.contains("Parser"));
            }
            command.addAll(List.of(classes + File.pathSeparator + System.getProperty("java.class.path"),
                    generated.binaryName(), "--allow-net-listen=127.0.0.1:0",
                    "--allow-net-connect=" + origin.address(), "--allow-net-connect=" + echo.address()));
        } else command.addAll(List.of(System.getProperty("java.class.path"), "dev.oreslang.launcher.OresMain",
                "--allow-net=127.0.0.1:0," + origin.address() + "," + echo.address(), entry.toString()));
        proxy = new ProcessBuilder(command).redirectError(root.resolve("stderr").toFile()).start();
        var lines = new BufferedReader(new InputStreamReader(proxy.getInputStream()));
        String line = lines.readLine();
        assertNotNull(line, () -> { try { return Files.readString(root.resolve("stderr")); } catch (IOException e) { return e.toString(); } });
        port = Integer.parseInt(line);
    }

    @AfterEach void stop() throws Exception {
        if (proxy != null) proxy.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
        for (Peer peer : Arrays.asList(origin, denied, echo)) if (peer != null) peer.close();
    }

    private void answer(Socket socket) {
        try {
            InputStream in = socket.getInputStream();
            var out = socket.getOutputStream();
            while (true) {
                String head = head(in);
                origin.heads.add(head);
                String path = head.split(" ")[1];
                byte[] body = in.readNBytes(length(head));
                String reply = switch (path) {
                    case "/headers" -> "HTTP/1.1 418 Teapot\r\nSet-Cookie: one=1\r\nSet-Cookie: two=2\r\nConnection: X-Hop\r\n"
                            + "X-Hop: 1\r\nKeep-Alive: timeout=5\r\nVia: origin\r\nETag: \"e\"\r\nContent-Length: 2\r\n\r\nhi";
                    case "/echo" -> "HTTP/1.1 200 OK\r\nContent-Length: " + body.length + "\r\n\r\n" + new String(body, StandardCharsets.ISO_8859_1);
                    case "/truncated" -> "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nonly this";
                    case "/truncated-chunks" -> "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n";
                    case "/declared-large" -> "HTTP/1.1 200 OK\r\nContent-Length: 300001\r\n\r\nx";
                    case "/chunked-large" -> "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
                            + ("1000\r\n" + "y".repeat(4096) + "\r\n").repeat(80) + "0\r\n\r\n";
                    case "/relay/small.json", "/bytes/small" -> "HTTP/1.1 200 OK\r\nX-Ignored: 1\r\nTransfer-Encoding: chunked\r\n\r\n"
                            + "6\r\n{\"a\":\n\r\n2;x=y\r\n1}\r\n0\r\nTrailer-Field: 1\r\n\r\n";
                    case "/relay/large" -> "HTTP/1.1 200 OK\r\nContent-Length: 1001\r\n\r\n" + "z".repeat(1001);
                    case "/drop", "/endless" -> "";
                    default -> "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n";
                };
                out.write(reply.getBytes(StandardCharsets.ISO_8859_1));
                if (path.equals("/endless")) {
                    out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
                    try { while (true) { out.write("1\r\n.\r\n".getBytes(StandardCharsets.ISO_8859_1)); Thread.sleep(5); } }
                    catch (IOException gone) { origin.broken.countDown(); return; }
                }
                if (path.startsWith("/truncated") || path.equals("/drop") || path.equals("/declared-large")) return;
            }
        } catch (IOException | InterruptedException ended) { /* The proxy closed its connection. */ }
    }

    private static String head(InputStream in) throws IOException {
        StringBuilder head = new StringBuilder();
        while (head.length() < 4 || !head.substring(head.length() - 4).equals("\r\n\r\n")) {
            int next = in.read();
            if (next < 0) throw new EOFException("ended after: " + head);
            head.append((char) next);
        }
        return head.toString();
    }
    private static String field(String head, String name) {
        for (String line : head.split("\r\n"))
            if (line.regionMatches(true, 0, name + ":", 0, name.length() + 1)) return line.substring(name.length() + 1).strip();
        return null;
    }
    private static int length(String head) {
        String declared = field(head, "Content-Length");
        return declared == null ? 0 : Integer.parseInt(declared);
    }
    private Socket connect() throws IOException {
        Socket socket = new Socket(InetAddress.getLoopbackAddress(), port);
        socket.setSoTimeout(15_000);
        return socket;
    }
    private Answer get(String path) throws IOException { return ask(path, "", ""); }
    private Answer ask(String path, String headers, String body) throws IOException {
        try (Socket socket = connect()) {
            socket.getOutputStream().write(((body.isEmpty() ? "GET " : "POST ") + path + " HTTP/1.1\r\nHost: test\r\n" + headers
                    + (body.isEmpty() ? "" : "Content-Length: " + body.length() + "\r\n") + "\r\n" + body).getBytes(StandardCharsets.ISO_8859_1));
            return read(socket.getInputStream());
        }
    }
    private static Answer read(InputStream in) throws IOException {
        String head = head(in);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        boolean complete = true;
        try {
            if (field(head, "Content-Length") != null) {
                int expected = length(head);
                body.write(in.readNBytes(expected));
                complete = body.size() == expected;
            } else while (true) {
                StringBuilder size = new StringBuilder();
                while (size.indexOf("\r\n") < 0) {
                    int next = in.read();
                    if (next < 0) throw new EOFException();
                    size.append((char) next);
                }
                int count = Integer.parseInt(size.toString().strip(), 16);
                body.write(in.readNBytes(count));
                if (in.readNBytes(2).length != 2) throw new EOFException();
                if (count == 0) break;
            }
        } catch (IOException cut) { complete = false; }
        return new Answer(Integer.parseInt(head.split(" ")[1]), head, body.toByteArray(), complete);
    }

    @ParameterizedTest @EnumSource(Engine.class)
    void headersBodiesAndConnectionReuse(Engine engine) throws Exception {
        start(engine);
        Answer answer = ask("/headers", "X-Kept: a\r\nX-Kept: b\r\nx-replaced: by client\r\nX-Removed: 1\r\n"
                + "Connection: X-Private\r\nX-Private: 1\r\nProxy-Authorization: secret\r\nTE: trailers\r\n", "");
        assertEquals(418, answer.status);
        assertEquals("hi", answer.text());
        assertTrue(answer.head.contains("Set-Cookie: one=1\r\n") && answer.head.contains("Set-Cookie: two=2\r\n"), answer.head);
        assertEquals("1.1 atto", field(answer.head, "Via"), "a name the guest set replaces the origin's");
        assertEquals("\"e\"", field(answer.head, "ETag"));
        assertNull(field(answer.head, "X-Hop"));
        assertNull(field(answer.head, "Keep-Alive"));
        String seen = origin.heads.getFirst();
        assertTrue(seen.contains("X-Kept: a\r\n") && seen.contains("X-Kept: b\r\n"), seen);
        assertEquals("by guest", field(seen, "X-Replaced"));
        assertEquals("1", field(seen, "X-Added"));
        assertEquals(origin.address(), field(seen, "Host"));
        for (String gone : List.of("X-Removed", "X-Private", "Proxy-Authorization", "TE", "Connection"))
            assertNull(field(seen, gone), seen);

        assertEquals("posted", ask("/echo", "", "posted").text());
        Answer relayed = get("/relay/small.json");
        assertEquals(203, relayed.status);
        assertEquals("application/json", field(relayed.head, "Content-Type"));
        assertNull(field(relayed.head, "X-Ignored"), "plain relay sends no origin header");
        assertEquals("{\"a\":\n1}", relayed.text());
        Answer copied = get("/bytes/small");
        assertEquals("{\"a\":1}", copied.text());
        assertEquals("7", field(copied.head, "X-Total"));
        assertEquals(1, origin.connections.size(), "sequential requests share one origin connection");
    }

    @ParameterizedTest @EnumSource(Engine.class)
    void failuresAndLimitsNeverLookComplete(Engine engine) throws Exception {
        start(engine);
        for (String path : List.of("/truncated", "/truncated-chunks", "/chunked-large")) {
            Answer cut = get(path);
            // Seen before the response started, the failure is a 502 from the guest.
            assertTrue(!cut.complete || cut.status == 502, path);
        }
        Answer large = get("/declared-large");
        assertEquals(502, large.status, "a declared length over the limit fails before the response starts");
        assertEquals("origin failed", large.text());
        assertEquals("too large", get("/relay/large").text());
        assertEquals("origin unavailable", get("/drop").text());
        int asked = origin.heads.size();
        assertEquals("origin unavailable", ask("/echo", "", "p".repeat(2001)).text(), "over the forward limit");
        assertEquals(asked, origin.heads.size(), "nothing of it reached the origin");
        assertEquals("origin unavailable", get("/denied").text());
        assertEquals(List.of(), denied.connections, "no connection without a grant");
        assertEquals("still here", ask("/echo", "", "still here").text());
    }

    @ParameterizedTest @EnumSource(Engine.class)
    void clientDisconnectReleasesTheOrigin(Engine engine) throws Exception {
        start(engine);
        try (Socket socket = connect()) {
            socket.getOutputStream().write("GET /endless HTTP/1.1\r\nHost: test\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            assertTrue(head(socket.getInputStream()).startsWith("HTTP/1.1 200"));
            socket.setSoLinger(true, 0);
        }
        assertTrue(origin.broken.await(10, TimeUnit.SECONDS));
        // Both pooled connections are free again.
        for (int i = 0; i < 6; i++) assertEquals("ok", ask("/echo", "", "ok").text());
    }

    @ParameterizedTest @EnumSource(Engine.class)
    void tunnelHalfClosesAndNeedsAGrant(Engine engine) throws Exception {
        start(engine);
        String payload = "t".repeat(200_000);
        try (Socket socket = connect()) {
            // The first payload bytes arrive together with the request.
            socket.getOutputStream().write(("CONNECT " + echo.address() + " HTTP/1.1\r\nHost: " + echo.address()
                    + "\r\n\r\n" + payload).getBytes(StandardCharsets.ISO_8859_1));
            String head = head(socket.getInputStream());
            assertTrue(head.startsWith("HTTP/1.1 200"), head);
            assertNull(field(head, "Content-Length"));
            socket.shutdownOutput();
            assertEquals("got 200000:" + payload,
                    new String(socket.getInputStream().readAllBytes(), StandardCharsets.ISO_8859_1));
        }
        try (Socket socket = connect()) {
            socket.getOutputStream().write(("CONNECT " + denied.address() + " HTTP/1.1\r\nHost: " + denied.address()
                    + "\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            assertEquals("no tunnel", read(socket.getInputStream()).text());
        }
        assertEquals(List.of(), denied.connections);
    }
}
