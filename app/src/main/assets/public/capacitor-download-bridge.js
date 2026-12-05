(function () {
  if (window.__downloadBridgeInstalled) return;
  window.__downloadBridgeInstalled = true;

  var nativeBridge = window.AndroidDownloadBridge || null;
  var Filesystem = (window.Capacitor && window.Capacitor.Plugins &&
                    window.Capacitor.Plugins.Filesystem) || null;

  if (!nativeBridge && !Filesystem) {
    console.warn('Download bridge: no saving backend available');
    return;
  }

  // Must be a multiple of 3 so each chunk is valid standalone base64.
  var CHUNK_SIZE = 3 * 256 * 1024;

  var MIME_EXT = {
    'video/mp4': 'mp4', 'video/webm': 'webm', 'video/quicktime': 'mov',
    'audio/mpeg': 'mp3', 'audio/mp4': 'm4a', 'audio/ogg': 'ogg',
    'audio/wav': 'wav', 'audio/webm': 'weba',
    'image/png': 'png', 'image/jpeg': 'jpg', 'image/gif': 'gif',
    'image/webp': 'webp', 'image/svg+xml': 'svg',
    'application/pdf': 'pdf', 'application/zip': 'zip',
    'application/json': 'json', 'text/plain': 'txt',
    'text/csv': 'csv', 'text/html': 'html'
  };


  // ----------------------------------------------------------
  // Blob registry: lets us read a blob even if the page already
  // revoked its URL right after triggering the download.
  // ----------------------------------------------------------
  var blobRegistry = new Map();

  var origCreateObjectURL = URL.createObjectURL;
  URL.createObjectURL = function (obj) {
    var url = origCreateObjectURL.apply(URL, arguments);
    if (typeof Blob !== 'undefined' && obj instanceof Blob) {
      blobRegistry.set(url, obj);
    }
    return url;
  };

  var origRevokeObjectURL = URL.revokeObjectURL;
  URL.revokeObjectURL = function (url) {
    setTimeout(function () { blobRegistry.delete(url); }, 60000);
    return origRevokeObjectURL.apply(URL, arguments);
  };

  function getBlob(url) {
    var known = blobRegistry.get(url);
    if (known) return Promise.resolve(known);

    return fetch(url).then(function (response) {
      if (!response.ok) throw new Error('HTTP ' + response.status);
      return response.blob();
    });
  }


  // ----------------------------------------------------------
  // File name helpers
  // ----------------------------------------------------------
  function nameFromUrl(url) {
    try {
      var u = new URL(url, location.href);
      if (u.protocol === 'http:' || u.protocol === 'https:') {
        return decodeURIComponent(u.pathname.split('/').pop() || '');
      }
    } catch (e) {}
    return '';
  }

  function finalName(name, mime) {
    name = (name || '').trim() || ('download-' + Date.now());
    if (!/\.[A-Za-z0-9]{1,8}$/.test(name)) {
      var ext = MIME_EXT[(mime || '').split(';')[0].toLowerCase()];
      if (ext) name += '.' + ext;
    }
    return name;
  }


  // ----------------------------------------------------------
  // Saving
  // ----------------------------------------------------------
  function readChunk(blob) {
    return new Promise(function (resolve, reject) {
      var reader = new FileReader();
      reader.onload = function () {
        var s = reader.result;
        resolve(s.slice(s.indexOf(',') + 1));
      };
      reader.onerror = function () { reject(reader.error); };
      reader.readAsDataURL(blob);
    });
  }

  async function saveViaNative(blob, filename) {
    var id = nativeBridge.beginSave(filename, blob.type || 'application/octet-stream');
    if (!id) return false;

    try {
      for (var off = 0; off < blob.size; off += CHUNK_SIZE) {
        var b64 = await readChunk(blob.slice(off, off + CHUNK_SIZE));
        if (!nativeBridge.appendChunk(id, b64)) throw new Error('Write failed');
      }
      return nativeBridge.finishSave(id);
    } catch (e) {
      nativeBridge.abortSave(id);
      throw e;
    }
  }

  async function saveViaFilesystem(blob, filename) {
    var b64 = await readChunk(blob);
    await Filesystem.writeFile({
      path: 'Download/' + filename,
      data: b64,
      directory: 'DOCUMENTS',
      recursive: true
    });
    alert('Saved to Documents/Download: ' + filename);
  }

  async function saveBlob(blob, filename) {
    filename = finalName(filename, blob.type);

    if (nativeBridge && await saveViaNative(blob, filename)) return;
    if (Filesystem) return saveViaFilesystem(blob, filename);
    throw new Error('Could not save file');
  }

  function report(error) {
    console.error('Download failed:', error);
    var msg = 'Download failed: ' + (error && error.message ? error.message : error);
    if (nativeBridge && nativeBridge.toast) nativeBridge.toast(msg);
    else alert(msg);
  }

  function saveUrl(url, filename) {
    getBlob(url)
      .then(function (blob) { return saveBlob(blob, filename); })
      .catch(report);
  }


  // ----------------------------------------------------------
  // Called by the native DownloadListener for blob:, data: and
  // same-origin downloads (anything WebView decided to download
  // on its own: video "Download" button, Content-Disposition
  // responses, form posts, window.open, location changes...).
  // ----------------------------------------------------------
  window.__bridgeDownloadUrl = function (url, hint, mime) {
    getBlob(url)
      .then(function (blob) {
        if (!blob.type && mime) blob = blob.slice(0, blob.size, mime);
        var name = hint || nameFromUrl(url);
        return saveBlob(blob, name);
      })
      .catch(report);
  };


  // ----------------------------------------------------------
  // Anchor handling (<a download>), real taps and synthetic ones
  // ----------------------------------------------------------
  function handleAnchor(a) {
    if (!a || !a.hasAttribute || !a.hasAttribute('download')) return false;

    var href = a.href;
    if (!href) return false;

    var name = a.getAttribute('download') || '';

    if (/^(blob:|data:)/i.test(href)) {
      saveUrl(href, name);
      return true;
    }

    var u;
    try { u = new URL(href, location.href); } catch (e) { return false; }

    if (u.origin === location.origin) {
      saveUrl(href, name || nameFromUrl(href));
      return true;
    }

    // Cross-origin: WebView ignores the download attribute and would
    // navigate away, so hand the URL to the native DownloadManager.
    if (/^https?:$/.test(u.protocol) && nativeBridge && nativeBridge.downloadUrl) {
      nativeBridge.downloadUrl(href, name || nameFromUrl(href), '');
      return true;
    }

    return false;
  }

  // a.click() on detached or attached anchors
  var origAnchorClick = HTMLAnchorElement.prototype.click;
  HTMLAnchorElement.prototype.click = function () {
    if (handleAnchor(this)) return;
    return origAnchorClick.apply(this, arguments);
  };

  // a.dispatchEvent(new MouseEvent('click')) (FileSaver.js style)
  var origDispatchEvent = EventTarget.prototype.dispatchEvent;
  EventTarget.prototype.dispatchEvent = function (event) {
    if (
      event && event.type === 'click' &&
      this instanceof HTMLAnchorElement &&
      handleAnchor(this)
    ) {
      return true;
    }
    return origDispatchEvent.apply(this, arguments);
  };

  // Real user taps on <a download> (including inside shadow DOM)
  document.addEventListener('click', function (event) {
    if (event.defaultPrevented) return;

    var a = null;
    var path = event.composedPath ? event.composedPath() : [];

    for (var i = 0; i < path.length; i++) {
      if (path[i] instanceof HTMLAnchorElement) { a = path[i]; break; }
    }

    if (!a && event.target && event.target.closest) {
      a = event.target.closest('a');
    }

    if (a && handleAnchor(a)) event.preventDefault();
  }, true);
})();
