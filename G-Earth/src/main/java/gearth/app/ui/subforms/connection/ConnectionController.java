package gearth.app.ui.subforms.connection;

import gearth.app.GEarth;
import gearth.app.misc.Cacher;
import gearth.app.protocol.HConnection;
import gearth.app.protocol.connection.HState;
import gearth.app.protocol.connection.proxy.ProxyProviderFactory;
import gearth.app.ui.SubForm;
import gearth.app.ui.translations.TranslatableString;
import gearth.protocol.connection.HClient;
import gearth.services.Constants;
import javafx.application.Platform;
import javafx.event.ActionEvent;
import javafx.scene.control.*;
import javafx.scene.layout.GridPane;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class ConnectionController extends SubForm {

    public static final String CLIENT_CACHE_KEY = "last_client_mode";
    private static final String CONNECTION_INFO_CACHE_KEY = "last_connection_settings";
    private static final String AUTODETECT_CACHE = "auto_detect";
    private static final String HOST_CACHE = "host";
    private static final String PORT_CACHE = "port";
    private static final String KEEP_RUNNING_IN_BACKGROUND_CACHE_KEY = "keep_running_in_background";

    public GridPane grd_clientSelection;
    public ToggleGroup tgl_clientMode;
    public RadioButton rd_flash;
    public RadioButton rd_html5;
    public RadioButton rd_origins;
    public RadioButton rd_unity;
    public RadioButton rd_nitro;

    public ComboBox<String> inpPort;
    public ComboBox<String> inpHost;
    public Button btnConnect;
    public Label lblInpPort, lblInpHost, lblPort, lblHost;
    public Label lblHotelVersion, lblClient, lblStateHead, lblState;
    public TextField outHost;
    public TextField outPort;
    public CheckBox cbx_autodetect;
    public CheckBox cbx_keepRunningInBackground;
    public TextField txtfield_hotelversion;

    private final Object lock = new Object();
    private volatile int inputInitCount = 0;
    private volatile int connectionInitCount = 0;

    private TranslatableString connect, state;

    public void initialize() {
        JSONObject cache = Cacher.getCacheContents();
        HClient lastClient = cache.optEnum(HClient.class, CLIENT_CACHE_KEY, HClient.FLASH);
        initClientSelection(lastClient);

        if (cache.has(KEEP_RUNNING_IN_BACKGROUND_CACHE_KEY)) {
            cbx_keepRunningInBackground.setSelected(cache.getBoolean(KEEP_RUNNING_IN_BACKGROUND_CACHE_KEY));
        }

        initConnectionInputs((JSONObject) cache.opt(CONNECTION_INFO_CACHE_KEY));
        updateInputsWhenReady();
        connectWhenReady();
        initLanguageBinding();
    }

    private void initClientSelection(HClient lastClient) {
        rd_flash.setUserData(HClient.FLASH);
        rd_html5.setUserData(HClient.HTML5);
        rd_origins.setUserData(HClient.SHOCKWAVE);
        rd_unity.setUserData(HClient.UNITY);
        rd_nitro.setUserData(HClient.NITRO);

        for (Toggle toggle : tgl_clientMode.getToggles()) {
            if (toggle.getUserData() == lastClient) {
                tgl_clientMode.selectToggle(toggle);
                break;
            }
        }

        Constants.UNITY_PACKETS = rd_unity.isSelected();
        tgl_clientMode.selectedToggleProperty().addListener(observable -> {
            changeClientMode();
            Constants.UNITY_PACKETS = rd_unity.isSelected();
        });
    }

    private void initConnectionInputs(JSONObject connectionSettings) {
        String savedHost = null;
        String savedPort = null;

        if (connectionSettings != null) {
            savedHost = connectionSettings.getString(HOST_CACHE);
            savedPort = Integer.toString(connectionSettings.getInt(PORT_CACHE));
            cbx_autodetect.setSelected(connectionSettings.getBoolean(AUTODETECT_CACHE));
        }

        inpPort.getEditor().textProperty().addListener(observable -> updateInputUI());
        cbx_autodetect.selectedProperty().addListener(observable -> updateInputUI());

        List<String> knownHosts = ProxyProviderFactory.getAllHosts();
        Set<String> hosts = new HashSet<>();
        Set<String> ports = new HashSet<>();

        for (String address : knownHosts) {
            String[] hostAndPort = address.split(":");
            hosts.add(hostAndPort[0]);
            ports.add(hostAndPort[1]);
        }

        List<String> hostsSorted = new ArrayList<>(hosts);
        hostsSorted.sort(String::compareTo);

        List<String> portsSorted = new ArrayList<>(ports);
        portsSorted.sort(String::compareTo);

        inpPort.getItems().addAll(portsSorted);
        inpHost.getItems().addAll(hostsSorted);

        int portIndex = Math.max(portsSorted.indexOf(savedPort), 0);
        int hostIndex = Math.max(hostsSorted.indexOf(savedHost), 0);
        inpPort.getSelectionModel().select(portIndex);
        inpHost.getSelectionModel().select(hostIndex);
    }

    @Override
    public void onParentSet() {
        updateInputsWhenReady();

        getHConnection().getStateObservable().addListener((oldState, newState) -> {
            Platform.runLater(() -> updateConnectionState(oldState, newState));
        });

        Platform.runLater(this::updateInputUI);
        connectWhenReady();
    }

    // Both the FXML controls and the parent controller must be available.
    private void updateInputsWhenReady() {
        synchronized (lock) {
            inputInitCount++;
            if (inputInitCount == 2) {
                Platform.runLater(this::updateInputUI);
            }
        }
    }

    private synchronized void connectWhenReady() {
        connectionInitCount++;
        if (connectionInitCount == 2) {
            connectFromArguments();
        }
    }

    private void updateInputUI() {
        if (parentController == null) {
            return;
        }

        HState connectionState = getHConnection().getState();
        boolean disconnected = connectionState == HState.NOT_CONNECTED;
        boolean flashSelected = useFlash();
        boolean manualConnection = flashSelected && !cbx_autodetect.isSelected();

        grd_clientSelection.setDisable(!disconnected);
        txtfield_hotelversion.setText(getHConnection().getHotelVersion());

        btnConnect.setDisable(connectionState == HState.PREPARING || connectionState == HState.ABORTING);

        if (manualConnection && !btnConnect.isDisable()) {
            try {
                int port = Integer.parseInt(inpPort.getEditor().getText());
                btnConnect.setDisable(port < 0 || port > 65535);
            } catch (Exception e) {
                btnConnect.setDisable(true);
            }
        }

        cbx_autodetect.setDisable(!flashSelected);
        outHost.setDisable(!flashSelected);
        outPort.setDisable(!flashSelected);

        boolean disableHostAndPort = !manualConnection || !disconnected;
        inpHost.setDisable(disableHostAndPort);
        inpPort.setDisable(disableHostAndPort);
    }

    private void updateConnectionState(HState oldState, HState newState) {
        updateInputUI();

        if (newState == HState.NOT_CONNECTED) {
            state.setKey(0, "tab.connection.state.notconnected");
            connect.setKey(0, "tab.connection.button.connect");
            outHost.setText("");
            outPort.setText("");
        } else if (oldState == HState.NOT_CONNECTED) {
            connect.setKey(0, "tab.connection.button.abort");
        }

        if (newState == HState.WAITING_FOR_CLIENT) {
            state.setKey(0, "tab.connection.state.waiting");
        } else if (newState == HState.CONNECTED) {
            state.setKey(0, "tab.connection.state.connected");
            if (useFlash()) {
                outHost.setText(getHConnection().getDomain());
                outPort.setText(Integer.toString(getHConnection().getServerPort()));
                saveConnectionSettings();
            }
        }
    }

    private void saveConnectionSettings() {
        JSONObject connectionSettings = new JSONObject();
        connectionSettings.put(AUTODETECT_CACHE, cbx_autodetect.isSelected());
        connectionSettings.put(HOST_CACHE, inpHost.getEditor().getText());
        connectionSettings.put(PORT_CACHE, Integer.parseInt(inpPort.getEditor().getText()));
        Cacher.put(CONNECTION_INFO_CACHE_KEY, connectionSettings);
    }

    private void connectFromArguments() {
        String connectMode = GEarth.getArgument("--connect", "-c");
        if (connectMode == null) {
            return;
        }

        RadioButton clientButton = switch (connectMode) {
            case "flash" -> rd_flash;
            case "html5" -> rd_html5;
            case "origins" -> rd_origins;
            case "unity" -> rd_unity;
            case "nitro" -> rd_nitro;
            default -> null;
        };

        if (clientButton == null) {
            return;
        }

        Platform.runLater(() -> {
            clientButton.setSelected(true);
            if (clientButton == rd_flash) {
                applyFlashArguments();
            }

            btnConnect.fire();
        });
    }

    private void applyFlashArguments() {
        String host = GEarth.getArgument("--host");
        String port = GEarth.getArgument("--port");
        boolean autoDetect = host == null || port == null;

        cbx_autodetect.setSelected(autoDetect);
        if (!autoDetect) {
            selectInput(inpHost, host);
            selectInput(inpPort, port);
        }
    }

    private void selectInput(ComboBox<String> input, String value) {
        if (!input.getItems().contains(value)) {
            input.getItems().add(value);
        }

        input.getSelectionModel().select(value);

        // The editor doesn't reflect the selection until the control has a skin.
        input.getEditor().setText(value);
    }

    public void btnConnect_clicked(ActionEvent actionEvent) {
        HConnection connection = getHConnection();
        if (connection.getState() != HState.NOT_CONNECTED) {
            connection.abort();
            return;
        }

        Toggle selected = tgl_clientMode.getSelectedToggle();
        if (selected == null) {
            return;
        }

        HClient client = (HClient) selected.getUserData();
        btnConnect.setDisable(true);

        if (HConnection.DEBUG) {
            System.out.println("connecting");
        }

        // Read the controls on the JavaFX thread before starting the connection.
        if (client == HClient.FLASH && !cbx_autodetect.isSelected()) {
            String host = inpHost.getEditor().getText();
            int port = Integer.parseInt(inpPort.getEditor().getText());
            new Thread(() -> connection.start(client, host, port)).start();
        } else {
            new Thread(() -> connection.start(client)).start();
        }
    }

    @Override
    protected void onExit() {
        Toggle selected = tgl_clientMode.getSelectedToggle();
        if (selected != null) {
            Cacher.put(CLIENT_CACHE_KEY, selected.getUserData());
        }

        Cacher.put(KEEP_RUNNING_IN_BACKGROUND_CACHE_KEY, cbx_keepRunningInBackground.isSelected());
        getHConnection().abort();
    }

    public void changeClientMode() {
        updateInputUI();
    }

    private boolean useFlash() {
        return rd_flash.isSelected();
    }

    public boolean isKeepRunningInBackground() {
        return cbx_keepRunningInBackground.isSelected();
    }

    private void initLanguageBinding() {
        TranslatableString port = new TranslatableString("%s", "tab.connection.port");
        TranslatableString host = new TranslatableString("%s", "tab.connection.host");
        lblInpPort.textProperty().bind(port);
        lblInpHost.textProperty().bind(host);
        lblPort.textProperty().bind(port);
        lblHost.textProperty().bind(host);

        cbx_autodetect.textProperty().bind(new TranslatableString("%s", "tab.connection.autodetect"));
        connect = new TranslatableString("%s", "tab.connection.button.connect");
        btnConnect.textProperty().bind(connect);
        lblHotelVersion.textProperty().bind(new TranslatableString("%s", "tab.connection.version"));

        lblClient.textProperty().bind(new TranslatableString("%s", "tab.connection.client"));
        rd_flash.textProperty().bind(new TranslatableString("%s", "tab.connection.client.flash"));
        rd_html5.textProperty().bind(new TranslatableString("%s", "tab.connection.client.html5"));
        rd_origins.textProperty().bind(new TranslatableString("%s", "tab.connection.client.origins"));
        rd_unity.textProperty().bind(new TranslatableString("%s", "tab.connection.client.unity"));
        rd_nitro.textProperty().bind(new TranslatableString("%s", "tab.connection.client.nitro"));

        lblStateHead.textProperty().bind(new TranslatableString("%s", "tab.connection.state"));
        state = new TranslatableString("%s", "tab.connection.state.notconnected");
        lblState.textProperty().bind(state);

        cbx_keepRunningInBackground.textProperty().bind(
                new TranslatableString("%s", "tab.connection.options.keeprunninginbackground"));
    }
}
