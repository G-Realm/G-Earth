package gearth.app.protocol.connection.proxy.nitro;

import gearth.app.protocol.HConnection;
import gearth.app.protocol.StateChangeListener;
import gearth.app.protocol.connection.HProxySetter;
import gearth.app.protocol.connection.HState;
import gearth.app.protocol.connection.HStateSetter;
import gearth.app.protocol.connection.proxy.ProxyProvider;
import gearth.app.protocol.connection.proxy.http.HttpProxyManager;
import gearth.app.protocol.connection.proxy.nitro.http.NitroHttpProxyIntercept;
import gearth.app.protocol.connection.proxy.nitro.websocket.NitroWebsocketHandler;
import gearth.app.services.nitro.NitroHotelManager;
import gearth.protocol.connection.HClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

public class NitroProxyProvider implements ProxyProvider, StateChangeListener {

    private static final Logger logger = LoggerFactory.getLogger(NitroProxyProvider.class);

    private final HStateSetter stateSetter;
    private final HConnection connection;
    private final NitroHotelManager nitroHotelManager;
    private final NitroWebsocketHandler nitroWebsocketHandler;
    private final HttpProxyManager nitroHttpProxy;
    private final AtomicBoolean abortLock;

    public NitroProxyProvider(HClient clientType, HProxySetter proxySetter, HStateSetter stateSetter, HConnection connection) {
        this.stateSetter = stateSetter;
        this.connection = connection;
        this.nitroHotelManager = new NitroHotelManager(clientType);
        this.nitroWebsocketHandler = new NitroWebsocketHandler(clientType, proxySetter, stateSetter, connection);
        this.nitroHttpProxy = new HttpProxyManager();
        this.abortLock = new AtomicBoolean();
    }

    @Override
    public void start() throws IOException {
        connection.getStateObservable().addListener(this);

        logger.info("Starting {} HTTP proxy", nitroHotelManager.getClientType());

        final NitroHttpProxyIntercept intercept = new NitroHttpProxyIntercept(nitroHotelManager, nitroWebsocketHandler);

        if (!nitroHttpProxy.start(intercept)) {
            logger.error("Failed to start {} proxy", nitroHotelManager.getClientType());
            abort();
            return;
        }

        logger.info("{} HTTP proxy started", nitroHotelManager.getClientType());

        stateSetter.setState(HState.WAITING_FOR_CLIENT);
    }

    @Override
    public void abort() {
        if (!abortLock.compareAndSet(false, true)) {
            return;
        }

        logger.info("Aborting {} proxy", nitroHotelManager.getClientType());

        stateSetter.setState(HState.ABORTING);

        new Thread(() -> {
            logger.info("Stopping {} HTTP proxy", nitroHotelManager.getClientType());

            try {
                nitroHttpProxy.stop();
            } catch (Exception e) {
                logger.error("Failed to stop {} HTTP proxy", nitroHotelManager.getClientType(), e);
            }

            stateSetter.setState(HState.NOT_CONNECTED);

            connection.getStateObservable().removeListener(this);

            logger.info("{} proxy stopped", nitroHotelManager.getClientType());
        }).start();
    }

    @Override
    public void stateChanged(HState oldState, HState newState) {
        if (oldState == HState.WAITING_FOR_CLIENT && newState == HState.CONNECTED) {
            // Stop routing new browser requests through the proxy while keeping the game socket open.
            nitroHttpProxy.pause();
            logger.info("{} proxy paused", nitroHotelManager.getClientType());
        }

        // The WebSocket handler also requests an abort when the game socket closes.
        if (newState == HState.ABORTING) {
            abort();
        }
    }
}
