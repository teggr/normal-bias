/* Install before the framework keyboard relay. Only the active Java LoginForm opts in. */
(function () {
    'use strict';
    var state = window.normalBiasLoginKeyboard = {active: false, commands: []};
    var tabDown = false;
    function navigate(event) {
        if (!state.active) return;
        var field = event.target;
        var input = field && /^(INPUT|TEXTAREA)$/.test(field.tagName)
                && field.getAttribute('data-cn1-worker-text-input') !== 'true';
        // This is a real browser editor: its input/blur events commit text. Do
        // not also relay physical punctuation key codes to the canvas editor.
        if (input && event.key !== 'Tab' && event.key !== 'Enter') {
            event.stopImmediatePropagation();
            return;
        }
        if (event.key !== 'Tab' || event.isComposing || event.ctrlKey || event.altKey || event.metaKey) return;
        if (event.type === 'keydown' && !input) return;
        if (event.type !== 'keydown' && !tabDown) return;
        event.preventDefault();
        event.stopImmediatePropagation();
        if (event.type === 'keydown') {
            tabDown = true;
            if (!event.repeat && state.commands.length < 8) state.commands.push(event.shiftKey ? -1 : 1);
        } else if (event.type === 'keyup') tabDown = false;
    }
    window.addEventListener('keydown', navigate, true);
    window.addEventListener('keypress', navigate, true);
    window.addEventListener('keyup', navigate, true);
})();
