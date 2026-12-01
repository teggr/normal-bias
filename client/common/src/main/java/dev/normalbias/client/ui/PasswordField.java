package dev.normalbias.client.ui;

import com.codename1.ui.Component;
import com.codename1.ui.TextField;
import com.codename1.ui.events.FocusListener;

/** Keep the separately painted CN1 hint out of the active secure editor. */
final class PasswordField extends TextField {
    PasswordField(String hint, int columns) {
        super("", hint, columns, TextField.PASSWORD);
        addFocusListener(new FocusListener() {
            @Override public void focusGained(Component component) { setHint(""); }
            @Override public void focusLost(Component component) { setHint(hint); }
        });
    }
}
