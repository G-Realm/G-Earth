package gearth.app.protocol.connection.proxy.nitro.http;

import com.github.monkeywie.proxyee.intercept.HttpProxyIntercept;
import com.github.monkeywie.proxyee.intercept.HttpProxyInterceptInitializer;
import com.github.monkeywie.proxyee.intercept.HttpProxyInterceptPipeline;
import com.github.monkeywie.proxyee.intercept.common.FullResponseIntercept;
import gearth.app.protocol.connection.proxy.nitro.NitroConstants;
import gearth.app.protocol.connection.proxy.nitro.websocket.NitroWebsocketCallback;
import gearth.app.protocol.connection.proxy.nitro.websocket.NitroWebsocketProxy;
import gearth.app.services.nitro.NitroHotel;
import gearth.app.services.nitro.NitroHotelManager;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufUtil;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpContent;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpResponse;
import io.netty.handler.codec.http.HttpUtil;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicBoolean;

public class NitroHttpProxyIntercept extends HttpProxyInterceptInitializer {

    private static final Logger log = LoggerFactory.getLogger(NitroHttpProxyIntercept.class);

    private static final int MAX_ASSET_SIZE = 100 * 1024 * 1024;
    private static final int CLIENT_HELLO_PACKET_ID = 4000;

    private final NitroHotelManager nitroHotelManager;
    private final NitroWebsocketCallback callback;
    private final AtomicBoolean connectionClaimed = new AtomicBoolean();

    public NitroHttpProxyIntercept(NitroHotelManager nitroHotelManager, NitroWebsocketCallback callback) {
        this.nitroHotelManager = nitroHotelManager;
        this.callback = callback;
    }

    private boolean isClientHello(final ByteBuf data) {
        final int frameLength = data.readableBytes();

        if (frameLength < Integer.BYTES + Short.BYTES) {
            return false;
        }

        // Inspect the length and header without advancing the frame's reader index.
        final int offset = data.readerIndex();
        final int packetLength = data.getInt(offset);

        if (packetLength != frameLength - Integer.BYTES) {
            return false;
        }

        final int headerId = data.getUnsignedShort(offset + Integer.BYTES);
        return headerId == CLIENT_HELLO_PACKET_ID;
    }

    private boolean isAssetRequest(final HttpRequest request, final HttpProxyInterceptPipeline pipeline) {
        if (!HttpMethod.GET.equals(request.method())) {
            return false;
        }

        final String host = pipeline.getRequestProto().getHost();
        final String path = new QueryStringDecoder(request.uri()).rawPath();
        return nitroHotelManager.hasAsset(host, path);
    }

    private void disableCaching(final HttpResponse response) {
        response.headers().remove(HttpHeaderNames.ETAG);
        response.headers().remove(HttpHeaderNames.LAST_MODIFIED);
        response.headers().remove(HttpHeaderNames.AGE);
        response.headers().remove(HttpHeaderNames.EXPIRES);
        response.headers().set(HttpHeaderNames.CACHE_CONTROL, HttpHeaderValues.NO_STORE);
    }

    @Override
    public void init(HttpProxyInterceptPipeline pipeline) {
        pipeline.addLast(new FullResponseIntercept(MAX_ASSET_SIZE) {
            @Override
            public void beforeRequest(Channel client, HttpRequest request, HttpProxyInterceptPipeline pipeline)
                    throws Exception {
                // A 304 response would leave the hotel without an asset body to process.
                if (isAssetRequest(request, pipeline)) {
                    request.headers().remove(HttpHeaderNames.IF_NONE_MATCH);
                    request.headers().remove(HttpHeaderNames.IF_MODIFIED_SINCE);
                }

                super.beforeRequest(client, request, pipeline);
            }

            @Override
            public boolean match(HttpRequest request, HttpResponse response, HttpProxyInterceptPipeline pipeline) {
                // Buffer only registered assets so other responses can stream to the browser.
                return response.status().code() == 200 && isAssetRequest(request, pipeline);
            }

            @Override
            public void handleResponse(HttpRequest request, FullHttpResponse response,
                                       HttpProxyInterceptPipeline pipeline) {
                // The hotel needs the asset again on the next load, even if it leaves it unchanged.
                disableCaching(response);

                // Proxyee decompresses supported encodings before this callback.
                final String encoding = response.headers().get(HttpHeaderNames.CONTENT_ENCODING);
                if (encoding != null && !HttpHeaderValues.IDENTITY.contentEqualsIgnoreCase(encoding)) {
                    return;
                }

                final String host = pipeline.getRequestProto().getHost();
                final String path = new QueryStringDecoder(request.uri()).rawPath();
                final byte[] original = ByteBufUtil.getBytes(response.content());
                final byte[] modified = nitroHotelManager.checkAsset(host, path, original);

                if (modified != original) {
                    response.content().clear().writeBytes(modified);
                    HttpUtil.setContentLength(response, modified.length);
                }
            }
        });

        pipeline.addLast(new HttpProxyIntercept() {
            private ChannelFutureListener closeOnTruncation;

            @Override
            public void afterResponse(Channel client, Channel upstream, HttpResponse response,
                                      HttpProxyInterceptPipeline pipeline) throws Exception {
                // Proxyee leaves the browser open if the upstream closes mid-response.
                if (!(response instanceof FullHttpResponse) && response.status().code() >= 200) {
                    closeOnTruncation = ignored -> client.close();
                    upstream.closeFuture().addListener(closeOnTruncation);
                }

                super.afterResponse(client, upstream, response, pipeline);
            }

            @Override
            public void afterResponse(Channel client, Channel upstream, HttpContent content,
                                      HttpProxyInterceptPipeline pipeline) throws Exception {
                if (content instanceof LastHttpContent && closeOnTruncation != null) {
                    upstream.closeFuture().removeListener(closeOnTruncation);
                    closeOnTruncation = null;
                }

                super.afterResponse(client, upstream, content, pipeline);
            }

            @Override
            public void onWebsocketHandshakeCompleted(HttpProxyInterceptPipeline pipeline) {
                callback.onHandshakeComplete();
            }

            @Override
            public void onWebsocketRequest(Channel client, Channel upstream, WebSocketFrame frame,
                                           HttpProxyInterceptPipeline pipeline) throws Exception {
                boolean ownsFrame = false;

                try {
                    if (!(frame instanceof BinaryWebSocketFrame binaryFrame)) {
                        return;
                    }

                    final String websocketUrl = pipeline.getRequestProto().getWebsocketUrl();
                    final String normalizedUrl = NitroHotelManager.normalizeWebsocketUrl(websocketUrl);
                    NitroHotel hotel = nitroHotelManager.getByWebsocketOrNull(normalizedUrl);

                    // Unconfigured hotels must identify themselves with a client hello.
                    if (hotel == null) {
                        if (!isClientHello(binaryFrame.content())) {
                            return;
                        }

                        hotel = nitroHotelManager.getDefaultHotel();
                    }

                    if (hotel != null && hotel.skipWebsocket(normalizedUrl)) {
                        return;
                    }

                    final byte[] initialFrame = ByteBufUtil.getBytes(binaryFrame.content());

                    if (hotel != null && !hotel.isInitialFrame(normalizedUrl, initialFrame)) {
                        return;
                    }

                    // Multiple browser tabs can open sockets through the same proxy.
                    if (!connectionClaimed.compareAndSet(false, true)) {
                        return;
                    }

                    ownsFrame = true;
                    pipeline.addLast(new NitroWebsocketProxy(callback));

                    final String release = hotel == null
                            ? NitroConstants.WEBSOCKET_REVISION
                            : hotel.getRelease(initialFrame);

                    callback.onConnected(hotel, normalizedUrl, release, client, upstream);
                    callback.onClientMessage(initialFrame);
                } catch (Exception e) {
                    log.error("Failed to handle initial WebSocket frame", e);
                } finally {
                    // Inspect only the first frame. Proxyee forwards unclaimed sockets as usual.
                    pipeline.remove(this);
                    pipeline.resetWebsocketRequest();

                    if (ownsFrame) {
                        frame.release();
                    } else {
                        super.onWebsocketRequest(client, upstream, frame, pipeline);
                    }
                }
            }
        });
    }
}
