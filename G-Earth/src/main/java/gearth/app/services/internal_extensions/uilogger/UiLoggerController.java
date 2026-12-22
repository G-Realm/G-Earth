package gearth.app.services.internal_extensions.uilogger;

import gearth.app.misc.Cacher;
import gearth.app.services.internal_extensions.uilogger.hexdumper.Hexdump;
import gearth.services.packet_info.PacketInfo;
import gearth.protocol.HMessage;
import gearth.protocol.HPacket;
import gearth.app.ui.subforms.logger.loggerdisplays.PacketLogger;
import gearth.app.ui.translations.LanguageBundle;
import gearth.app.ui.translations.TranslatableString;
import javafx.animation.PauseTransition;
import javafx.application.Platform;
import javafx.event.ActionEvent;
import javafx.fxml.Initializable;
import javafx.scene.Cursor;
import javafx.scene.control.*;
import javafx.scene.input.Clipboard;
import javafx.scene.input.ClipboardContent;
import javafx.scene.input.MouseButton;
import javafx.scene.input.MouseEvent;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.FlowPane;
import javafx.stage.FileChooser;
import javafx.stage.Stage;
import javafx.util.Duration;
import org.bouncycastle.util.encoders.Hex;
import org.fxmisc.flowless.VirtualizedScrollPane;
import org.fxmisc.richtext.CharacterHit;
import org.fxmisc.richtext.StyleClassedTextArea;
import org.fxmisc.richtext.model.ReadOnlyStyledDocument;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.net.URL;
import java.util.*;
import java.util.stream.Collectors;

public class UiLoggerController implements Initializable {

    private static final String LOGGER_SETTINGS_CACHE = "LOGGER_SETTINGS";

    public FlowPane flowPane;
    public BorderPane borderPane;
    public Label lblViewIncoming;
    public Label lblViewOutgoing;

    public CheckMenuItem chkViewIncoming;
    public CheckMenuItem chkViewOutgoing;
    public CheckMenuItem chkDisplayStructure;
    public Label lblAutoScroll;
    public CheckMenuItem chkAutoscroll;
    public CheckMenuItem chkCopyButton;
    public CheckMenuItem chkPauseOnHover;
    public CheckMenuItem chkCopyStructure;
    public CheckMenuItem chkCopyLegacy;
    public CheckMenuItem chkCopyHex;
    public CheckMenuItem chkCopyRawHex;
    public CheckMenuItem chkCopyName;
    public CheckMenuItem chkCopyHash;
    public CheckMenuItem chkCopyId;
    public CheckMenuItem chkSkipBigPackets;
    public CheckMenuItem chkMessageName;
    public CheckMenuItem chkMessageHash;
    public CheckMenuItem chkMessageId;
    public Label lblPacketInfo;
    public CheckMenuItem chkAlwaysOnTop;

    public CheckMenuItem chkOpenOnConnect;
    public CheckMenuItem chkResetOnConnect;
    public CheckMenuItem chkHideOnDisconnect;
    public CheckMenuItem chkResetOnDisconnect;

    private final static int FILTER_AMOUNT_THRESHOLD_L = 15;
    private final static int FILTER_AMOUNT_THRESHOLD_M = 9;
    private final static int FILTER_AMOUNT_THRESHOLD_H = 4;
    private final static int FILTER_AMOUNT_THRESHOLD_U = 2;
    private final static int FILTER_TIME_THRESHOLD = 5000;

    public RadioMenuItem chkAntiSpam_none;
    public RadioMenuItem chkAntiSpam_low;
    public RadioMenuItem chkAntiSpam_medium;
    public RadioMenuItem chkAntiSpam_high;
    public RadioMenuItem chkAntiSpam_ultra;
    public Label lblFiltered;
    public CheckMenuItem chkTimestamp;

    public CheckMenuItem chkReprLegacy;
    public CheckMenuItem chkReprHex;
    public CheckMenuItem chkReprRawHex;
    public CheckMenuItem chkShowExtensionPackets;
    public MenuItem menuItem_clear, menuItem_exportAll;

    private Map<Integer, LinkedList<Long>> filterTimestamps = new HashMap<>();

    private StyleClassedTextArea area;
    private final List<LogControl> controls = new ArrayList<>();
    private volatile boolean mouseOverArea = false;
    private LogControl pressedControl;
    private int pressIndex;
    private boolean dragged;

    private Stage stage;

    private int filteredAmount = 0;

    private volatile boolean initialized = false;
    private final List<Element> appendLater = new ArrayList<>();

    private List<MenuItem> allMenuItems = new ArrayList<>();
    private UiLogger uiLogger;

    public Menu menu_window, menu_window_onConnect, menu_window_onDisconnect, menu_view, menu_packets,
            menu_packets_details, menu_packets_details_byteRep, menu_packets_details_message, menu_packets_antiSpam;

    private TranslatableString viewIncoming, viewOutgoing, autoScroll, packetInfo, filtered;

    private boolean isSelected(MenuItem item) {
        if (item instanceof CheckMenuItem) {
            return ((CheckMenuItem)item).isSelected();
        }
        if (item instanceof RadioMenuItem) {
            return ((RadioMenuItem)item).isSelected();
        }
        return false;
    }

    private void setSelected(MenuItem item, boolean selected) {
        if (item instanceof CheckMenuItem) {
            ((CheckMenuItem)item).setSelected(selected);
        }
        if (item instanceof RadioMenuItem) {
            ((RadioMenuItem)item).setSelected(selected);
        }
    }


    private void saveAllMenuItems() {
        List<Boolean> selection = new ArrayList<>();
        for (MenuItem menuItem : allMenuItems) {
            selection.add(isSelected(menuItem));
        }

        Cacher.put(LOGGER_SETTINGS_CACHE, selection);
    }

    private void loadAllMenuItems() {
        List<Object> selectedMenuItems = Cacher.getList(LOGGER_SETTINGS_CACHE);

        if (selectedMenuItems == null) {
            return;
        }

        if (selectedMenuItems.size() != allMenuItems.size()) {
            saveAllMenuItems();
            return;
        }

        for (int i = 0; i < selectedMenuItems.size(); i++) {
            boolean isSelected = (boolean) selectedMenuItems.get(i);
            setSelected(allMenuItems.get(i), isSelected);
        }
    }

    @Override
    public void initialize(URL arg0, ResourceBundle arg1) {
        allMenuItems.addAll(Arrays.asList(
                chkViewIncoming, chkViewOutgoing, chkDisplayStructure, chkAutoscroll,
                chkSkipBigPackets, chkMessageName, chkMessageHash, chkMessageId,
                chkOpenOnConnect, chkResetOnConnect, chkHideOnDisconnect, chkResetOnDisconnect,
                chkAntiSpam_none, chkAntiSpam_low, chkAntiSpam_medium, chkAntiSpam_high, chkAntiSpam_ultra,
                chkTimestamp, chkReprHex, chkReprLegacy, chkReprRawHex,
                chkCopyButton, chkPauseOnHover,
                chkCopyStructure, chkCopyLegacy, chkCopyHex, chkCopyRawHex,
                chkCopyName, chkCopyHash, chkCopyId,
                chkShowExtensionPackets
        ));
        loadAllMenuItems();

        for (MenuItem item : allMenuItems) {
            item.setOnAction(event -> {
                saveAllMenuItems();
                updateLoggerInfo();
            });
        }

        area = new StyleClassedTextArea();
        area.getStyleClass().add("dark");
        area.setWrapText(true);
        area.setUndoManager(null);

        VirtualizedScrollPane<StyleClassedTextArea> vsPane = new VirtualizedScrollPane<>(area);
        borderPane.setCenter(vsPane);

        borderPane.hoverProperty().addListener((obs, was, hovering) -> {
            mouseOverArea = hovering;
            if (!hovering && shouldAutoscroll()) scrollToBottom();
        });
        area.addEventFilter(MouseEvent.MOUSE_PRESSED, e -> {
            pressedControl = null;
            dragged = false;
            if (e.getButton() != MouseButton.PRIMARY) return;
            CharacterHit hit = area.hit(e.getX(), e.getY());
            if (!hit.getCharacterIndex().isPresent()) return;
            LogControl control = controlAt(hit.getCharacterIndex().getAsInt());
            if (control != null) {
                pressedControl = control;
                pressIndex = hit.getInsertionIndex();
                e.consume();
            }
        });
        area.addEventFilter(MouseEvent.MOUSE_DRAGGED, e -> {
            if (pressedControl == null) return;
            int current = area.hit(e.getX(), e.getY()).getInsertionIndex();
            if (current != pressIndex) {
                dragged = true;
                area.selectRange(pressIndex, current);
            }
            e.consume();
        });
        area.addEventFilter(MouseEvent.MOUSE_RELEASED, e -> {
            LogControl control = pressedControl;
            pressedControl = null;
            if (control == null || e.getButton() != MouseButton.PRIMARY) return;
            if (!dragged) fireControl(control);
            e.consume();
        });
        area.setOnMouseMoved(e -> {
            CharacterHit hit = area.hit(e.getX(), e.getY());
            boolean overToken = hit.getCharacterIndex().isPresent() && controlAt(hit.getCharacterIndex().getAsInt()) != null;
            area.setCursor(overToken ? Cursor.HAND : Cursor.TEXT);
        });
        area.plainTextChanges().subscribe(change -> {
            int pos = change.getPosition();
            int removed = change.getRemoved().length();
            int delta = change.getInserted().length() - removed;
            int removeEnd = pos + removed;
            Iterator<LogControl> it = controls.iterator();
            while (it.hasNext()) {
                LogControl control = it.next();
                if (control.end <= pos) continue;
                if (control.start >= removeEnd) {
                    control.start += delta;
                    control.end += delta;
                } else {
                    it.remove();
                }
            }
        });

        synchronized (appendLater) {
            initialized = true;
            if (!appendLater.isEmpty()) {
                appendLog(appendLater);
                appendLater.clear();
            }
        }

        initLanguageBinding();
    }

    private static String cleanTextContent(String text) {
//        // strips off all non-ASCII characters
//        text = text.replaceAll("[^\\x00-\\x7F]", "");
//
//        // erases all the ASCII control characters
        text = text.replaceAll("[\\p{Cntrl}&&[^\n\t]]", "");

        // removes non-printable characters from Unicode
//        text = text.replaceAll("\\p{C}", "");

        return text.trim();
    }


    private boolean checkFilter(HPacket packet) {
        int headerId = packet.headerId();

        int threshold = chkAntiSpam_none.isSelected() ? 100000000 : (
                chkAntiSpam_low.isSelected() ? FILTER_AMOUNT_THRESHOLD_L : (
                        chkAntiSpam_medium.isSelected() ? FILTER_AMOUNT_THRESHOLD_M : (
                                chkAntiSpam_high.isSelected() ? FILTER_AMOUNT_THRESHOLD_H : FILTER_AMOUNT_THRESHOLD_U
                        )
                )
        );

        if (!filterTimestamps.containsKey(headerId)) {
            filterTimestamps.put(headerId, new LinkedList<>());
        }

        long queueRemoveThreshold = System.currentTimeMillis() - FILTER_TIME_THRESHOLD;
        LinkedList<Long> list = filterTimestamps.get(headerId);
        while (!list.isEmpty() && list.get(0) < queueRemoveThreshold) list.removeFirst();

        if (list.size() == threshold) list.removeFirst();
        list.add(System.currentTimeMillis());

        return list.size() >= threshold;
    }

    public void appendMessage(HPacket packet, int types, String extensionName) {
        boolean isBlocked = (types & PacketLogger.MESSAGE_TYPE.BLOCKED.getValue()) != 0;
        boolean isReplaced = (types & PacketLogger.MESSAGE_TYPE.REPLACED.getValue()) != 0;
        boolean isIncoming = (types & PacketLogger.MESSAGE_TYPE.INCOMING.getValue()) != 0;
        boolean isExtension = (types & PacketLogger.MESSAGE_TYPE.EXTENSION.getValue()) != 0;

        if (isExtension && !chkShowExtensionPackets.isSelected()) return;

        if (isIncoming && !isBlocked && !isReplaced) {
            boolean filter = checkFilter(packet);
            if (filter) {
                filteredAmount++;
                updateLoggerInfo();
                return;
            }
        }

        if (isIncoming && !chkViewIncoming.isSelected()) return;
        if (!isIncoming && !chkViewOutgoing.isSelected()) return;

        ArrayList<Element> elements = new ArrayList<>();

        boolean reprLegacy = chkReprLegacy.isSelected();
        boolean reprHex = chkReprHex.isSelected();
        boolean reprRawHex = chkReprRawHex.isSelected();
        boolean isSkipped = (reprLegacy || reprHex || reprRawHex) && chkSkipBigPackets.isSelected()
                && (packet.length() > 4000 || (packet.length() > 1000 && reprHex));
        boolean showControls = chkCopyButton.isSelected() && !isSkipped;
        byte[] controlBytes = showControls ? packet.toBytes() : null;
        HMessage.Direction controlDirection = isIncoming ? HMessage.Direction.TOCLIENT : HMessage.Direction.TOSERVER;
        boolean controlsPlaced = false;

        if (chkTimestamp.isSelected()) {
            elements.add(new Element(String.format("(%s: %d)\n", LanguageBundle.get("ext.logger.element.timestamp"), System.currentTimeMillis()), "timestamp"));
        }

        boolean packetInfoAvailable = uiLogger.getPacketInfoManager().getPacketInfoList().size() > 0;


        boolean addedSomeMessageInfo = false;

        if ((chkMessageName.isSelected() || chkMessageHash.isSelected()) && packetInfoAvailable) {
            List<PacketInfo> messages = uiLogger.getPacketInfoManager().getAllPacketInfoFromHeaderId(
                    (isIncoming ? HMessage.Direction.TOCLIENT : HMessage.Direction.TOSERVER),
                    packet.headerId()
            );
            List<String> names = messages.stream().map(PacketInfo::getName)
                    .filter(Objects::nonNull).distinct().collect(Collectors.toList());
            List<String> hashes = messages.stream().map(PacketInfo::getHash)
                    .filter(Objects::nonNull).distinct().collect(Collectors.toList());

            if (chkMessageName.isSelected() && names.size() > 0) {
                for (String name : names) {elements.add(new Element("["+name+"]", "messageinfo")); }
                addedSomeMessageInfo = true;
            }
            if (chkMessageHash.isSelected() && hashes.size() > 0) {
                for (String hash : hashes) {elements.add(new Element("["+hash+"]", "messageinfo")); }
                addedSomeMessageInfo = true;
            }
        }

        if (chkMessageId.isSelected()) {
            elements.add(new Element(String.format("[%d]", packet.headerId()), "messageinfo"));
            addedSomeMessageInfo = true;
        }

        if (addedSomeMessageInfo) {
            if (showControls) {
                elements.add(new Element(" ", ""));
                addControlTokens(elements, controlBytes, controlDirection);
                controlsPlaced = true;
            }
            elements.add(new Element("\n", ""));
        }

        addTag(elements, isBlocked, String.format("[%s]", LanguageBundle.get("ext.logger.element.blocked")), "blocked");
        addTag(elements, isReplaced, String.format("[%s]", LanguageBundle.get("ext.logger.element.replaced")), "replaced");
        addTag(elements, isExtension && extensionName != null, String.format("[Extension : %s]", extensionName), "extension");
        if (!elements.isEmpty() && !elements.get(elements.size() - 1).text.equals("\n")
                && !elements.get(elements.size() - 1).text.equals("")) {
            elements.add(new Element("\n", ""));
        }

        if (reprLegacy || reprHex || reprRawHex) {
            if (isSkipped) {
                elements.add(new Element(String.format("<%s>", LanguageBundle.get("ext.logger.element.skipped")), "skipped"));
            } else {
                String packetType = isIncoming ? "incoming" : "outgoing";
                String type = isIncoming ?
                        LanguageBundle.get("ext.logger.element.direction.incoming") :
                        LanguageBundle.get("ext.logger.element.direction.outgoing");

                elements.add(new Element(String.format("%s[", type), packetType));
                elements.add(new Element(String.valueOf(packet.headerId()), ""));
                elements.add(new Element("]", packetType));

                elements.add(new Element(" -> ", ""));

                if (reprLegacy) {
                    elements.add(new Element(packet.toString(), packetType));
                    elements.add(new Element("\n", ""));
                }

                if (reprHex) {
                    elements.add(new Element(Hexdump.hexdump(packet.toBytes()), String.format("%sHex", packetType)));
                    elements.add(new Element("\n", ""));
                }

                if (reprRawHex) {
                    elements.add(new Element(Hex.toHexString(packet.toBytes()), String.format("%sHex", packetType)));
                    elements.add(new Element("\n", ""));
                }
            }
        }

        if (packet.length() <= 2000) {
            try {
                String expr = packet.toExpression(isIncoming ? HMessage.Direction.TOCLIENT : HMessage.Direction.TOSERVER, uiLogger.getPacketInfoManager(), true);
                String cleaned = cleanTextContent(expr);
                if (cleaned.equals(expr)) {
                    if (!expr.equals("") && chkDisplayStructure.isSelected()) {
                        elements.add(new Element(cleanTextContent(expr), "structure"));
                        elements.add(new Element("\n", ""));
                    }
                }
            }
            catch (Exception e) {
                System.out.println(packet.toString());
                System.out.println("if you see this message pls report it");
            }

        }


        if (showControls && !controlsPlaced) {
            List<Element> controlLine = new ArrayList<>();
            addControlTokens(controlLine, controlBytes, controlDirection);
            controlLine.add(new Element("\n", ""));
            elements.addAll(0, controlLine);
        }

        elements.add(new Element("--------------------\n", ""));

        synchronized (appendLater) {
            if (initialized) {
                appendLog(elements);
            }
            else {
                appendLater.addAll(elements);
            }
        }

    }

    private synchronized void appendLog(List<Element> elements) {
        Platform.runLater(() -> {
            int oldLen = area.getLength();
            List<LogControl> newControls = new ArrayList<>();
            ReadOnlyStyledDocument<Collection<String>, String, Collection<String>> doc = null;

            for (Element element : elements) {
                if (element instanceof ControlElement) {
                    ControlElement control = (ControlElement) element;
                    int start = oldLen + (doc == null ? 0 : doc.length());
                    newControls.add(new LogControl(start, start + control.text.length(), control.packetBytes, control.direction));
                }

                ReadOnlyStyledDocument<Collection<String>, String, Collection<String>> part =
                        ReadOnlyStyledDocument.fromString(element.text, Collections.<String>emptyList(),
                                Collections.singleton(element.className), area.getSegOps());
                doc = (doc == null) ? part : doc.concat(part);
            }

            if (doc == null) return;

            area.getContent().replace(oldLen, oldLen, doc);
            controls.addAll(newControls);

            if (shouldAutoscroll()) scrollToBottom();
        });
    }

    private boolean shouldAutoscroll() {
        return chkAutoscroll.isSelected()
                && area.getSelection().getLength() == 0
                && !(chkPauseOnHover.isSelected() && mouseOverArea);
    }

    private void scrollToBottom() {
        int last = area.getParagraphs().size() - 1;
        if (last >= 0) area.showParagraphAtBottom(last);
    }

    private LogControl controlAt(int idx) {
        for (LogControl control : controls) {
            if (idx >= control.start && idx < control.end) return control;
        }
        return null;
    }

    private void fireControl(LogControl control) {
        ClipboardContent content = new ClipboardContent();
        content.putString(copyTextFor(control));
        Clipboard.getSystemClipboard().setContent(content);
        highlightCopied(control.start, control.end);
    }

    private String copyTextFor(LogControl control) {
        HPacket packet = new HPacket(control.bytes);
        List<String> parts = new ArrayList<>();

        if (chkCopyName.isSelected() || chkCopyHash.isSelected()) {
            List<PacketInfo> infos = uiLogger.getPacketInfoManager().getAllPacketInfoFromHeaderId(control.direction, packet.headerId());
            if (chkCopyName.isSelected()) {
                infos.stream().map(PacketInfo::getName).filter(Objects::nonNull).distinct().forEach(name -> parts.add("[" + name + "]"));
            }
            if (chkCopyHash.isSelected()) {
                infos.stream().map(PacketInfo::getHash).filter(Objects::nonNull).distinct().forEach(hash -> parts.add("[" + hash + "]"));
            }
        }
        if (chkCopyId.isSelected()) parts.add("[" + packet.headerId() + "]");
        if (chkCopyLegacy.isSelected()) parts.add(packet.toString());
        if (chkCopyHex.isSelected()) parts.add(Hexdump.hexdump(packet.toBytes()));
        if (chkCopyRawHex.isSelected()) parts.add(Hex.toHexString(packet.toBytes()));
        if (chkCopyStructure.isSelected()) {
            String expr = "";
            try {
                expr = packet.toExpression(control.direction, uiLogger.getPacketInfoManager(), true);
            } catch (Exception ignored) {
            }
            if (expr != null && !expr.isEmpty()) parts.add(expr);
        }

        if (parts.isEmpty()) return packet.toString();
        return String.join("\n", parts);
    }

    private void highlightCopied(int start, int end) {
        if (start >= end) return;
        setTokenStyle(start, end, "copy", "copied");
        PauseTransition reset = new PauseTransition(Duration.millis(450));
        reset.setOnFinished(e -> setTokenStyle(start, end, "copy"));
        reset.play();
    }

    private void setTokenStyle(int start, int end, String... styleClasses) {
        if (start < end && end <= area.getLength()) {
            area.setStyle(start, end, Arrays.asList(styleClasses));
        }
    }

    private void addControlTokens(List<Element> elements, byte[] bytes, HMessage.Direction direction) {
        if (chkCopyButton.isSelected()) {
            elements.add(new ControlElement("[Copy]", bytes, direction));
            elements.add(new Element(" ", ""));
        }
    }

    private static class LogControl {
        int start, end;
        final byte[] bytes;
        final HMessage.Direction direction;

        LogControl(int start, int end, byte[] bytes, HMessage.Direction direction) {
            this.start = start;
            this.end = end;
            this.bytes = bytes;
            this.direction = direction;
        }
    }

    public void setStage(Stage stage) {
        this.stage = stage;
    }

    public void updateLoggerInfo() {
        Platform.runLater(() -> {
            viewIncoming.setKey(1, "ext.logger.state." + (chkViewIncoming.isSelected() ? "true" : "false"));
            viewOutgoing.setKey(1, "ext.logger.state." + (chkViewOutgoing.isSelected() ? "true" : "false"));
            autoScroll.setKey(1, "ext.logger.state." + (chkAutoscroll.isSelected() ? "true" : "false"));
            filtered.setFormat("%s: " + filteredAmount);

            boolean packetInfoAvailable = uiLogger.getPacketInfoManager().getPacketInfoList().size() > 0;
            packetInfo.setKey(1, "ext.logger.state." + (packetInfoAvailable ? "true" : "false"));
        });
    }

    private void addTag(ArrayList<Element> elements, boolean condition, String text, String cssClass) {
        if (!condition) return;
        if (!elements.isEmpty()) {
            String last = elements.get(elements.size() - 1).text;
            if (!last.endsWith("\n") && !last.equals("")) {
                elements.add(new Element(" ", ""));
            }
        }
        elements.add(new Element(text, cssClass));
    }

    public void toggleAlwaysOnTop(ActionEvent actionEvent) {
        stage.setAlwaysOnTop(chkAlwaysOnTop.isSelected());
    }

    public void clearText(ActionEvent actionEvent) {
        area.clear();
        controls.clear();
        System.gc();
    }

    public void onDisconnect() {
        Platform.runLater(() -> {
            if (chkHideOnDisconnect.isSelected()) {
                stage.hide();
            }
            if (chkResetOnDisconnect.isSelected()) {
                clearText(null);
            }
        });
    }

    public void onConnect() {
        Platform.runLater(() -> {
            if (chkResetOnConnect.isSelected()) {
                clearText(null);
            }
            if (chkOpenOnConnect.isSelected()) {
                stage.show();
            }
        });
        Platform.runLater(this::updateLoggerInfo);
    }

    public void exportAll(ActionEvent actionEvent) {
        FileChooser fileChooser = new FileChooser();

        //Set extension filter
        FileChooser.ExtensionFilter extFilter =
                new FileChooser.ExtensionFilter(String.format("%s (*.txt)", LanguageBundle.get("ext.logger.menu.packets.exportall.filetype")), "*.txt");
        fileChooser.getExtensionFilters().add(extFilter);
        fileChooser.setTitle(LanguageBundle.get("ext.logger.menu.packets.exportall.windowtitle"));

        //Show save file dialog
        File file = fileChooser.showSaveDialog(stage);

        if(file != null){
            try {
                FileWriter fileWriter = new FileWriter(file);
                BufferedWriter out = new BufferedWriter(fileWriter);

                out.write(area.getText());

                out.flush();
                out.close();
                fileWriter.close();
            } catch (IOException ex) {
                ex.printStackTrace();
            }

        }
    }

    public void init(UiLogger uiLogger) {
        this.uiLogger = uiLogger;
    }

    private void initLanguageBinding() {
        menu_window.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.window"));
        chkAlwaysOnTop.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.window.alwaysontop"));

        menu_window_onConnect.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.window.onconnect"));
        chkOpenOnConnect.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.window.onconnect.openwindow"));
        chkResetOnConnect.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.window.onconnect.reset"));

        menu_window_onDisconnect.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.window.ondisconnect"));
        chkHideOnDisconnect.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.window.ondisconnect.hidewindow"));
        chkResetOnDisconnect.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.window.ondisconnect.reset"));

        menu_view.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.view"));
        chkViewIncoming.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.view.incoming"));
        chkViewOutgoing.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.view.outgoing"));
        chkAutoscroll.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.view.autoscroll"));
        menuItem_clear.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.view.cleartext"));

        menu_packets.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets"));
        menu_packets_details.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.displaydetails"));
        chkDisplayStructure.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.displaydetails.structure"));
        chkTimestamp.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.displaydetails.timestamp"));

        menu_packets_details_byteRep.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.displaydetails.byterep"));
        chkReprLegacy.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.displaydetails.byterep.legacy"));
        chkReprHex.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.displaydetails.byterep.hexdump"));
        chkReprRawHex.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.displaydetails.byterep.rawhex"));

        menu_packets_details_message.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.displaydetails.message"));
        chkMessageHash.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.displaydetails.message.hash"));
        chkMessageName.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.displaydetails.message.name"));
        chkMessageId.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.displaydetails.message.id"));

        menu_packets_antiSpam.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.antispam"));
        chkAntiSpam_none.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.antispam.none"));
        chkAntiSpam_low.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.antispam.low"));
        chkAntiSpam_medium.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.antispam.med"));
        chkAntiSpam_high.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.antispam.high"));
        chkAntiSpam_ultra.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.antispam.ultra"));

        chkSkipBigPackets.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.skipbig"));

        chkShowExtensionPackets.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.showextensionsent"));

        menuItem_exportAll.textProperty().bind(new TranslatableString("%s", "ext.logger.menu.packets.exportall"));

        viewIncoming = new TranslatableString("%s: %s", "ext.logger.menu.view.incoming", "ext.logger.state.true");
        viewOutgoing = new TranslatableString("%s: %s", "ext.logger.menu.view.outgoing", "ext.logger.state.true");
        autoScroll = new TranslatableString("%s: %s", "ext.logger.menu.view.autoscroll", "ext.logger.state.true");
        packetInfo = new TranslatableString("%s: %s", "ext.logger.state.packetinfo", "ext.logger.state.false");
        filtered = new TranslatableString("%s: 0", "ext.logger.state.filtered");

        lblViewIncoming.textProperty().bind(viewIncoming);
        lblViewOutgoing.textProperty().bind(viewOutgoing);
        lblAutoScroll.textProperty().bind(autoScroll);
        lblPacketInfo.textProperty().bind(packetInfo);
        lblFiltered.textProperty().bind(filtered);
    }
}
