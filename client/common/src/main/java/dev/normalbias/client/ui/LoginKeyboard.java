package dev.normalbias.client.ui;

import com.codename1.system.NativeInterface;

/** Login-only native keyboard chrome; field order and readiness remain in Java. */
public interface LoginKeyboard extends NativeInterface {
    void configure(boolean active, boolean previous, boolean next);
    int takeCommand();
}
