/** Keep the server's generation as text. Only an absent reference selects the old protocol. */
export function renderQuery(config) {
  if (!config || !Object.prototype.hasOwnProperty.call(config, 'render')) return '';
  const render = config['render'];
  // Forward the opaque ASCII token. Keep the field present even when the
  // configured value cannot safely be part of a URL.
  const safe = typeof render === 'string' && !/[^0-9a-f.-]/.test(render);
  return '__spoonbill_render=' + (safe ? render : '');
}

export class ConnectionLostWidget {

  /** @param {string} template */
  constructor(template) {
    /** @type {?Element} */
    this._element = null;
    this._template = template;
  }

  show() {

    if (this._element !== null)
      return;

    // Parse template
    var element = document.createElement('div');
    element.innerHTML = this._template
      .replace(/&amp;/g, "&")
      .replace(/&lt;/g, "<")
      .replace(/&gt;/g, ">")
      .replace(/&quot;/g, "\"")
      .replace(/&#039;/g, "'");
    element = element.children[0];

    // Append to document body
    document.body.appendChild(element);
    this._element = element;
  }

  hide() {
    if (this._element !== null) {
      // A full view reset may have replaced the body that owned the widget.
      const parent = this._element.parentNode;
      if (parent) parent.removeChild(this._element);
      this._element = null;
    }
  }
}

export function encodeRFC5987ValueChars(str) {
  return encodeURIComponent(str).
      // Note that although RFC3986 reserves "!", RFC5987 does not,
      // so we do not need to escape it
      replace(/['()]/g, escape). // i.e., %27 %28 %29
      replace(/\*/g, '%2A').
      // The following are not required for percent-encoding per RFC5987,
      // so we can allow for a little better readability over the wire: |`^
      replace(/%(?:7C|60|5E)/g, unescape);
}
