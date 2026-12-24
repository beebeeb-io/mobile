(function () {
  window.__officeKind = 'run';
  window.__officeResult = '';
  function finish(kind, text) {
    window.__officeResult = text || '';
    window.__officeKind = kind;
  }
  try {
    var bridge = window.DocxBridge;
    var raw = (bridge && typeof bridge.bytes === 'function') ? bridge.bytes() : '';
    if (!raw) { finish('err', ''); return; }
    var bin = atob(raw);
    var n = bin.length;
    var out = new Uint8Array(n);
    for (var i = 0; i < n; i++) out[i] = bin.charCodeAt(i);
    raw = null;
    bin = null;
    var m = window.mammoth;
    if (!m || typeof m.convertToHtml !== 'function') { finish('err', ''); return; }
    m.convertToHtml({ arrayBuffer: out.buffer }).then(function (r) {
      var html = (r && r.value) ? String(r.value) : '';
      finish('ok', html);
    }).catch(function () {
      finish('err', '');
    });
  } catch (e) {
    finish('err', '');
  }
})();
