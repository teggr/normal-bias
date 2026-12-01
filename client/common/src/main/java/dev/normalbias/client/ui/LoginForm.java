package dev.normalbias.client.ui;

import com.codename1.ui.*;
import com.codename1.components.SpanLabel;
import com.codename1.ui.layouts.*;
import dev.normalbias.client.net.ServiceAddress;

/** One shared connection/sign-in page. Session and endpoint policy live in the lifecycle. */
public final class LoginForm extends Form {
    public interface Submit { void run(String address, String username, String password, boolean retry); }
    private final TextField address, username, password;
    private final Button login = new Button("Sign in"), retry = new Button("Retry connection"), redeem = new Button("Use invitation or reset link");
    private final SpanLabel message = new SpanLabel("Sign in to your music. Your service address is remembered on this device.", "ConnectionMessage");
    private final SpanLabel serviceHint = new SpanLabel("", "Muted");
    private final Label connectionBadge = new Label();
    private final java.util.function.Consumer<String> check;
    private final String browserOrigin, developmentOrigin;
    private boolean busy;
    private boolean checking, verified, advanceAfterCheck;
    private java.util.Timer debounce;
    private final LoginKeyboard keyboard = com.codename1.system.NativeLookup.create(LoginKeyboard.class);
    private java.util.Timer keyboardCommands;

    public LoginForm(String origin, String browserOrigin, String developmentOrigin, Submit submit,
                     java.util.function.Consumer<String> check, java.util.function.Consumer<String> useLink) {
        super("Normal Bias", new BorderLayout());
        this.browserOrigin = browserOrigin; this.developmentOrigin = developmentOrigin;
        this.check = check;
        getToolbar().setHidden(true); getContentPane().setSafeArea(true);
        address = new TextField(origin, "http://music.example.ts.net:8080", 30, TextField.URL);
        address.setName("Service address"); address.setMaxSize(300); address.setUIID("ConnectionField");
        username = new TextField("", "Username", 24, TextField.NON_PREDICTIVE);
        username.setName("Username"); username.setMaxSize(64); username.setUIID("ConnectionField");
        password = new PasswordField("Password", 24);
        password.setName("Password"); password.setMaxSize(256); password.setUIID("ConnectionField");
        address.setAccessibilityText("Service address"); address.getSemantics().setLabel("Service address");
        username.setAccessibilityText("Username"); username.getSemantics().setLabel("Username");
        password.setAccessibilityText("Password"); password.getSemantics().setLabel("Password");
        login.setName("Sign in"); login.setUIID("ConnectionPrimary");
        retry.setName("Retry connection"); retry.setUIID("ConnectionSecondary");
        redeem.setUIID("ConnectionSecondary");
        login.addActionListener(event -> submit(submit, false));
        retry.addActionListener(event -> checkNow());
        redeem.addActionListener(event -> {
            password.setText("");
            try { useLink.accept(ServiceAddress.selected(address.getText(), developmentOrigin)); }
            catch (IllegalArgumentException invalid) { status(invalid.getMessage(), false); }
        });
        address.addDataChangedListener((type, index) -> {
            addressEdited(); scheduleCheck();
        });
        // Some native editors commit text only when editing ends. Revoke the old tick on entry too.
        address.addFocusListener(new com.codename1.ui.events.FocusListener() {
            @Override public void focusGained(Component component) { addressEdited(); }
            @Override public void focusLost(Component component) { if (!verified && !checking) scheduleCheck(); }
        });
        address.addActionListener(event -> { if (!verified && !checking) scheduleCheck(); });
        Component[] order = {address, username, password, login, retry, redeem};
        for (int i = 0; i < order.length; i++) order[i].setPreferredTabIndex(i + 1);
        address.putClientProperty("nextButton", Boolean.TRUE);
        username.putClientProperty("nextButton", Boolean.TRUE);
        password.putClientProperty("doneButton", Boolean.TRUE);
        com.codename1.ui.events.FocusListener keyboardFocus = new com.codename1.ui.events.FocusListener() {
            @Override public void focusGained(Component component) { refreshKeyboard(component); }
            @Override public void focusLost(Component component) { }
        };
        for (TextField field : new TextField[]{address, username, password}) field.addFocusListener(keyboardFocus);
        if ("ios".equals(CN.getPlatformName())) {
            address.setDoneListener(event -> {
                advanceAfterCheck = true;
                address.stopEditing(() -> { if (verified) focusAfterCheck(); else checkNow(); });
            });
            username.setDoneListener(event -> username.stopEditing(() -> {
                if (password.isEnabled()) { password.requestFocus(); password.startEditingAsync(); }
            }));
            password.setDoneListener(event -> password.stopEditing(login::requestFocus));
        }
        connectionBadge.setFocusable(false);
        badge(FontImage.MATERIAL_MORE_HORIZ, "Service not checked", "ConnectionBadge");
        Container endpoint = BorderLayout.center(address).add(BorderLayout.EAST, connectionBadge);
        Container content = BoxLayout.encloseY(new LoginMark(), new Label("Normal Bias", "Brand"),
                new Label("Your music, wherever you are", "NowTitle"),
                new Label("Service address", "ConnectionCaption"), endpoint, message, serviceHint,
                new Label("Username", "ConnectionCaption"), username,
                new Label("Password", "ConnectionCaption"), password, login, retry, redeem);
        content.setUIID("ConnectionPanel");
        Container bounded = new Container(new FlowLayout(Component.CENTER, Component.TOP));
        bounded.add(content); bounded.setScrollableY(true); bounded.setScrollVisible(false);
        add(BorderLayout.CENTER, bounded);
        Runnable fit = () -> {
            int available = getWidth() > 0 ? getWidth() : CN.getDisplayWidth();
            int width = Math.min(available, CN.convertToPixels(82));
            content.setWidth(width); content.setPreferredW(width); content.setShouldCalcPreferredSize(true);
            message.setPreferredW(Math.max(1, width - CN.convertToPixels(12)));
            serviceHint.setPreferredW(Math.max(1, width - CN.convertToPixels(12)));
        };
        fit.run();
        addSizeChangedListener(event -> { fit.run(); revalidate(); });
        retry.setHidden(true); retry.setVisible(false);
        addShowListener(event -> refreshKeyboard(getFocused()));
        updateActions();
    }

    private void submit(Submit submit, boolean retrying) {
        if (busy) return;
        String selected;
        try { selected = ServiceAddress.selected(address.getText(), developmentOrigin); }
        catch (IllegalArgumentException invalid) { status(invalid.getMessage(), false); return; }
        if (!remote() && !verified) { checkNow(); return; }
        if (!remote() && !retrying && (username.getText().trim().isEmpty() || password.getText().isEmpty())) {
            status("Enter your username and password, or retry the connection to restore your sign-in.", false); return;
        }
        String secret = password.getText(); password.setText("");
        submit.run(selected, username.getText().trim(), secret, retrying);
    }

    private boolean remote() {
        if (browserOrigin == null) return false;
        try { return !ServiceAddress.selected(address.getText(), developmentOrigin).equals(browserOrigin); }
        catch (IllegalArgumentException invalid) { return true; }
    }
    private void updateActions() {
        boolean remote = remote();
        login.setText(remote ? "Open service" : "Sign in"); login.setName(remote ? "Open service" : "Sign in");
        login.setEnabled(!busy && !checking && (remote || verified)); fieldEnabled(address, !busy);
        fieldEnabled(username, !busy && verified && !checking && !remote); fieldEnabled(password, !busy && verified && !checking && !remote);
        retry.setEnabled(!busy && !checking && !remote); redeem.setEnabled(!busy && verified && !checking && !remote);
        address.setNextFocusDown(verified && !remote ? username : retry.isVisible() ? retry : login);
        username.setNextFocusUp(address); username.setNextFocusDown(password);
        password.setNextFocusUp(username); password.setNextFocusDown(login);
        login.setNextFocusUp(password); login.setNextFocusDown(retry.isVisible() ? retry : redeem);
        retry.setNextFocusUp(login.isEnabled() ? login : address); retry.setNextFocusDown(redeem);
        // Native editors and desktop traversal may follow horizontal rather than vertical links.
        address.setNextFocusRight(address.getNextFocusDown());
        username.setNextFocusLeft(address); username.setNextFocusRight(password);
        password.setNextFocusLeft(username); password.setNextFocusRight(login);
        login.setNextFocusLeft(password); login.setNextFocusRight(login.getNextFocusDown());
        retry.setNextFocusLeft(retry.getNextFocusUp()); retry.setNextFocusRight(redeem);
        redeem.setNextFocusLeft(retry.isVisible() && retry.isEnabled() ? retry : login);
        redeem.setNextFocusUp(redeem.getNextFocusLeft());
        refreshKeyboard(getFocused());
        serviceHint.setText(remote ? "Open this service’s Normal Bias page to sign in there." : browserOrigin != null ? "Service address comes from this page." : "The last connected service is saved on this device.");
        revalidate();
    }
    private static void fieldEnabled(TextField field, boolean enabled) {
        field.setEnabled(enabled);
        // The pinned port renders the hint as a separate Label, with its own disabled style.
        field.getHintLabel().setEnabled(enabled);
    }
    public void busy(String text) { busy = true; message.setText(text); updateActions(); }
    private void checkNow() {
        if (busy) return;
        if (debounce != null) { debounce.cancel(); debounce = null; }
        String origin;
        try { origin = ServiceAddress.selected(address.getText(), developmentOrigin); }
        catch (IllegalArgumentException invalid) { connectionFailed(invalid.getMessage()); return; }
        if (remote()) {
            checking = false; verified = false;
            badge(FontImage.MATERIAL_OPEN_IN_NEW, "Open service to check connection", "ConnectionBadge");
            message.setText("Open this service’s Normal Bias page to check its connection and sign in there.");
            updateActions(); return;
        }
        check.accept(origin);
    }
    private void addressEdited() {
        password.setText(""); verified = false; checking = false; advanceAfterCheck = false;
        check.accept(null);
        if (debounce != null) debounce.cancel();
        badge(FontImage.MATERIAL_MORE_HORIZ, "Service not checked", "ConnectionBadge");
        message.setText("Finish entering the service address to check its connection.");
        updateActions();
    }
    private void scheduleCheck() {
        if (debounce != null) debounce.cancel();
        debounce = CN.setTimeout(450, () -> { if (CN.getCurrentForm() == this) checkNow(); });
    }
    private void badge(char symbol, String label, String uiid) {
        connectionBadge.setUIID(uiid); connectionBadge.setName(label);
        connectionBadge.setAccessibilityText(label); connectionBadge.getSemantics().setLabel(label);
        FontImage.setMaterialIcon(connectionBadge, symbol, 4);
    }
    public void checking() {
        busy = false; checking = true; verified = false;
        badge(FontImage.MATERIAL_MORE_HORIZ, "Checking service", "ConnectionBadge");
        message.setText("Checking service…"); retry.setHidden(true); retry.setVisible(false); updateActions();
    }
    public void connected() {
        busy = false; checking = false; verified = true;
        badge(FontImage.MATERIAL_CHECK, "Service reachable", "ConnectionReady");
        retry.setHidden(true); retry.setVisible(false); updateActions();
    }
    public void connectionFailed(String text) {
        verified = false; checking = false;
        badge(FontImage.MATERIAL_CLOSE, "Service unavailable", "ConnectionFailed");
        status(text, true);
    }
    public void focusAfterCheck() {
        if (!username.isEnabled() || address.isEditing() && !advanceAfterCheck) return;
        username.requestFocus();
        if (advanceAfterCheck) { advanceAfterCheck = false; username.startEditingAsync(); }
    }
    public void focusUsername() {
        if (username.isEnabled()) username.requestFocus();
    }
    public void status(String text, boolean connectionFailed) {
        busy = false; message.setText(text);
        retry.setHidden(!connectionFailed); retry.setVisible(connectionFailed);
        updateActions();
    }
    @Override protected void deinitialize() {
        if (debounce != null) debounce.cancel();
        LoginKeyboardEvents.listen(null);
        if (keyboardCommands != null) { keyboardCommands.cancel(); keyboardCommands = null; }
        if (keyboard != null && keyboard.isSupported()) keyboard.configure(false, false, false);
        super.deinitialize();
    }

    @Override protected void initComponent() {
        super.initComponent();
        LoginKeyboardEvents.listen(this::moveFromKeyboard);
        if (!"ios".equals(CN.getPlatformName()) && keyboard != null && keyboard.isSupported()) {
            keyboardCommands = CN.setInterval(50, () -> {
                if (CN.getCurrentForm() != this) return;
                int command = keyboard.takeCommand();
                if (command != 0) moveFromKeyboard(command);
            });
        }
        refreshKeyboard(getFocused());
    }

    private void refreshKeyboard(Component field) {
        if (keyboard != null && keyboard.isSupported()) {
            keyboard.configure(CN.getCurrentForm() == this,
                    field == username || field == password,
                    field == address || field == username && password.isEnabled());
        }
    }

    private void moveFromKeyboard(int direction) {
        if (CN.getCurrentForm() != this || busy) return;
        Component focused = findCurrentlyEditingComponent();
        if (focused == null) focused = getFocused();
        final Component current = focused;
        if (!(current instanceof TextField)) return;
        if (direction == 0) {
            ((TextField) current).stopEditing(login::requestFocus);
        } else if (direction > 0 && current == address) {
            advanceAfterCheck = true;
            address.stopEditing(() -> { if (verified) focusAfterCheck(); else checkNow(); });
        } else {
            Component target = direction < 0 ? (current == password ? username : current == username ? address : null)
                    : current == username ? password : direction == 1 ? login : null;
            if (target == null || !target.isEnabled() || target.isHidden()) return;
            ((TextField) current).stopEditing(() -> {
                target.requestFocus();
                if (target instanceof TextField) ((TextField) target).startEditingAsync();
            });
        }
    }

    /** The approved detailed cassette identity, with the existing form spacing. */
    private static final class LoginMark extends Component {
        private final Image image;
        LoginMark() {
            setUIID("ConnectionMark"); setFocusable(false);
            try { image = Image.createImage("/normal-bias-login.png"); }
            catch (java.io.IOException missing) { throw new IllegalStateException("Missing login brand asset", missing); }
        }
        @Override protected com.codename1.ui.geom.Dimension calcPreferredSize() {
            return new com.codename1.ui.geom.Dimension(CN.convertToPixels(16), CN.convertToPixels(20));
        }
        @Override public void paint(Graphics g) {
            int size = CN.convertToPixels(14), x = getX(), y = getY() + CN.convertToPixels(3);
            g.drawImage(image, x, y, size, size);
        }
    }
}
