package gearth.app.protocol;

import gearth.app.misc.OSValidator;
import gearth.app.protocol.connection.HProxy;
import gearth.app.protocol.connection.HState;
import gearth.app.protocol.connection.packetsafety.PacketSafetyManager;
import gearth.app.protocol.connection.packetsafety.SafePacketsContainer;
import gearth.app.protocol.connection.proxy.ProxyProvider;
import gearth.app.protocol.connection.proxy.ProxyProviderFactory;
import gearth.app.protocol.connection.proxy.flash.macos.MacOSFlashClientPreparation;
import gearth.app.protocol.connection.proxy.flash.unix.LinuxRawIpFlashProxyProvider;
import gearth.app.protocol.packethandler.PacketHandler;
import gearth.app.services.extension_handler.ExtensionHandler;
import gearth.misc.listenerpattern.Observable;
import gearth.protocol.HMessage;
import gearth.protocol.HPacket;
import gearth.protocol.connection.HClient;
import gearth.services.packet_info.PacketInfoManager;

import java.io.IOException;
import java.util.function.Consumer;

public class HConnection {

    public static volatile boolean DECRYPTPACKETS = true;
    public static volatile boolean DEBUG = false;

    private volatile ExtensionHandler extensionHandler = null;

    private volatile Observable<TrafficListener>[] trafficObservables = new Observable[]{
            new Observable<TrafficListener>(),
            new Observable<TrafficListener>(),
            new Observable<TrafficListener>()
    };
    private volatile Observable<StateChangeListener> stateObservable = new Observable<>();
    private volatile Observable<Consumer<Boolean>> developerModeChangeObservable = new Observable<>();

    private volatile HState state = HState.NOT_CONNECTED;
    private volatile HProxy proxy = null;

    private ProxyProviderFactory proxyProviderFactory;
    private ProxyProvider proxyProvider = null;

    private volatile boolean developerMode = false;

    public HConnection() {
        proxyProviderFactory = new ProxyProviderFactory(
                proxy -> this.proxy = proxy,
                this::setState,
                this
        );

        PacketSafetyManager.PACKET_SAFETY_MANAGER.initialize(this);
    }

    public HState getState() {
        return state;
    }

    private void setState(HState state) {
        if (state != this.state) {
            HState previousState = this.state;
            this.state = state;
            stateObservable.fireEvent(listener -> listener.stateChanged(previousState, state));
        }
    }

    // Autodetect the hotel.
    public void start(HClient client) {
        if (!prepareClient(client)) {
            return;
        }

        proxyProvider = proxyProviderFactory.provide(client);
        startMITM();
    }

    // Connect to a manually selected hotel.
    public void start(HClient client, String host, int port) {
        if (!prepareClient(client)) {
            return;
        }

        proxyProvider = proxyProviderFactory.provide(client, host, port);
        startMITM();
    }

    private boolean prepareClient(HClient client) {
        boolean prepared = client != HClient.FLASH
                || !DECRYPTPACKETS
                || !OSValidator.isMac()
                || MacOSFlashClientPreparation.prepare();

        if (!prepared) {
            // Restore the idle UI after a failed preflight.
            setState(HState.ABORTING);
            setState(HState.NOT_CONNECTED);
        }

        return prepared;
    }

    public void startUnity() {
        start(HClient.UNITY);
    }

    public void startNitro() {
        start(HClient.NITRO);
    }

    private void startMITM() {
        try {
            if (proxyProvider != null) {
                proxyProvider.start();
            } else {
                // Trigger a UI update when no provider is available.
                setState(HState.ABORTING);
                setState(HState.NOT_CONNECTED);
            }
        } catch (IOException e) {
            e.printStackTrace();
            setState(HState.ABORTING);
            setState(HState.NOT_CONNECTED);
        }
    }

    public void abort() {
        if (proxyProvider != null) {
            proxyProvider.abort();
            proxyProvider = null;
        }
    }

    public Observable<StateChangeListener> getStateObservable() {
        return stateObservable;
    }

    /**
     * 3 orders:
     * 0 = before modification  ¹
     * 1 = modification
     * 2 = after modification   ¹
     *
     * ¹don't edit the packet (block, replace)
     */
    public void addTrafficListener(int order, TrafficListener listener) {
        ((Observable<TrafficListener>) trafficObservables[order]).addListener(listener);
    }

    public void removeTrafficListener(TrafficListener listener) {
        ((Observable<TrafficListener>) trafficObservables[0]).removeListener(listener);
        ((Observable<TrafficListener>) trafficObservables[1]).removeListener(listener);
        ((Observable<TrafficListener>) trafficObservables[2]).removeListener(listener);
    }

    public void setExtensionHandler(ExtensionHandler handler) {
        this.extensionHandler = handler;
    }

    public ExtensionHandler getExtensionHandler() {
        return extensionHandler;
    }

    public Observable<TrafficListener>[] getTrafficObservables() {
        return trafficObservables;
    }

    public int getCurrentIndex() {
        HProxy proxy = this.proxy;
        if (proxy == null) {
            return 0;
        }

        PacketHandler inHandler = proxy.getInHandler();
        return inHandler == null ? 0 : inHandler.getCurrentIndex();
    }

    public void notifyTrafficListeners(int order, HMessage message) {
        ((Observable<TrafficListener>) trafficObservables[order]).fireEvent(listener -> {
            message.getPacket().resetReadIndex();
            listener.onCapture(message);
        });
        message.getPacket().resetReadIndex();
    }

    public int getServerPort() {
        if (proxy == null) {
            return -1;
        }

        return proxy.getIntercept_port();
    }

    public String getServerHost() {
        if (proxy == null) {
            return "<auto-detect>";
        }

        return proxy.getActual_domain();
    }

    public String getDomain() {
        if (proxy == null) {
            return "<auto-detect>";
        }

        return proxy.getInput_domain();
    }

    public boolean sendToClient(HPacket packet) {
        if (!canSendPacket(HMessage.Direction.TOCLIENT, packet)) {
            return false;
        }

        return proxy.sendToClient(packet);
    }

    public boolean sendToServer(HPacket packet) {
        if (!canSendPacket(HMessage.Direction.TOSERVER, packet)) {
            return false;
        }

        return proxy.sendToServer(packet);
    }

    public boolean canSendPacket(HMessage.Direction direction, HPacket packet) {
        return isPacketSendingAllowed(direction, packet)
                && (developerMode || isPacketSendingSafe(direction, packet));
    }

    public boolean isPacketSendingAllowed(HMessage.Direction direction, HPacket packet) {
        if (state != HState.CONNECTED || proxy == null || packet.isCorrupted()) {
            return false;
        }

        if (!packet.isPacketComplete()) {
            PacketInfoManager packetInfoManager = getPacketInfoManager();
            packet.completePacket(packetInfoManager);

            return packet.isPacketComplete()
                    && (packet.canSendToClient() || direction != HMessage.Direction.TOCLIENT)
                    && (packet.canSendToServer() || direction != HMessage.Direction.TOSERVER);
        }

        return true;
    }

    public boolean isPacketSendingSafe(HMessage.Direction direction, HPacket packet) {
        // isPacketSendingAllowed already prevents sends while disconnected.
        if (proxy == null) {
            return true;
        }

        String hotelVersion = proxy.getHotelVersion();
        if (hotelVersion == null) {
            return true;
        }

        SafePacketsContainer packetsContainer = PacketSafetyManager.PACKET_SAFETY_MANAGER
                .getPacketContainer(hotelVersion);

        return packetsContainer.isPacketSafe(packet.headerId(), direction);
    }

    public void setDeveloperMode(boolean developerMode) {
        this.developerMode = developerMode;
        developerModeChangeObservable.fireEvent(listener -> listener.accept(developerMode));
    }

    public void onDeveloperModeChange(Consumer<Boolean> onChange) {
        developerModeChangeObservable.addListener(onChange);
    }

    public String getClientHost() {
        if (proxy == null) {
            return "";
        }

        return proxy.getIntercept_host();
    }

    public int getClientPort() {
        if (proxy == null) {
            return -1;
        }

        return proxy.getIntercept_port();
    }

    public String getHotelVersion() {
        if (proxy == null) {
            return "";
        }

        return proxy.getHotelVersion();
    }

    public String getClientIdentifier() {
        if (proxy == null) {
            return "";
        }

        return proxy.getClientIdentifier();
    }

    public HClient getClientType() {
        if (proxy == null) {
            return null;
        }

        return proxy.getHClient();
    }

    public PacketInfoManager getPacketInfoManager() {
        if (proxy == null) {
            return null;
        }

        return proxy.getPacketInfoManager();
    }

    public boolean isRawIpMode() {
        // WindowsRawIpProxyProvider extends LinuxRawIpProxyProvider.
        return proxyProvider != null && proxyProvider instanceof LinuxRawIpFlashProxyProvider;
    }

    public ProxyProvider getProxyProvider() {
        return proxyProvider;
    }
}
