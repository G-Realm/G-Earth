import com.github.monkeywie.proxyee.exception.HttpProxyExceptionHandle;
import com.github.monkeywie.proxyee.handler.HttpProxyClientHandler;
import com.github.monkeywie.proxyee.handler.HttpProxyServerHandler;
import com.github.monkeywie.proxyee.intercept.HttpProxyIntercept;
import com.github.monkeywie.proxyee.intercept.HttpProxyInterceptPipeline;
import com.github.monkeywie.proxyee.server.HttpProxyServerConfig;
import com.github.monkeywie.proxyee.util.ProtoUtil.RequestProto;
import gearth.app.protocol.connection.proxy.nitro.http.NitroHttpProxyIntercept;
import gearth.app.services.nitro.NitroHotelManager;
import gearth.app.services.nitro.hotels.Habbo;
import gearth.protocol.connection.HClient;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TestNitroHttpProxyIntercept {

    private final EmbeddedChannel browser = new EmbeddedChannel();
    private final EmbeddedChannel upstream = new EmbeddedChannel();

    @AfterEach
    public void closeChannels() {
        upstream.finishAndReleaseAll();
        browser.finishAndReleaseAll();
    }

    @Test
    public void streamsHotelPageBeforeTheResponseIsComplete() throws Exception {
        sendRequest(new NitroHotelManager(), "www.habbo.com", "/hotel");
        receive("HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/html\r\n"
                + "Content-Length: 12\r\n\r\n"
                + "Hello ");

        final HttpResponse headers = browser.readOutbound();
        assertNotNull(headers, "Headers must reach the browser before the final chunk");
        assertEquals(12, HttpUtil.getContentLength(headers));
        assertEquals("Hello ", readContent());

        receive("world!");

        assertEquals("world!", readContent());
        assertTrue(browser.isActive());
    }

    @Test
    public void streamsChunkedResponsesWithoutWaitingForTheTerminator() throws Exception {
        sendRequest(new NitroHotelManager(), "www.habbo.com", "/hotel");
        receive("HTTP/1.1 200 OK\r\n"
                + "Transfer-Encoding: chunked\r\n\r\n"
                + "4\r\nhtml\r\n");

        final HttpResponse headers = browser.readOutbound();
        assertTrue(HttpUtil.isTransferEncodingChunked(headers));
        assertEquals("html", readContent());

        receive("0\r\n\r\n");

        final LastHttpContent end = browser.readOutbound();
        assertNotNull(end);
        end.release();
        assertTrue(browser.isActive());
    }

    @Test
    public void upstreamDisconnectDoesNotLeaveBrowserWaitingForMissingBytes() throws Exception {
        sendRequest(new NitroHotelManager(), "www.habbo.com", "/hotel");
        receive("HTTP/1.1 200 OK\r\nContent-Length: 12\r\n\r\nHello ");
        upstream.close();

        assertFalse(browser.isActive());
    }

    @Test
    public void onlyHtml5RegistersTheLauncherForBodyProcessing() {
        final NitroHotelManager html5 = new NitroHotelManager(HClient.HTML5);
        final NitroHotelManager nitro = new NitroHotelManager(HClient.NITRO);
        final String host = "images.habbo.com";
        final String path = "/clients/version/HabboAirLauncher.browser.js";

        assertTrue(html5.hasAsset(host, path));
        assertTrue(html5.hasAsset(host, "/HabboAirLauncher.browser.js"));
        assertFalse(html5.hasAsset("images.habbo.com.example.invalid", path));
        assertFalse(html5.hasAsset(host, path + ".map"));
        assertFalse(html5.hasAsset(host, "/clients/OtherHabboAirLauncher.browser.js"));
        assertFalse(nitro.hasAsset(host, path));
    }

    @Test
    public void html5RequestsTheLauncherBodyEvenWhenTheBrowserHasACachedCopy() throws Exception {
        final String path = "/habbo-clients/classic-js/prod/version/habbo-air/HabboAirLauncher.browser.js?v=2";
        final HttpRequest request = conditionalRequest(HttpMethod.GET, path);
        request.headers().set(HttpHeaderNames.ACCEPT_ENCODING, "gzip, deflate, br, zstd");

        sendRequest(new NitroHotelManager(HClient.HTML5), "images.habbo.com", request);

        assertFalse(request.headers().contains(HttpHeaderNames.IF_NONE_MATCH));
        assertFalse(request.headers().contains(HttpHeaderNames.IF_MODIFIED_SINCE));
        assertEquals("gzip, deflate, br, zstd", request.headers().get(HttpHeaderNames.ACCEPT_ENCODING));
    }

    @Test
    public void html5KeepsCacheValidatorsForOtherAssets() throws Exception {
        final HttpRequest request = conditionalRequest(HttpMethod.GET, "/clients/version/other.js");
        sendRequest(new NitroHotelManager(HClient.HTML5), "images.habbo.com", request);

        assertTrue(request.headers().contains(HttpHeaderNames.IF_NONE_MATCH));
        assertTrue(request.headers().contains(HttpHeaderNames.IF_MODIFIED_SINCE));
    }

    @Test
    public void html5KeepsCacheValidatorsForHeadRequests() throws Exception {
        final HttpRequest request = conditionalRequest(HttpMethod.HEAD, "/clients/version/HabboAirLauncher.browser.js");
        sendRequest(new NitroHotelManager(HClient.HTML5), "images.habbo.com", request);

        assertTrue(request.headers().contains(HttpHeaderNames.IF_NONE_MATCH));
        assertTrue(request.headers().contains(HttpHeaderNames.IF_MODIFIED_SINCE));
    }

    @Test
    public void html5BuffersTheLauncherAndDisablesCachingEvenWhenUnchanged() throws Exception {
        final NitroHotelManager hotels = new NitroHotelManager(HClient.HTML5);
        sendRequest(hotels, "images.habbo.com", "/clients/version/HabboAirLauncher.browser.js?v=2");
        receive("HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/javascript\r\n"
                + "ETag: \"original\"\r\n"
                + "Cache-Control: public\r\n"
                + "Content-Length: 12\r\n\r\n"
                + "/* hello");

        assertNull(browser.readOutbound());

        receive(" */\n");

        final FullHttpResponse response = browser.readOutbound();
        assertCachingDisabled(response);
        assertEquals(12, HttpUtil.getContentLength(response));
        assertEquals("/* hello */\n", readContent(response));
    }

    @Test
    public void nitroKeepsNormalCachingForUnregisteredFiles() throws Exception {
        final String path = "/clients/version/HabboAirLauncher.browser.js?v=2";
        final HttpRequest request = conditionalRequest(HttpMethod.GET, path);
        sendRequest(new NitroHotelManager(HClient.NITRO), "images.habbo.com", request);

        assertTrue(request.headers().contains(HttpHeaderNames.IF_NONE_MATCH));
        assertTrue(request.headers().contains(HttpHeaderNames.IF_MODIFIED_SINCE));

        receive("HTTP/1.1 200 OK\r\n"
                + "ETag: \"original\"\r\n"
                + "Cache-Control: public, max-age=86400\r\n"
                + "Content-Length: 12\r\n\r\n"
                + "/* hello */\n");

        final HttpResponse response = browser.readOutbound();
        assertEquals("\"original\"", response.headers().get(HttpHeaderNames.ETAG));
        assertEquals("public, max-age=86400", response.headers().get(HttpHeaderNames.CACHE_CONTROL));
        assertEquals("/* hello */\n", readContent());
    }

    @Test
    public void html5ReturnsModifiedLauncherWithTheUtf8ByteLength() throws Exception {
        final String replacement = "/* longer comment with a snowman \u2603 */\n";
        requestLauncherWithReplacement(replacement);
        receive("HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/javascript\r\n"
                + "ETag: \"original\"\r\n"
                + "Last-Modified: Wed, 21 Oct 2015 07:28:00 GMT\r\n"
                + "Age: 38767\r\n"
                + "Expires: Thu, 22 Oct 2015 07:28:00 GMT\r\n"
                + "Cache-Control: public, max-age=86400\r\n"
                + "Vary: Accept-Encoding\r\n"
                + "Content-Length: 12\r\n\r\n"
                + "/* hello */\n");

        final FullHttpResponse response = browser.readOutbound();
        assertEquals(replacement.getBytes(StandardCharsets.UTF_8).length, HttpUtil.getContentLength(response));
        assertEquals("application/javascript", response.headers().get(HttpHeaderNames.CONTENT_TYPE));
        assertCachingDisabled(response);
        assertEquals("Accept-Encoding", response.headers().get(HttpHeaderNames.VARY));
        assertEquals(replacement, readContent(response));
        assertNull(browser.readOutbound());
    }

    @Test
    public void html5ModifiesTheLauncherAfterGzipDecompression() throws Exception {
        final ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (final GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write("/* hello */\n".getBytes(StandardCharsets.UTF_8));
        }

        requestLauncherWithReplacement("/* hi */");
        receive("HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/javascript\r\n"
                + "Content-Encoding: gzip\r\n"
                + "Content-Length: " + compressed.size() + "\r\n\r\n");
        upstream.writeInbound(Unpooled.wrappedBuffer(compressed.toByteArray()));

        final FullHttpResponse response = browser.readOutbound();
        assertFalse(response.headers().contains(HttpHeaderNames.CONTENT_ENCODING));
        assertFalse(HttpUtil.isTransferEncodingChunked(response));
        assertEquals(8, HttpUtil.getContentLength(response));
        assertEquals("/* hi */", readContent(response));
    }

    @Test
    public void nitroBuffersRegisteredAssetsAndDisablesCachingEvenWhenUnchanged() throws Exception {
        final var hotels = new NitroHotelManager(HClient.NITRO) {
            private String loadedAsset;

            @Override
            public boolean hasAsset(String host, String uri) {
                return host.equals("example.invalid") && uri.equals("/asset");
            }

            @Override
            public byte[] checkAsset(String host, String uri, byte[] data) {
                assertTrue(hasAsset(host, uri));
                loadedAsset = new String(data, StandardCharsets.US_ASCII);
                return data;
            }
        };

        final HttpRequest request = conditionalRequest(HttpMethod.GET, "/asset?v=2");
        sendRequest(hotels, "example.invalid", request);
        assertFalse(request.headers().contains(HttpHeaderNames.IF_NONE_MATCH));
        assertFalse(request.headers().contains(HttpHeaderNames.IF_MODIFIED_SINCE));

        receive("HTTP/1.1 200 OK\r\n"
                + "ETag: \"original\"\r\n"
                + "Last-Modified: Wed, 21 Oct 2015 07:28:00 GMT\r\n"
                + "Cache-Control: public, max-age=86400\r\n"
                + "Content-Length: 12\r\n\r\nHello ");

        assertNull(browser.readOutbound());
        assertNull(hotels.loadedAsset);

        receive("world!");

        assertEquals("Hello world!", hotels.loadedAsset);
        final FullHttpResponse response = browser.readOutbound();
        assertCachingDisabled(response);
        assertEquals("Hello world!", readContent(response));
    }

    private void assertCachingDisabled(final HttpResponse response) {
        assertEquals("no-store", response.headers().get(HttpHeaderNames.CACHE_CONTROL));
        assertFalse(response.headers().contains(HttpHeaderNames.ETAG));
        assertFalse(response.headers().contains(HttpHeaderNames.LAST_MODIFIED));
        assertFalse(response.headers().contains(HttpHeaderNames.AGE));
        assertFalse(response.headers().contains(HttpHeaderNames.EXPIRES));
    }

    private void requestLauncherWithReplacement(final String replacement) throws Exception {
        final Habbo hotel = new Habbo() {
            @Override
            protected String modifyLauncher(final String source) {
                assertEquals("/* hello */\n", source);
                return replacement;
            }
        };

        final NitroHotelManager hotels = new NitroHotelManager(HClient.HTML5) {
            @Override
            public byte[] checkAsset(final String host, final String uri, final byte[] data) {
                return hotel.checkAsset(host, uri, data);
            }
        };

        sendRequest(hotels, "images.habbo.com", "/clients/version/HabboAirLauncher.browser.js");
    }

    private HttpRequest conditionalRequest(final HttpMethod method, final String uri) {
        final HttpRequest request = new DefaultHttpRequest(HttpVersion.HTTP_1_1, method, uri);
        request.headers().set(HttpHeaderNames.IF_NONE_MATCH, "\"original\"");
        request.headers().set(HttpHeaderNames.IF_MODIFIED_SINCE, "Wed, 21 Oct 2015 07:28:00 GMT");
        return request;
    }

    private void sendRequest(NitroHotelManager hotels, String host, String uri) throws Exception {
        sendRequest(hotels, host, new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri));
    }

    private void sendRequest(NitroHotelManager hotels, String host, HttpRequest request) throws Exception {
        final NitroHttpProxyIntercept intercept = new NitroHttpProxyIntercept(hotels, null);
        final TestProxyHandler handler = new TestProxyHandler();
        final HttpProxyInterceptPipeline pipeline = new HttpProxyInterceptPipeline(handler);
        intercept.init(pipeline);

        final RequestProto proto = new RequestProto();
        proto.setHost(host);
        pipeline.setRequestProto(proto);
        pipeline.beforeRequest(browser, request);
        assertSame(request, handler.forwardedRequest);

        final HttpProxyServerHandler server = new HttpProxyServerHandler(
                new HttpProxyServerConfig(),
                intercept,
                null,
                new HttpProxyExceptionHandle()
        ) {
            @Override
            public HttpProxyInterceptPipeline getInterceptPipeline() {
                return pipeline;
            }
        };

        browser.pipeline().addLast("serverHandle", server);
        upstream.pipeline().addLast("httpCodec", new HttpClientCodec());
        upstream.pipeline().addLast(new HttpProxyClientHandler(browser));
    }

    private void receive(String data) {
        upstream.writeInbound(Unpooled.copiedBuffer(data, StandardCharsets.US_ASCII));
        upstream.checkException();
        browser.checkException();
    }

    private String readContent() {
        return readContent(browser.readOutbound());
    }

    private String readContent(final HttpContent content) {
        assertNotNull(content);

        try {
            return content.content().toString(StandardCharsets.UTF_8);
        } finally {
            content.release();
        }
    }

    private static class TestProxyHandler extends HttpProxyIntercept {

        private HttpRequest forwardedRequest;

        @Override
        public void beforeRequest(Channel client, HttpRequest request, HttpProxyInterceptPipeline pipeline) {
            forwardedRequest = request;
        }

        @Override
        public void afterResponse(Channel client, Channel upstream, HttpResponse response,
                                  HttpProxyInterceptPipeline pipeline) {
            client.writeAndFlush(response);
        }

        @Override
        public void afterResponse(Channel client, Channel upstream, HttpContent content,
                                  HttpProxyInterceptPipeline pipeline) {
            client.writeAndFlush(content);
        }
    }
}
