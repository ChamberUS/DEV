package panel.shell.assistant;

import javafx.beans.value.ChangeListener;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.AccessibleRole;
import javafx.scene.Node;
import javafx.scene.control.Button;
import javafx.scene.control.Label;
import javafx.scene.control.ScrollPane;
import javafx.scene.control.TextField;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.Region;
import javafx.scene.layout.StackPane;
import javafx.scene.layout.VBox;
import panel.design.ByxBadge;
import panel.i18n.Strings;

/**
 * The assistant's conversation panel (view only). It never invents an answer: with no backend the input and Send are disabled, the
 * availability pill says "In preparation" and the intro is presented as interface text, not as a model's message.
 */
public final class AssistantPanel extends VBox {
    private final StackPane mascotSlot = new StackPane();
    private final Label title = new Label();
    private final Label subtitle = new Label();
    private final HBox statusRow = new HBox(8);
    private final Label intro = new Label();
    private final Label notice = new Label();
    private final Label limits = new Label();
    private final TextField input = new TextField();
    private final Button send = new Button();
    private final Button close = new Button();
    private final Button helpCenter = new Button();
    private final AssistantService service;
    private final ChangeListener<Strings.Lang> language = (o, a, b) -> refreshTexts();
    private final javafx.beans.value.WeakChangeListener<Strings.Lang> weakLanguage = new javafx.beans.value.WeakChangeListener<>(language);

    public AssistantPanel(AssistantService service, Runnable onClose, Runnable onHelpCenter) {
        super(0);
        this.service = service;
        getStyleClass().add("byx-assistant");
        setId("assistant-panel");
        setAccessibleRole(AccessibleRole.NODE);
        setFocusTraversable(true);
        setMinWidth(300);
        setPrefWidth(400);
        setMaxWidth(440);

        mascotSlot.setMinSize(44, 44);
        mascotSlot.setPrefSize(44, 44);
        mascotSlot.setMaxSize(44, 44);
        mascotSlot.setId("assistant-mascot-slot");
        title.getStyleClass().add("byx-section-title");
        subtitle.getStyleClass().addAll("byx-desk-secondary");
        VBox titles = new VBox(2, title, subtitle);
        titles.setMinWidth(0);
        HBox.setHgrow(titles, Priority.ALWAYS);
        close.getStyleClass().add("byx-assistant-close");
        close.setId("assistant-close");
        close.setText("✕");
        close.setOnAction(e -> onClose.run());
        HBox header = new HBox(12, mascotSlot, titles, close);
        header.setAlignment(Pos.CENTER_LEFT);
        header.getStyleClass().add("byx-assistant-header");

        intro.setWrapText(true);
        intro.getStyleClass().addAll("byx-assistant-bubble");
        intro.setId("assistant-intro");
        notice.setWrapText(true);
        notice.getStyleClass().addAll("byx-desk-secondary", "byx-desk-body");
        notice.setId("assistant-notice");
        limits.setWrapText(true);
        limits.getStyleClass().addAll("byx-desk-t3", "byx-desk-body");
        helpCenter.getStyleClass().add("byx-link");
        helpCenter.setId("assistant-help-center");
        helpCenter.setOnAction(e -> onHelpCenter.run());
        VBox messages = new VBox(12, intro, notice, limits, helpCenter);
        messages.setPadding(new Insets(14, 16, 14, 16));
        messages.setFillWidth(true);
        ScrollPane scroll = new ScrollPane(messages);
        scroll.setFitToWidth(true);
        scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
        scroll.getStyleClass().add("byx-desk-scroll");
        VBox.setVgrow(scroll, Priority.ALWAYS);

        input.getStyleClass().add("byx-home-search");
        input.setId("assistant-input");
        HBox.setHgrow(input, Priority.ALWAYS);
        send.getStyleClass().addAll("byx-btn");
        send.setId("assistant-send");
        send.setOnAction(e -> submit());
        input.setOnAction(e -> submit());
        HBox composer = new HBox(8, input, send);
        composer.setAlignment(Pos.CENTER_LEFT);
        composer.getStyleClass().add("byx-assistant-composer");

        getChildren().addAll(header, scroll, composer);
        refreshTexts();
        sceneProperty().addListener((o, a, b) -> {
            Strings.languageProperty().removeListener(weakLanguage);
            if (b != null) {
                Strings.languageProperty().addListener(weakLanguage);
                refreshTexts();
            }
        });
    }

    /** The slot the mascot occupies in the header (the controller places the ASSISTANT mascot here). */
    public StackPane mascotSlot() {
        return mascotSlot;
    }

    public Button closeButton() {
        return close;
    }

    public TextField input() {
        return input;
    }

    public Button sendButton() {
        return send;
    }

    public boolean canSend() {
        return service.availability() == AssistantService.Availability.AVAILABLE;
    }

    /** Sending is only possible with a real backend; otherwise nothing happens (no simulated reply, no echo). */
    private void submit() {
        if (!canSend() || input.getText().isBlank()) {
            return;
        }
        // A connected backend would be called off the FX thread here; deliberately not implemented in this build.
    }

    public void refreshTexts() {
        title.setText(Strings.get("assistant.title"));
        subtitle.setText(Strings.get("assistant.subtitle"));
        intro.setText(Strings.get("assistant.intro"));
        boolean on = canSend();
        notice.setText(on ? "" : Strings.get("assistant.notice"));
        notice.setManaged(!on);
        notice.setVisible(!on);
        limits.setText(Strings.get("assistant.limits"));
        helpCenter.setText(Strings.get("assistant.helpCenter"));
        send.setText(Strings.get("assistant.send"));
        send.setDisable(!on);
        input.setDisable(!on);
        input.setPromptText(on ? Strings.get("assistant.prompt") : Strings.get("assistant.promptOff"));
        close.setAccessibleText(Strings.get("assistant.close"));
        statusRow.getChildren().clear();
        setAccessibleText(Strings.get("assistant.title") + ". " + Strings.get("assistant.subtitle"));
        input.setAccessibleText(Strings.get("assistant.prompt"));
        Node pill = ByxBadge.of(Strings.get(on ? "assistant.status.available" : "assistant.status.preparing").toUpperCase(java.util.Locale.ROOT),
                on ? ByxBadge.Tone.POSITIVE : ByxBadge.Tone.WARNING);
        pill.setId("assistant-status");
        ((Label) pill).setMinWidth(Region.USE_PREF_SIZE);
        if (subtitle.getParent() instanceof VBox v) {
            v.getChildren().removeIf(n -> "assistant-status".equals(n.getId()));
            v.getChildren().add(pill);
        }
    }
}
