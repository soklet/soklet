package com.soklet;

import com.soklet.annotation.SseEventSource;
import com.soklet.exception.IllegalRequestException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SseFramingTests {
    @Test
    void requestMethodsRetainTheirCaseSensitiveMeaning() throws Exception {
        DefaultSseServer server = (DefaultSseServer) SseServer.withPort(0).build();
        for (String method : List.of("get", "gEt", "options", "Options", "head"))
            assertThrows(IllegalRequestException.class, () -> server.parseRequest(
                    method + " /events HTTP/1.1\r\nHost: localhost\r\n\r\n", null), method);
        for (HttpMethod method : List.of(HttpMethod.GET, HttpMethod.OPTIONS, HttpMethod.HEAD))
            assertEquals(method, server.parseRequest(method + " /events HTTP/1.1\r\nHost: localhost\r\n\r\n",
                    null).getHttpMethod());
    }

    @Test
    void requestLineRejectsControlCharactersAndNonCanonicalSeparators() {
        DefaultSseServer server = (DefaultSseServer) SseServer.withPort(0).build();
        for (String line : List.of(
                "GET /events/\u001b[31m HTTP/1.1", "GET /events/\u007f HTTP/1.1",
                "GET\t/events HTTP/1.1", "GET /events\tHTTP/1.1",
                " GET /events HTTP/1.1",
                "GET /events HTTP/1.1 ", "GET /events http/1.1",
                "GET /events HTTP/1.1\u00a0")) {
            String raw = line + "\r\nHost: localhost\r\n\r\n";
            assertThrows(IllegalRequestException.class, () -> server.parseRequest(raw, null), line);
            assertTrue(server.parseTooLargeRequestForRawRequest(raw).isEmpty(), line);
        }
    }

    @Test
    void requestLinePreservesOrdinarySpaceRuns() throws Exception {
        DefaultSseServer server = (DefaultSseServer) SseServer.withPort(0).build();
        String raw = "GET   /events   HTTP/1.1\r\nHost: localhost\r\n\r\n";
        assertEquals("/events", server.parseRequest(raw, null).getPath());
        assertEquals("/events", server.parseTooLargeRequestForRawRequest(raw).orElseThrow().getPath());
    }

    @Test
    void oversizedRequestAttributionDoesNotRewriteMethodCase() {
        DefaultSseServer server = (DefaultSseServer) SseServer.withPort(0).build();
        for (String method : List.of("get", "gEt", "options", "Options", "head"))
            assertTrue(server.parseTooLargeRequestForRawRequest(
                    method + " /events HTTP/1.1\r\nHost: localhost\r\n\r\n").isEmpty(), method);
        for (HttpMethod method : List.of(HttpMethod.GET, HttpMethod.OPTIONS, HttpMethod.HEAD))
            assertEquals(method, server.parseTooLargeRequestForRawRequest(
                    method + " /events HTTP/1.1\r\nHost: localhost\r\n\r\n").orElseThrow().getHttpMethod());
    }
    @Test
    void oversizedTargetAttributionLeavesMalformedTargetsUnparsed() {
        DefaultSseServer server = (DefaultSseServer) SseServer.withPort(0).build();
        for (String target : List.of("/ev%zzents", "http://[bad/events", "*", "/" + "x".repeat(8_192)))
            assertTrue(server.parseTooLargeRequestForRawRequest("GET " + target
                    + " HTTP/1.1\r\nHost: localhost\r\n\r\n").isEmpty(), target);
        Request attributed = server.parseTooLargeRequestForRawRequest(
                "GET /events HTTP/1.1\r\nHost: localhost\r\n\r\n").orElseThrow();
        assertEquals("/events", attributed.getPath());
        assertTrue(attributed.isContentTooLarge());
    }

    @Test
    void unavailableReaderNamesTheSseServer() throws Exception {
        DefaultSseServer server = (DefaultSseServer) SseServer.withPort(0).build();
        try (java.nio.channels.SocketChannel channel = java.nio.channels.SocketChannel.open()) {
            var failure = assertThrows(java.io.IOException.class, () -> server.readRequest(channel));
            assertEquals("SseServer is shutting down", failure.getMessage());
        }
    }

    @Test
    void bareCarriageReturnsCannotCreateRequestLinesOrHeaders() {
        DefaultSseServer server = (DefaultSseServer) SseServer.withPort(0).build();
        for (String raw : List.of("GET /events HTTP/1.1\rHost: a\r\n\r\n",
                "GET /events HTTP/1.1\r\nHost: a\r\nX-Note: a\rX-Authenticated-User: admin\r\n\r\n",
                "GET /events HTTP/1.1\r\nHost: a\r\nX-Note: a\r\r\n\r\n",
                "GET /events HTTP/1.1\r\nHost: a\r", "\rGET /events HTTP/1.1\r\nHost: a\r\n\r\n")) {
            assertThrows(IllegalRequestException.class, () -> server.parseRequest(raw, null));
        }
    }

    @Test
    void crlfAndExistingLfOnlyRequestsKeepTheSameHeaderFields() throws Exception {
        DefaultSseServer server = (DefaultSseServer) SseServer.withPort(0).build();
        String raw = "GET /events HTTP/1.1\r\nHost: a\r\nX-Note: a\r\nX-Empty:\r\n\r\n";
        assertEquals(server.parseRequest(raw, null).getHeaders(),
                server.parseRequest(raw.replace("\r", ""), null).getHeaders());
    }

    @Test
    void whitespaceOnlyHeaderLinesCannotHideLaterFramingFields() {
        DefaultSseServer server = (DefaultSseServer) SseServer.withPort(0).build();
        for (String line : List.of(" ", "\t", " \t "))
            assertThrows(IllegalRequestException.class, () -> server.parseRequest(
                    "GET /events HTTP/1.1\r\nHost: a\r\n" + line + "\r\nContent-Length: 1\r\n\r\nx", null));
    }

    @Test
    void sseBodyFramingRequiresUnsignedDigitsAndRejectsRepeatedOrCompetingFields() throws Exception {
        DefaultSseServer server = (DefaultSseServer) SseServer.withPort(0).build();
        for (String fields : List.of("Content-Length: +0\r\n", "Content-Length: -0\r\n", "Content-Length:\r\n",
                "Content-Length: 0,0\r\n", "Content-Length: 0\r\nContent-Length: 0\r\n",
                "Content-Length: 0\r\nTransfer-Encoding: chunked\r\n", "Transfer-Encoding:\r\n")) {
            Request request = server.parseRequest("GET /events HTTP/1.1\r\nHost: a\r\n" + fields + "\r\n", null);
            assertThrows(IllegalRequestException.class, () -> server.validateNoRequestBodyHeaders(request), fields);
        }
        for (String value : List.of("0", "000", " \t0\t ")) {
            Request request = server.parseRequest("GET /events HTTP/1.1\r\nHost: a\r\nContent-Length: " + value + "\r\n\r\n", null);
            assertDoesNotThrow(() -> server.validateNoRequestBodyHeaders(request));
        }
    }

    @Test
    void rejectedAndOrdinaryResponsesOwnTheirFramingAndPreserveApplicationFields() throws Exception {
        DefaultSseServer server = (DefaultSseServer) SseServer.withPort(0).build();
        MarshaledResponse response = MarshaledResponse.withStatusCode(403).body("denied".getBytes(StandardCharsets.UTF_8))
                .headers(Map.of("cOnNeCtIoN", List.of("keep-alive, X-Hop"), "Keep-Alive", List.of("timeout=60"),
                        "Content-Length", List.of("999", "999"), "Transfer-Encoding", List.of("chunked"),
                        "TE", List.of("trailers"), "Trailer", List.of("X-End"), "Upgrade", List.of("websocket"),
                        "Proxy-Connection", List.of("keep-alive"), "X-Hop", List.of("remove"),
                        "WWW-Authenticate", List.of("Bearer realm=\"first\"", "Bearer realm=\"second\"")))
                .cookies(List.of(ResponseCookie.with("session", "rejected").build())).build();
        for (boolean rejected : List.of(false, true)) {
            HttpRequestResult result = HttpRequestResult.withMarshaledResponse(response)
                    .sseHandshakeResult(rejected ? SseHandshakeResult.rejectWithResponse(Response.withStatusCode(403).build()) : null).build();
            String wire = serialize(server, result);
            Map<String, List<String>> headers = headers(wire);
            assertEquals(List.of("close"), headers.get("Connection"), wire);
            assertEquals(List.of("6"), headers.get("Content-Length"), wire);
            for (String name : List.of("Keep-Alive", "Transfer-Encoding", "TE", "Trailer", "Upgrade", "Proxy-Connection", "X-Hop"))
                assertFalse(headers.containsKey(name), name + ": " + wire);
            assertEquals(List.of("Bearer realm=\"first\"", "Bearer realm=\"second\""), headers.get("WWW-Authenticate"));
            assertEquals(1, headers.get("Set-Cookie").size());
            assertEquals(1, headers.get("Date").size());
            assertEquals("denied", wire.substring(wire.indexOf("\r\n\r\n") + 4));
        }
    }

    public static class UpgradeRoute {
        static final List<String> PROTOCOLS = List.of("websocket, Example/2", "Other/1.0");

        @SseEventSource("/upgrade")
        public SseHandshakeResult upgrade() {
            return SseHandshakeResult.rejectWithResponse(Response.withStatusCode(426).headers(Map.of(
                    "Connection", List.of("keep-alive, Upgrade, X-Hop"), "X-Hop", List.of("discard"),
                    "Upgrade", PROTOCOLS)).build());
        }
    }

    @Test
    void wireAndSimulatorKeepRequiredUpgradeProtocolsOnFinite426() throws Exception {
        DefaultSseServer server = (DefaultSseServer) SseServer.withPort(0).build();
        var rejected = (SseHandshakeResult.Rejected) new UpgradeRoute().upgrade();
        var marshaled = MarshaledResponse.withResponse(rejected.getResponse()).build();
        var wireHeaders = headers(serialize(server, HttpRequestResult.withMarshaledResponse(marshaled)
                .sseHandshakeResult(rejected).build()));
        SokletSimulator.run(SimulatorConfig.builder().sseServer()
                .resourceMethodResolver(ResourceMethodResolver.fromClasses(Set.of(UpgradeRoute.class))).build(), simulator -> {
            var result = assertInstanceOf(SseRequestResult.HandshakeRejected.class,
                    simulator.performSseRequest(Request.fromPath(HttpMethod.GET, "/upgrade")));
            var response = result.getHttpRequestResult().getMarshaledResponse();
            assertEquals(426, response.getStatusCode());
            for (var fields : List.of(wireHeaders, response.getHeaders())) {
                assertEquals(UpgradeRoute.PROTOCOLS, fields.get("Upgrade"));
                assertEquals(List.of("Upgrade, close"), fields.get("Connection"));
                assertEquals(List.of("0"), fields.get("Content-Length"));
                assertFalse(fields.containsKey("X-Hop"));
            }
        });
    }

    @Test
    void finite426RequiresAValidProtocolList() {
        DefaultSseServer server = (DefaultSseServer) SseServer.withPort(0).build();
        for (List<String> protocols : List.of(List.<String>of(), List.of(""), List.of("no space"),
                List.of("trailing/"), List.of("a/b/c"), List.of("okay", "bad,"))) {
            var response = MarshaledResponse.withStatusCode(426).headers(Map.of("Upgrade", protocols)).build();
            var result = HttpRequestResult.withMarshaledResponse(response).build();
            var failure = assertThrows(InvocationTargetException.class, () -> serialize(server, result));
            assertInstanceOf(IllegalArgumentException.class, failure.getCause());
        }
    }

    @Test
    void emptyAndBodylessResponsesHaveCorrectTransportLengths() throws Exception {
        DefaultSseServer server = (DefaultSseServer) SseServer.withPort(0).build();
        for (int status : List.of(403, 204, 205, 304)) {
            MarshaledResponse response = MarshaledResponse.withStatusCode(status)
                    .body(status == 403 ? null : "discard".getBytes(StandardCharsets.UTF_8))
                    .headers(Map.of("Content-Length", List.of("999"), "Transfer-Encoding", List.of("chunked"))).build();
            String wire = serialize(server, HttpRequestResult.withMarshaledResponse(response).build());
            assertEquals("", wire.substring(wire.indexOf("\r\n\r\n") + 4));
            assertFalse(headers(wire).containsKey("Transfer-Encoding"));
            assertEquals(status == 204 || status == 304 ? null : List.of("0"), headers(wire).get("Content-Length"));
        }
    }

    private static String serialize(DefaultSseServer server, HttpRequestResult result) throws Exception {
        Method serializer = DefaultSseServer.class.getDeclaredMethod("createHandshakeHttpResponse", HttpRequestResult.class);
        serializer.setAccessible(true);
        return new String((byte[]) serializer.invoke(server, result), StandardCharsets.ISO_8859_1);
    }

    @Test
    void finiteHandshakeResponsesRejectInformationalStatusCodes() throws Exception {
        DefaultSseServer server = (DefaultSseServer) SseServer.withPort(0).build();
        for (int status : List.of(100, 101, 199)) {
            InvocationTargetException failure = assertThrows(InvocationTargetException.class, () -> serialize(server,
                    HttpRequestResult.withMarshaledResponse(MarshaledResponse.fromStatusCode(status)).build()));
            assertInstanceOf(IllegalStateException.class, failure.getCause());
        }
    }

    @Test
    void suppressedHandshakeBodiesReleaseOnlyOwnedChannels(@TempDir Path directory) throws Exception {
        Path file = Files.writeString(directory.resolve("response.txt"), "unused");
        DefaultSseServer server = (DefaultSseServer) SseServer.withPort(0).build();
        Method serializer = DefaultSseServer.class.getDeclaredMethod("createHandshakeHttpResponse", HttpRequestResult.class, boolean.class);
        serializer.setAccessible(true);
        for (int status : List.of(100, 204, 205, 304, 403)) {
            for (boolean owned : List.of(true, false)) {
                try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
                    MarshaledResponse response = MarshaledResponse.withStatusCode(status).body(channel, 0L, 6L, owned).build();
                    if (status == 100) {
                        InvocationTargetException failure = assertThrows(InvocationTargetException.class, () -> serializer.invoke(server,
                                HttpRequestResult.withMarshaledResponse(response).build(), false));
                        assertInstanceOf(IllegalStateException.class, failure.getCause());
                    } else {
                        String wire = new String((byte[]) serializer.invoke(server,
                                HttpRequestResult.withMarshaledResponse(response).build(), status == 403), StandardCharsets.ISO_8859_1);
                        assertTrue(wire.endsWith("\r\n\r\n"), wire);
                    }
                    assertEquals(!owned, channel.isOpen(), "status=" + status + ", owned=" + owned);
                }
            }
        }
    }

    private static Map<String, List<String>> headers(String wire) {
        return Utilities.extractHeadersFromRawHeaderLines(Arrays.asList(wire.substring(0, wire.indexOf("\r\n\r\n")).split("\r\n")));
    }
}
