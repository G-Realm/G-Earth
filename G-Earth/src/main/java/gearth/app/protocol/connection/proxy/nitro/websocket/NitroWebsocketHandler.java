package gearth.app.protocol.connection.proxy.nitro.websocket;

import gearth.app.protocol.HConnection;
import gearth.app.protocol.StateChangeListener;
import gearth.app.protocol.connection.HProxy;
import gearth.app.protocol.connection.HProxySetter;
import gearth.app.protocol.connection.HState;
import gearth.app.protocol.connection.HStateSetter;
import gearth.app.protocol.connection.proxy.nitro.NitroConstants;
import gearth.app.protocol.connection.proxy.nitro.NitroPacketEvent;
import gearth.app.protocol.connection.proxy.nitro.NitroPacketQueue;
import gearth.app.protocol.packethandler.nitro.NitroPacketHandler;
import gearth.app.services.nitro.NitroHotel;
import gearth.app.services.nitro.NitroPacketModifier;
import gearth.protocol.HMessage;
import gearth.protocol.connection.HClient;
import gearth.services.packet_info.PacketInfoManager;
import io.netty.channel.Channel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.util.concurrent.atomic.AtomicBoolean;

public class NitroWebsocketHandler implements NitroWebsocketCallback, StateChangeListener {

    private static final Logger logger = LoggerFactory.getLogger(NitroWebsocketHandler.class);

    private final HClient clientType;
    private final HProxySetter proxySetter;
    private final HStateSetter stateSetter;
    private final HConnection connection;
    private final NitroNettySessionProvider clientSessionProvider;
    private final NitroNettySessionProvider serverSessionProvider;
    private final NitroPacketHandler clientPacketHandler;
    private final NitroPacketHandler serverPacketHandler;
    private final NitroPacketQueue packetQueue;
    private final AtomicBoolean shutdownLock;
    private final AtomicBoolean isAborting;

    private NitroPacketModifier packetModifier;
    private volatile boolean isHandshakeComplete;

    public NitroWebsocketHandler(HClient clientType, HProxySetter proxySetter,
                                 HStateSetter stateSetter, HConnection connection) {
        this.clientType = clientType;
        this.proxySetter = proxySetter;
        this.stateSetter = stateSetter;
        this.connection = connection;

        this.clientSessionProvider = new NitroNettySessionProvider();
        this.clientPacketHandler = new NitroPacketHandler(
                HMessage.Direction.TOCLIENT,
                this.clientSessionProvider,
                connection.getExtensionHandler(),
                connection.getTrafficObservables()
        );

        this.serverSessionProvider = new NitroNettySessionProvider();
        this.serverPacketHandler = new NitroPacketHandler(
                HMessage.Direction.TOSERVER,
                this.serverSessionProvider,
                connection.getExtensionHandler(),
                connection.getTrafficObservables()
        );

        this.packetQueue = new NitroPacketQueue(this.serverPacketHandler);
        this.shutdownLock = new AtomicBoolean();
        this.isAborting = new AtomicBoolean(false);
    }

    @Override
    public void onConnected(NitroHotel hotel, String websocketUrl, String release,
                            Channel client, Channel server) {
        logger.info("{} websocket connected", clientType);

        final HProxy proxy = createProxy(websocketUrl, release);
        setupSessions(hotel, websocketUrl, proxy.getPacketInfoManager(), client, server);
        proxySetter.setProxy(proxy);

        connection.getStateObservable().addListener(this);
        stateSetter.setState(HState.CONNECTED);
    }

    private void setupSessions(NitroHotel hotel, String websocketUrl,
                               PacketInfoManager packetInfoManager, Channel client, Channel server) {
        final NitroNettySession clientSession = new NitroNettySession(client);
        final NitroNettySession serverSession = new NitroNettySession(server);

        if (hotel != null) {
            final NitroPacketModifier modifier = hotel.createPacketModifier(websocketUrl, packetInfoManager);

            if (modifier != null) {
                this.packetModifier = modifier;

                clientSession.setModifier(data -> this.packetModifier.gearthToClient(data));
                serverSession.setModifier(data -> this.packetModifier.gearthToServer(data));
            }

            logger.info("Using {} configuration for {}", hotel.getName(), clientType);
        } else {
            logger.info("Using default nitro configuration");
        }

        this.clientSessionProvider.setSession(clientSession);
        this.serverSessionProvider.setSession(serverSession);
    }

    private HProxy createProxy(String websocketUrl, String release) {
        final HProxy proxy;
        final String identifier;

        if (clientType == HClient.HTML5) {
            final URI endpoint = URI.create(websocketUrl);
            final String host = endpoint.getHost();
            int port = endpoint.getPort();

            if (port == -1) {
                port = "wss".equalsIgnoreCase(endpoint.getScheme()) ? 443 : 80;
            }

            proxy = new HProxy(clientType, host, host, port, port, "");
            identifier = clientType.name();
        } else {
            proxy = new HProxy(clientType, "", "", -1, -1, "");
            identifier = NitroConstants.WEBSOCKET_CLIENT_IDENTIFIER;
        }

        proxy.verifyProxy(clientPacketHandler, serverPacketHandler, release, identifier);
        return proxy;
    }

    @Override
    public void onHandshakeComplete() {
        logger.info("Websocket handshake completed");

        this.isHandshakeComplete = true;

        try {
            packetQueue.flushAndAct();
        } catch (IOException e) {
            logger.error("Failed to flush packet queue after handshake", e);
        }
    }

    @Override
    public void onClose() {
        logger.info("Websocket disconnected");

        shutdownProxy();
    }

    @Override
    public void onClientMessage(final byte[] buffer) {
        final NitroPacketEvent event = new NitroPacketEvent(buffer);

        if (this.packetModifier != null) {
            try {
                this.packetModifier.clientToGearth(event);
            } catch (Exception e) {
                logger.error("Failed to modify clientToGearth packet", e);
                shutdownProxy();
                return;
            }
        }

        if (event.cancel) {
            return;
        }

        this.packetQueue.enqueue(event.buffer, event.bypass);

        if (this.isHandshakeComplete) {
            try {
                this.packetQueue.flushAndAct();
            } catch (IOException e) {
                logger.error("Failed to handle client packet", e);
            }
        }
    }

    @Override
    public void onServerMessage(final byte[] buffer) {
        final NitroPacketEvent event = new NitroPacketEvent(buffer);

        if (this.packetModifier != null) {
            try {
                this.packetModifier.serverToGearth(event);
            } catch (Exception e) {
                logger.error("Failed to modify serverToGearth packet", e);
                shutdownProxy();
                return;
            }
        }

        if (event.cancel) {
            return;
        }

        try {
            if (event.bypass) {
                this.clientPacketHandler.sendToStream(event.buffer);
            } else {
                this.clientPacketHandler.act(event.buffer);
            }
        } catch (IOException e) {
            logger.error("Failed to handle server packet", e);
        }
    }

    /**
     * Shut down all connections and reset the program state.
     */
    public void shutdownProxy() {
        if (!shutdownLock.compareAndSet(false, true)) {
            return;
        }

        this.proxySetter.setProxy(null);

        if (!this.isAborting.get()) {
            this.stateSetter.setState(HState.ABORTING);
        }
    }

    @Override
    public void stateChanged(HState oldState, HState newState) {
        if (newState == HState.ABORTING || newState == HState.NOT_CONNECTED) {
            this.isAborting.set(true);
            this.connection.getStateObservable().removeListener(this);
        }
    }
}
