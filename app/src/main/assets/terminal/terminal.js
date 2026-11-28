(() => {
  'use strict';

  const post = (message) => window.ScropyTerminal.postMessage(JSON.stringify(message));
  window.addEventListener('error', () => post({ type: 'error', message: 'The terminal renderer could not initialize.' }));

  const terminal = new Terminal({
    cursorBlink: true,
    cursorStyle: 'block',
    fontFamily: 'monospace',
    fontSize: 14,
    lineHeight: 1.15,
    scrollback: 5000,
    disableStdin: true,
    screenReaderMode: true,
    rightClickSelectsWord: true,
    linkHandler: { activate: () => {} },
    theme: {
      background: '#0b1118', foreground: '#e5eef5', cursor: '#4de0c1', cursorAccent: '#0b1118',
      selectionBackground: '#284e53', black: '#111c26', red: '#ff8585', green: '#4de0c1',
      yellow: '#e6c778', blue: '#81b6ff', magenta: '#c8a1ed', cyan: '#7ad8e5', white: '#d6e2ed',
      brightBlack: '#91a6b8', brightRed: '#ffaaaa', brightGreen: '#a8f5e2', brightYellow: '#ffe0a1',
      brightBlue: '#b1d3ff', brightMagenta: '#e3c5ff', brightCyan: '#b6f2fa', brightWhite: '#ffffff',
    },
  });
  const fitAddon = new FitAddon.FitAddon();
  terminal.loadAddon(fitAddon);
  terminal.open(document.getElementById('terminal'));

  // Remote escape sequences must never read or replace the Android clipboard.
  terminal.parser.registerOscHandler(52, () => true);
  let ready = false;
  let scheduledFit = false;
  const fit = () => {
    if (scheduledFit) return;
    scheduledFit = true;
    requestAnimationFrame(() => {
      scheduledFit = false;
      const bounds = document.getElementById('terminal').getBoundingClientRect();
      if (bounds.width < 40 || bounds.height < 30) return;
      fitAddon.fit();
      if (!ready) {
        ready = true;
        post({ type: 'ready', columns: terminal.cols, rows: terminal.rows });
      }
    });
  };

  terminal.element.addEventListener('paste', (event) => {
    event.preventDefault();
    event.stopImmediatePropagation();
    post({ type: 'paste' });
  }, true);

  terminal.onData((data) => post({ type: 'input', data }));
  terminal.onBinary((data) => post({ type: 'binary', data }));
  terminal.onResize(({ cols, rows }) => {
    if (ready) post({ type: 'resize', columns: cols, rows });
  });
  terminal.attachCustomKeyEventHandler((event) => {
    if (event.ctrlKey && event.shiftKey && (event.code === 'KeyC' || event.code === 'KeyV')) {
      if (event.type === 'keydown') post({ type: event.code === 'KeyC' ? 'copy' : 'paste' });
      event.preventDefault();
      return false;
    }
    return true;
  });

  window.scropyTerminal = Object.freeze({
    write(base64, id) {
      const bytes = Uint8Array.from(atob(base64), (char) => char.charCodeAt(0));
      terminal.write(bytes, () => post({ type: 'ack', id }));
    },
    setInputEnabled(enabled) { terminal.options.disableStdin = !enabled; },
    key(data) {
      if (!terminal.options.disableStdin) post({ type: 'input', data });
      terminal.focus();
    },
    arrow(direction) {
      const prefix = terminal.modes.applicationCursorKeysMode ? '\x1bO' : '\x1b[';
      this.key(prefix + direction);
    },
    paste(text) {
      if (!terminal.options.disableStdin) terminal.paste(text);
      terminal.focus();
    },
    selection() { return terminal.getSelection() || window.getSelection()?.toString() || ''; },
    selectAll() { terminal.selectAll(); },
    clear() { terminal.clear(); },
    focus() { terminal.focus(); fit(); },
    blur() { terminal.blur(); },
    fontSize(size) { terminal.options.fontSize = size; fit(); },
    fit,
  });

  new ResizeObserver(fit).observe(document.getElementById('terminal'));
  window.addEventListener('resize', fit);
  fit();
})();
