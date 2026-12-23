import com.github.monkeywie.proxyee.intercept.HttpProxyIntercept;
import com.github.monkeywie.proxyee.intercept.HttpProxyInterceptPipeline;
import com.github.monkeywie.proxyee.util.ProtoUtil.RequestProto;
import gearth.app.misc.Cacher;
import gearth.app.protocol.HConnection;
import gearth.app.protocol.connection.HProxy;
import gearth.app.protocol.connection.HState;
import gearth.app.protocol.connection.proxy.nitro.NitroConstants;
import gearth.app.protocol.connection.proxy.nitro.NitroPacketEvent;
import gearth.app.protocol.connection.proxy.nitro.http.NitroHttpProxyIntercept;
import gearth.app.protocol.connection.proxy.nitro.websocket.NitroNettySession;
import gearth.app.protocol.connection.proxy.nitro.websocket.NitroWebsocketHandler;
import gearth.app.services.nitro.NitroHotel;
import gearth.app.services.nitro.NitroHotelManager;
import gearth.app.services.nitro.NitroPacketModifier;
import gearth.app.services.nitro.hotels.Habbo;
import gearth.app.services.packet_info.providers.implementations.SulekPacketInfoProvider;
import gearth.protocol.HMessage;
import gearth.protocol.HPacket;
import gearth.protocol.connection.HClient;
import gearth.services.packet_info.PacketInfoManager;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketFrame;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class TestWebsocketClients {

    private static final int CLIENT_HELLO_ID = 4000;
    // A client hello with no payload. Its two-byte header is the entire packet body.
    private static final byte[] HELLO = {0, 0, 0, 2, 15, (byte) 160};
    private static final String HTML5_RELEASE = "147_classic-js-0922c19fdb53";

    private final List<byte[]> messages = new ArrayList<>();
    private final EmbeddedChannel browser = new EmbeddedChannel();
    private final EmbeddedChannel server = new EmbeddedChannel();
    private final AtomicReference<HProxy> proxy = new AtomicReference<>();
    private final AtomicReference<HState> state = new AtomicReference<>();

    private NitroHotel selectedHotel;
    private String selectedUrl;
    private String releaseAtFirstMessage;

    @BeforeAll
    public static void preparePacketInfoCache(@TempDir Path cache) throws IOException {
        // Cacher resolves its directory once, on first use. Never write fixtures to a user's cache.
        final String previous = System.setProperty("gearth.cache.dir", cache.toString());

        try {
            assertEquals(cache.toFile(), Cacher.getCacheDir());
        } finally {
            restoreProperty("gearth.cache.dir", previous);
        }

        final String nitroCache = SulekPacketInfoProvider.CACHE_PREFIX + "-NITRO-" + NitroConstants.WEBSOCKET_REVISION;
        final String html5Cache = SulekPacketInfoProvider.CACHE_PREFIX + "-HTML5-" + HTML5_RELEASE;

        Files.writeString(cache.resolve(nitroCache), """
                {
                    "messages": {
                        "incoming": [{"id": 7, "name": "NITRO"}],
                        "outgoing": []
                    }
                }
                """);

        Files.writeString(cache.resolve(html5Cache), """
                {
                    "messages": {
                        "incoming": [],
                        "outgoing": [{"id": 4000, "name": "HelloMessageComposer"}]
                    }
                }
                """);
    }

    private static void restoreProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }

    @AfterEach
    public void closeChannels() {
        browser.finishAndReleaseAll();
        server.finishAndReleaseAll();
    }

    @Test
    public void html5CreatesAnIndependentModifierPerConnection() throws Exception {
        final NitroHotel hotel = new NitroHotelManager(HClient.HTML5).getDefaultHotel();
        initializeHabboCrypto(hotel);
        final String url = "wss://custom.invalid/game";
        final Habbo.HabboPacketModifier modifier = assertInstanceOf(
                Habbo.HabboPacketModifier.class,
                hotel.createPacketModifier(url, PacketInfoManager.EMPTY)
        );

        assertNotSame(modifier, hotel.createPacketModifier(url, PacketInfoManager.EMPTY));

        final byte[] data = HELLO.clone();
        final NitroPacketEvent event = new NitroPacketEvent(data);

        modifier.clientToGearth(event);
        modifier.gearthToServer(event);
        modifier.serverToGearth(event);
        modifier.gearthToClient(event);

        assertSame(data, event.buffer);
        assertArrayEquals(HELLO, event.buffer);
        assertFalse(event.bypass);
        assertFalse(event.cancel);
    }

    @Test
    public void nitroSessionSendsFollowUpBuffersAsSeparateFrames() throws Exception {
        final EmbeddedChannel channel = new EmbeddedChannel();
        final NitroNettySession session = new NitroNettySession(channel);
        final byte[] first = { 1 };
        final byte[] second = { 2 };
        final byte[] third = { 3 };

        session.setModifier(event -> {
            event.addFollowUpBuffer(second);
            event.addFollowUpBuffer(third);
        });

        try {
            assertTrue(session.send(first));

            for (final byte[] expected : List.of(first, second, third)) {
                final BinaryWebSocketFrame frame = assertInstanceOf(
                        BinaryWebSocketFrame.class, channel.readOutbound()
                );
                final byte[] actual = new byte[frame.content().readableBytes()];
                frame.content().readBytes(actual);

                assertArrayEquals(expected, actual);
                assertTrue(frame.release());
            }

            assertNull(channel.readOutbound());
        } finally {
            channel.finishAndReleaseAll();
        }
    }

    @Test
    public void modifierReceivesTheProxyPacketInfoManager() throws Exception {
        final AtomicReference<PacketInfoManager> modifierPacketInfo = new AtomicReference<>();
        final NitroHotel hotel = new NitroHotel("Capturing", List.of(), List.of()) {
            @Override
            public String getRelease(byte[] initialFrame) {
                return HTML5_RELEASE;
            }

            @Override
            public NitroPacketModifier createPacketModifier(String websocketUrl,
                                                             PacketInfoManager packetInfoManager) {
                modifierPacketInfo.set(packetInfoManager);
                return null;
            }
        };
        final NitroHotelManager hotels = new NitroHotelManager(HClient.HTML5) {
            @Override
            public NitroHotel getDefaultHotel() {
                return hotel;
            }
        };
        final HttpProxyInterceptPipeline game = openWebsocket(
                createIntercept(hotels), "wss://custom.invalid/game");

        sendHello(game);

        assertSame(proxy.get().getPacketInfoManager(), modifierPacketInfo.get());
        assertEquals(4000, modifierPacketInfo.get()
                .getPacketInfoFromName(HMessage.Direction.TOSERVER, "Hello")
                .getHeaderId());

        game.websocketClose();
    }

    @Test
    public void html5LoadsTheReleaseFromTheHelloBeforeDeliveringIt() throws Exception {
        final NitroHttpProxyIntercept intercept = createIntercept(new NitroHotelManager(HClient.HTML5));
        final HttpProxyInterceptPipeline game = openWebsocket(intercept, "wss://custom.invalid/play");
        final HPacket hello = new HPacket(
                CLIENT_HELLO_ID, HTML5_RELEASE, "FLASH34", 8, 4, 6,
                "avatar_collectibles",
                "paid_name_change",
                "pet_inventory_locations",
                "private_marketplace_offers",
                "room_dimmer_lights",
                "trax_playlist_machine_id"
        );

        sendHello(game, hello.toBytes());

        assertEquals(HTML5_RELEASE, releaseAtFirstMessage);
        assertEquals(HTML5_RELEASE, proxy.get().getHotelVersion());
        assertEquals("HTML5", proxy.get().getClientIdentifier());
        assertEquals("Hello", proxy.get().getPacketInfoManager().getPacketInfoList().getFirst().getName());

        game.websocketClose();
    }

    @Test
    public void html5IgnoresTruncatedOrInvalidReleaseStrings() {
        final Habbo hotel = new Habbo();
        final HPacket truncated = new HPacket(CLIENT_HELLO_ID, new byte[]{0, 5, 'a'});
        final HPacket empty = new HPacket(CLIENT_HELLO_ID, "", "FLASH34");
        final HPacket invalidPath = new HPacket(CLIENT_HELLO_ID, "../other?x=1");
        final HPacket tooLong = new HPacket(CLIENT_HELLO_ID, "x".repeat(129));

        assertEquals("", hotel.getRelease(HELLO));
        assertEquals("", hotel.getRelease(truncated.toBytes()));
        assertEquals("", hotel.getRelease(empty.toBytes()));
        assertEquals("", hotel.getRelease(invalidPath.toBytes()));
        assertEquals("", hotel.getRelease(tooLong.toBytes()));
    }

    @Test
    public void html5SelectsHabboAfterHelloOnAnArbitraryEndpoint() throws Exception {
        final NitroHttpProxyIntercept intercept = createIntercept(new NitroHotelManager(HClient.HTML5));
        final HttpProxyInterceptPipeline game = openWebsocket(intercept, "wss://custom.invalid:8443/some/path?v=1");
        assertNull(proxy.get(), "The upgrade alone must not select a hotel");

        sendHello(game);

        assertInstanceOf(Habbo.class, selectedHotel);
        assertEquals("wss://custom.invalid:8443/some/path", selectedUrl);
        assertEquals(HClient.HTML5, proxy.get().getHClient());
        assertEquals("HTML5", proxy.get().getClientIdentifier());
        assertEquals("custom.invalid", proxy.get().getInput_domain());
        assertEquals(8443, proxy.get().getIntercept_port());
        assertEquals("", proxy.get().getHotelVersion());
        assertTrue(proxy.get().getPacketInfoManager().getPacketInfoList().isEmpty());

        final HProxy active = proxy.get();
        final HttpProxyInterceptPipeline other = openWebsocket(intercept, "ws://second.invalid/");
        forward(other, helloFrame());
        other.websocketClose();

        assertSame(active, proxy.get());
        assertEquals(1, messages.size());

        game.websocketClose();
        assertNull(proxy.get());
        assertEquals(HState.ABORTING, state.get());
    }

    @Test
    public void html5AlsoDetectsPlainWebsockets() throws Exception {
        final NitroHttpProxyIntercept intercept = createIntercept(new NitroHotelManager(HClient.HTML5));
        final HttpProxyInterceptPipeline game = openWebsocket(intercept, "ws://localhost/game");

        sendHello(game);

        assertInstanceOf(Habbo.class, selectedHotel);
        assertEquals(80, proxy.get().getIntercept_port());

        game.websocketClose();
    }

    @Test
    public void html5IgnoresUnrelatedSocketsEvenOnAFamiliarUrl() throws Exception {
        final NitroHttpProxyIntercept intercept = createIntercept(new NitroHotelManager(HClient.HTML5));
        final String url = "wss://game-us.habbo.com:30001/websocket";
        final BinaryWebSocketFrame tooShort = new BinaryWebSocketFrame(Unpooled.buffer().writeByte(1));
        final BinaryWebSocketFrame wrongLength = new BinaryWebSocketFrame(
                Unpooled.buffer().writeInt(9).writeShort(CLIENT_HELLO_ID)
        );
        final BinaryWebSocketFrame wrongHeader = new BinaryWebSocketFrame(
                Unpooled.buffer().writeInt(2).writeShort(4001)
        );

        forward(openWebsocket(intercept, url), new TextWebSocketFrame("ready"));
        forward(openWebsocket(intercept, url), tooShort);
        forward(openWebsocket(intercept, url), wrongLength);
        forward(openWebsocket(intercept, url), wrongHeader);

        assertNull(proxy.get());
        assertTrue(messages.isEmpty());

        final HttpProxyInterceptPipeline game = openWebsocket(intercept, url);
        sendHello(game);

        assertInstanceOf(Habbo.class, selectedHotel);

        game.websocketClose();
    }

    @Test
    public void nitroStillDetectsClientHelloAndUsesItsOwnPacketMetadata() throws Exception {
        final NitroHttpProxyIntercept intercept = createIntercept(new NitroHotelManager());
        final HttpProxyInterceptPipeline game = openWebsocket(intercept, "wss://custom.invalid/");

        sendHello(game);

        assertNull(selectedHotel);
        assertEquals(HClient.NITRO, proxy.get().getHClient());
        assertEquals(NitroConstants.WEBSOCKET_CLIENT_IDENTIFIER, proxy.get().getClientIdentifier());
        assertEquals(NitroConstants.WEBSOCKET_REVISION, proxy.get().getHotelVersion());
        assertEquals("NITRO", proxy.get().getPacketInfoManager().getPacketInfoList().getFirst().getName());

        game.websocketClose();
        assertNull(proxy.get());
    }

    @Test
    public void onlyNitroTrustsConfiguredUrlsWithoutAHello(@TempDir Path data) throws Exception {
        Files.writeString(data.resolve("nitro.json"), """
                [
                    {
                        "name": "Configured",
                        "websocketUrls": ["wss://configured.invalid/"]
                    }
                ]
                """);

        final String previous = System.setProperty("gearth.data.dir", data.toString());
        final NitroHotelManager nitro;
        final NitroHotelManager html5;
        try {
            nitro = new NitroHotelManager(HClient.NITRO);
            html5 = new NitroHotelManager(HClient.HTML5);
        } finally {
            restoreProperty("gearth.data.dir", previous);
        }

        final String url = "wss://configured.invalid/?v=2";
        final HttpProxyInterceptPipeline html5Socket = openWebsocket(createIntercept(html5), url);
        forward(html5Socket, new BinaryWebSocketFrame(Unpooled.buffer().writeByte(7)));
        assertNull(proxy.get());

        final HttpProxyInterceptPipeline game = openWebsocket(createIntercept(nitro), url);
        game.websocketRequest(browser, server, new BinaryWebSocketFrame(Unpooled.buffer().writeByte(7)));

        assertEquals("Configured", selectedHotel.getName());
        assertEquals(HClient.NITRO, proxy.get().getHClient());
        assertArrayEquals(new byte[]{7}, messages.getFirst());

        game.websocketClose();
    }

    private NitroHttpProxyIntercept createIntercept(NitroHotelManager hotels) {
        final NitroHotel defaultHotel = hotels.getDefaultHotel();

        if (defaultHotel instanceof Habbo) {
            initializeHabboCrypto(defaultHotel);
        }

        final NitroWebsocketHandler handler = new NitroWebsocketHandler(
                hotels.getClientType(),
                proxy::set,
                state::set,
                new HConnection()
        ) {
            @Override
            public void onConnected(NitroHotel hotel, String url, String release, Channel client, Channel upstream) {
                selectedHotel = hotel;
                selectedUrl = url;
                super.onConnected(hotel, url, release, client, upstream);
            }

            @Override
            public void onClientMessage(byte[] buffer) {
                if (messages.isEmpty()) {
                    releaseAtFirstMessage = proxy.get().getHotelVersion();
                }

                messages.add(buffer);
            }
        };

        return new NitroHttpProxyIntercept(hotels, handler);
    }

    private static void initializeHabboCrypto(NitroHotel hotel) {
        hotel.checkAsset(
                "images.habbo.com",
                "/HabboAirLauncher.browser.js",
                "\"ABCDEF\",\"10001\"".getBytes(StandardCharsets.UTF_8)
        );
    }

    private BinaryWebSocketFrame helloFrame() {
        return new BinaryWebSocketFrame(Unpooled.copiedBuffer(HELLO));
    }

    private void sendHello(HttpProxyInterceptPipeline pipeline) throws Exception {
        sendHello(pipeline, HELLO);
    }

    private void sendHello(HttpProxyInterceptPipeline pipeline, byte[] payload) throws Exception {
        final BinaryWebSocketFrame hello = new BinaryWebSocketFrame(Unpooled.copiedBuffer(payload));
        pipeline.websocketRequest(browser, server, hello);

        assertEquals(0, hello.refCnt());
        assertEquals(1, messages.size());
        assertArrayEquals(payload, messages.getFirst());
        assertNull(server.readOutbound());
        assertEquals(HState.CONNECTED, state.get());
        assertNotNull(proxy.get().getInHandler());
        assertNotNull(proxy.get().getOutHandler());
    }

    private HttpProxyInterceptPipeline openWebsocket(NitroHttpProxyIntercept intercept, String url) {
        final HttpProxyIntercept forwardToServer = new HttpProxyIntercept() {
            @Override
            public void onWebsocketRequest(Channel client, Channel upstream, WebSocketFrame frame,
                                           HttpProxyInterceptPipeline pipeline) {
                upstream.writeAndFlush(frame);
            }
        };

        final RequestProto request = new RequestProto();
        request.setWebsocketUrl(url);

        final HttpProxyInterceptPipeline pipeline = new HttpProxyInterceptPipeline(forwardToServer);
        pipeline.setRequestProto(request);
        intercept.init(pipeline);
        pipeline.websocketHandshakeCompleted();

        return pipeline;
    }

    private void forward(HttpProxyInterceptPipeline pipeline, WebSocketFrame frame) throws Exception {
        pipeline.websocketRequest(browser, server, frame);

        assertSame(frame, server.readOutbound());
        assertTrue(frame.release(), "forwarded frame must have a single owner");
        assertNull(server.readOutbound());
    }
}
