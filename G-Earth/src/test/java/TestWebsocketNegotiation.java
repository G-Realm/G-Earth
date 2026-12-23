import com.github.monkeywie.proxyee.exception.HttpProxyExceptionHandle;
import com.github.monkeywie.proxyee.handler.HttpProxyServerHandler;
import com.github.monkeywie.proxyee.intercept.HttpProxyInterceptInitializer;
import com.github.monkeywie.proxyee.server.HttpProxyServerConfig;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketServerHandshakerFactory;
import io.netty.handler.codec.http.websocketx.extensions.compression.WebSocketServerCompressionHandler;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TestWebsocketNegotiation {

    private static final int TIMEOUT_MILLIS = 5000;
    private static final int MAX_HEADER_BYTES = 8192;
    private static final String PROTOCOL_HEADER = "Sec-WebSocket-Protocol:";

    @Test
    public void preservesASingleCaseSensitiveProtocol() throws Exception {
        negotiate("Sec-WebSocket-Protocol: Sample.v1\r\n", "Sample.v1", "Sample.v1", true);
    }

    @Test
    public void returnsTheServersSecondChoiceBeforeForwardingItsFirstFrame() throws Exception {
        final String offer = "Sec-WebSocket-Protocol: first\r\n"
                + "Sec-WebSocket-Protocol: second\r\n";

        negotiate(offer, "first, second", "second", true);
    }

    @Test
    public void worksWithoutASubprotocol() throws Exception {
        negotiate("", null, null, true);
    }

    @Test
    public void rejectsAnUnrequestedServerProtocol() throws Exception {
        negotiate("Sec-WebSocket-Protocol: first\r\n", "first", "other", false);
    }

    @Test
    public void rejectsMissingSelectionWhenBrowserRequiresAProtocol() throws Exception {
        negotiate("Sec-WebSocket-Protocol: first, second\r\n", "first, second", null, false);
    }

    private void negotiate(String offer, String expectedOffer, String selection, boolean expectSuccess)
            throws Exception {
        final InetAddress loopback = InetAddress.getByName("127.0.0.1");
        final NioEventLoopGroup group = new NioEventLoopGroup(2);
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final EmbeddedChannel origin = new EmbeddedChannel(
                new HttpServerCodec(),
                new HttpObjectAggregator(MAX_HEADER_BYTES)
        );

        try (ServerSocket listener = new ServerSocket(0, 1, loopback)) {
            listener.setSoTimeout(TIMEOUT_MILLIS);
            final Channel proxy = startProxy(loopback, group, failure);

            try (Socket browser = new Socket()) {
                final String host = loopback.getHostAddress() + ":" + listener.getLocalPort();
                browser.connect((InetSocketAddress) proxy.localAddress(), TIMEOUT_MILLIS);
                browser.setSoTimeout(TIMEOUT_MILLIS);
                sendUpgradeRequest(browser, host, offer);

                try (Socket server = listener.accept()) {
                    server.setSoTimeout(TIMEOUT_MILLIS);
                    final InputStream browserInput = browser.getInputStream();
                    final String request = readHeaders(server.getInputStream());

                    origin.writeInbound(Unpooled.copiedBuffer(request, StandardCharsets.US_ASCII));
                    prepareUpgrade(origin, browserInput, host, expectedOffer, selection);
                    sendUpgradeAndFirstFrame(origin, server);

                    if (expectSuccess) {
                        assertUpgradeAndFirstFrame(browserInput, selection);
                        assertNull(failure.get());
                    } else {
                        assertEquals(-1, browserInput.read(), "An invalid selection must close the connection");
                        assertNotNull(failure.get());
                    }
                }
            } finally {
                proxy.close().sync();
            }
        } finally {
            origin.finishAndReleaseAll();
            group.shutdownGracefully(0, 5, TimeUnit.SECONDS).sync();
        }
    }

    private Channel startProxy(InetAddress loopback, NioEventLoopGroup group, AtomicReference<Throwable> failure)
            throws InterruptedException {
        final HttpProxyServerConfig config = new HttpProxyServerConfig();
        config.setProxyLoopGroup(group);

        final HttpProxyExceptionHandle errors = new HttpProxyExceptionHandle() {
            @Override
            public void beforeCatch(Channel channel, Throwable cause) {
                failure.set(cause);
            }

            @Override
            public void afterCatch(Channel client, Channel upstream, Throwable cause) {
                failure.set(cause);
            }
        };

        final ChannelInitializer<Channel> initializer = new ChannelInitializer<>() {
            @Override
            protected void initChannel(Channel channel) {
                final HttpProxyServerHandler server = new HttpProxyServerHandler(
                        config,
                        new HttpProxyInterceptInitializer(),
                        null,
                        errors
                );

                channel.pipeline().addLast("httpCodec", new HttpServerCodec());
                channel.pipeline().addLast(new WebSocketServerCompressionHandler());
                channel.pipeline().addLast("serverHandle", server);
            }
        };

        return new ServerBootstrap()
                .group(group)
                .channel(NioServerSocketChannel.class)
                .childHandler(initializer)
                .bind(loopback, 0)
                .sync()
                .channel();
    }

    private void sendUpgradeRequest(Socket browser, String host, String offer) throws IOException {
        final String request = "GET http://" + host + "/websocket HTTP/1.1\r\n"
                + "Host: " + host + "\r\n"
                + "Connection: Upgrade\r\n"
                + "Upgrade: websocket\r\n"
                + "Sec-WebSocket-Version: 13\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n"
                + offer
                + "\r\n";

        browser.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
    }

    private void prepareUpgrade(EmbeddedChannel origin, InputStream browserInput, String host,
                                String expectedOffer, String selection) throws Exception {
        final FullHttpRequest forwarded = origin.readInbound();

        try {
            final List<String> offers = forwarded.headers().getAll(HttpHeaderNames.SEC_WEBSOCKET_PROTOCOL);
            assertEquals(expectedOffer == null ? List.of() : List.of(expectedOffer), offers);
            assertEquals(0, browserInput.available(), "The browser must wait for the server to accept the upgrade");

            final WebSocketServerHandshakerFactory factory = new WebSocketServerHandshakerFactory(
                    "ws://" + host + "/websocket", null, false
            );
            final WebSocketServerHandshaker handshaker = factory.newHandshaker(forwarded);
            final DefaultHttpHeaders headers = new DefaultHttpHeaders();

            if (selection != null) {
                headers.set(HttpHeaderNames.SEC_WEBSOCKET_PROTOCOL, selection);
            }

            handshaker.handshake(origin, forwarded, headers, origin.newPromise()).sync();
        } finally {
            forwarded.release();
        }
    }

    private void sendUpgradeAndFirstFrame(EmbeddedChannel origin, Socket server) throws IOException {
        // Send both in one write to exercise a frame arriving with the 101 response.
        origin.writeOutbound(new TextWebSocketFrame("ready"));

        final ByteArrayOutputStream response = new ByteArrayOutputStream();
        ByteBuf buffer;
        while ((buffer = origin.readOutbound()) != null) {
            try {
                buffer.readBytes(response, buffer.readableBytes());
            } finally {
                buffer.release();
            }
        }

        server.getOutputStream().write(response.toByteArray());
    }

    private void assertUpgradeAndFirstFrame(InputStream input, String selection) throws IOException {
        final String response = readHeaders(input);
        assertTrue(response.startsWith("HTTP/1.1 101 "), response);

        final List<String> protocols = response.lines()
                .filter(line -> line.regionMatches(true, 0, PROTOCOL_HEADER, 0, PROTOCOL_HEADER.length()))
                .map(line -> line.substring(PROTOCOL_HEADER.length()).trim())
                .toList();

        assertEquals(selection == null ? List.of() : List.of(selection), protocols);

        final byte[] readyFrame = {(byte) 0x81, 5, 'r', 'e', 'a', 'd', 'y'};
        assertArrayEquals(readyFrame, input.readNBytes(readyFrame.length));
    }

    private String readHeaders(InputStream input) throws IOException {
        final StringBuilder headers = new StringBuilder();

        while (headers.length() < MAX_HEADER_BYTES) {
            final int next = input.read();
            assertNotEquals(-1, next, "Connection closed before the handshake completed");
            headers.append((char) next);

            if (next == '\n' && headers.toString().endsWith("\r\n\r\n")) {
                return headers.toString();
            }
        }

        throw new AssertionError("HTTP headers exceeded the limit");
    }
}
