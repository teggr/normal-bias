(function (exports) {
    'use strict';
    var state = window.normalBiasLoginKeyboard;
    exports.dev_normalbias_client_ui_LoginKeyboard = {
        isSupported_: function (callback) { callback.complete(!!state); },
        configure__boolean_boolean_boolean: function (enabled, previous, next, callback) {
            if (state) { state.active = enabled; if (!enabled) state.commands.length = 0; }
            callback.complete();
        },
        takeCommand_: function (callback) { callback.complete(state && state.commands.length ? state.commands.shift() : 0); }
    };
})(cn1_get_native_interfaces());
