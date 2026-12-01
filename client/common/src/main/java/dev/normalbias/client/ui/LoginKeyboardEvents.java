package dev.normalbias.client.ui;

import com.codename1.ui.CN;
import java.util.function.IntConsumer;

/** Native events carry direction only, never field contents or credentials. */
public final class LoginKeyboardEvents {
    private static IntConsumer handler;
    private LoginKeyboardEvents() { }
    static void listen(IntConsumer listener) { handler = listener; }
    public static void move(int direction) {
        CN.callSerially(() -> { if (handler != null) handler.accept(direction); });
    }
}
