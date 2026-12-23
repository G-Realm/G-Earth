import com.github.monkeywie.proxyee.exception.HttpProxyExceptionHandle;
import com.github.monkeywie.proxyee.handler.HttpProxyInitializer;
import com.github.monkeywie.proxyee.handler.HttpProxyServerHandler;
import com.github.monkeywie.proxyee.handler.WebsocketProxyHandler;
import com.github.monkeywie.proxyee.intercept.HttpProxyIntercept;
import com.github.monkeywie.proxyee.intercept.HttpProxyInterceptInitializer;
import com.github.monkeywie.proxyee.intercept.HttpProxyInterceptPipeline;
import com.github.monkeywie.proxyee.server.HttpProxyServerConfig;
import com.github.monkeywie.proxyee.util.ProtoUtil.RequestProto;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshaker;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakerFactory;
import io.netty.handler.codec.http.websocketx.WebSocketVersion;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TestProxyChannelLifecycle {

    private final EmbeddedChannel browser = new EmbeddedChannel();
    private final EmbeddedChannel upstream = new EmbeddedChannel();

    @AfterEach
    public void closeChannels() {
        browser.finishAndReleaseAll();
        upstream.finishAndReleaseAll();
    }

    @Test
    public void browserClosesBeforeUpstreamRegistration() throws Exception {
        final TestInitializer initializer = createInitializer(new HttpProxyServerConfig(), null);
        browser.close();

        initializer.initialize(upstream);

        assertFalse(upstream.isOpen());
    }

    @Test
    public void browserClosesDuringWebSocketInitialization() throws Exception {
        final WebSocketClientHandshaker handshaker = WebSocketClientHandshakerFactory.newHandshaker(
                URI.create("ws://example.invalid/websocket"),
                WebSocketVersion.V13,
                null,
                false,
                new DefaultHttpHeaders()
        );
        final WebsocketProxyHandler websocket = new WebsocketProxyHandler(handshaker);
        final HttpProxyServerConfig config = new HttpProxyServerConfig() {
            @Override
            public int getMaxChunkSize() {
                // Force teardown between reading the server config and adding the client handler.
                browser.close();
                return super.getMaxChunkSize();
            }
        };

        final TestInitializer initializer = createInitializer(config, websocket);
        initializer.initialize(upstream);

        assertFalse(upstream.isOpen());
        assertTrue(websocket.handshakeFuture().isDone());
        assertFalse(websocket.handshakeFuture().isSuccess());
    }

    @Test
    public void responseArrivingAfterBrowserCloseIsReleased() throws Exception {
        final TestInitializer initializer = createInitializer(new HttpProxyServerConfig(), null);
        initializer.initialize(upstream);
        browser.close();

        final DefaultHttpContent content = new DefaultHttpContent(upstream.alloc().buffer().writeByte(1));
        upstream.pipeline().fireChannelRead(content);
        upstream.checkException();

        assertEquals(0, content.refCnt());
        assertFalse(upstream.isOpen());
    }

    @Test
    public void keepAliveResponsesUseTheCurrentRequestPipeline() throws Exception {
        final var server = new HttpProxyServerHandler(
                new HttpProxyServerConfig(),
                new HttpProxyInterceptInitializer(),
                null,
                new HttpProxyExceptionHandle()
        ) {
            void usePipeline(HttpProxyInterceptPipeline pipeline) {
                setInterceptPipeline(pipeline);
            }
        };
        browser.pipeline().addLast("serverHandle", server);

        final HttpProxyInterceptPipeline first = new HttpProxyInterceptPipeline(new HttpProxyIntercept());
        final HttpProxyInterceptPipeline second = new HttpProxyInterceptPipeline(new HttpProxyIntercept());
        server.usePipeline(first);
        new TestInitializer(browser, null).initialize(upstream);

        final DefaultHttpResponse ok = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        upstream.writeInbound(ok);

        server.usePipeline(second);
        final DefaultHttpResponse redirect = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.FOUND);
        upstream.writeInbound(redirect);

        assertSame(ok, first.getHttpResponse());
        assertSame(redirect, second.getHttpResponse());
    }

    private TestInitializer createInitializer(HttpProxyServerConfig config, WebsocketProxyHandler websocket) {
        final HttpProxyServerHandler server = new HttpProxyServerHandler(
                config,
                new HttpProxyInterceptInitializer(),
                null,
                new HttpProxyExceptionHandle()
        );
        browser.pipeline().addLast("serverHandle", server);

        return new TestInitializer(browser, websocket);
    }

    // Invoke directly so exceptions aren't swallowed by Netty's ChannelInitializer.
    private static class TestInitializer extends HttpProxyInitializer {

        TestInitializer(Channel client, WebsocketProxyHandler websocket) {
            super(client, new RequestProto(), null, websocket);
        }

        void initialize(Channel channel) throws Exception {
            initChannel(channel);
        }
    }
}
