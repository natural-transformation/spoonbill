import { renderQuery } from './utils.js';

import { CallbackType, PropertyType, ModifyDomProcedure } from './protocol.js';

function eventCounterKey(id, eventType) {
  return `${id}_${eventType}`;
}

export class Spoonbill {

  /**
   * @param {Object} config
   * @param {function(CallbackType, string)} callback
   * @param {string=} render
   */
  constructor(config, callback, render = renderQuery(config)) {
    /** @type {Object} */
    this.config = config;
    this._renderQuery = render ? '?' + render : '';
    /** @type {HTMLElement} */
    this.root = document.children[0];
    /** @type {Object<?Node>} */
    this.els = {};
    /** @type {Object<number>} */
    this.eventCounters = {};
    /** @type {Array} */
    this.rootListeners = [];
    /** @type {?function(Event)} */
    this.historyHandler = null;
    /** @type {function(CallbackType, string)} */
    this.callback = callback;
    /** @type {Object<Event>} */
    this.eventData = {};
    /** @type {boolean} */
    this._resettingView = false;

    this.listenRoot = (name, preventDefault) => {
      var listener = (event) => {
        // Prefer composedPath() to handle Shadow DOM or extension-injected nodes.
        // Fallback to walking up the parent chain.
        let target = null;
        const path =
          (event.composedPath && event.composedPath()) ||
          event.path ||
          null;
        // Closed shadow events retarget to their region host. Do not put these
        // events in the extraction cache or dispatch ancestor application actions.
        if (path && path.some(node => node && node.nodeType === 1 && node.localName === 'sb-secret')) return;
        if (!path) {
          for (let node = event.target; node; node = node.parentNode)
            if (node.nodeType === 1 && node.localName === 'sb-secret') return;
        }
        if (path && path.length) {
          for (let i = 0; i < path.length; i++) {
            const node = path[i];
            if (node && node.nodeType === 1 && node.vId) {
              target = node;
              break;
            }
          }
        } else {
          let node = event.target;
          while (node && (node.nodeType !== 1 || !node.vId)) {
            node = node.parentNode;
          }
          target = node;
        }
        // Only an explicitly marked native form bypasses framework dispatch.
        // Prototype lookup survives form controls named getAttribute/elements.
        const submitForm = event.type === 'submit' && event.target instanceof HTMLFormElement ? event.target : null;
        const actionFields = submitForm
          ? Element.prototype.getAttribute.call(submitForm, 'data-spoonbill-action-fields') : null;
        if (submitForm && actionFields === null &&
            Element.prototype.getAttribute.call(submitForm, 'data-spoonbill-native-submit') !== null) return;
        if (preventDefault) {
          event.preventDefault();
        }
        if (target && target.vId) {
          let ecKey = eventCounterKey(target.vId, event.type);
          let ec = this.eventCounters[ecKey] ?? 0;
          // Named form controls can shadow native methods and getters. Resolve
          // these through their prototypes so valid field names remain usable.
          if (actionFields && target instanceof HTMLFormElement) {
            // Capture declared values now. Never retain a credential-bearing
            // submit event for later extraction or automatic reconnect replay.
            delete this.eventData[ecKey];
            const fields = JSON.parse(actionFields);
            const values = [];
            const controls = Object.getOwnPropertyDescriptor(HTMLFormElement.prototype, 'elements').get.call(target);
            for (let i = 0; i < fields.length; i++) {
              const field = fields[i];
              const submitter = event['submitter'];
              const control = submitter && submitter['name'] === field[0]
                ? submitter : HTMLFormControlsCollection.prototype.namedItem.call(controls, field[0]);
              if (!control) continue;
              const value = field[1] === 'checkbox' ? String(control.checked) : String(control.value);
              values.push(encodeURIComponent(field[0]) + '=' + encodeURIComponent(value));
            }
            this.callback(CallbackType.DOM_EVENT, ec + ':' + target.vId + ':submit:' + values.join('&'));
          } else {
            this.eventData[ecKey] = event;
            this.callback(CallbackType.DOM_EVENT, ec + ':' + target.vId + ':' + event.type);
          }
        }
      };
      // Attach to document to avoid missing bubbling events on <html>.
      // Use capture for submit to handle browsers where submit doesn't bubble reliably.
      let useCapture = name === 'submit';
      let target = (document || this.root);
      target.addEventListener(name, listener, useCapture);
      // Track target and capture to remove the same listener on destroy.
      this.rootListeners.push({ 'listener': listener, 'type': name, 'target': target, 'capture': useCapture });
    };

    this.listenRoot('submit', true);

    this.historyHandler = (/** @type {Event} */ event) => {
      // An entry that the page did not push has no state: the first entry of
      // the document above all. The page sends the path and the query of that
      // entry, which the location shows now; the path that the page had at
      // its start lacked the query, and was another entry's after a new
      // bridge (the third review of 2026-11-24).
      if (event.state === null) callback(CallbackType.HISTORY, window.location.pathname + (window.location.search || ''));
      else callback(CallbackType.HISTORY, event.state);
    };

    this.windowHandler = (/** @type {Event} */ event) => {
      // 1 - event for top level element only ('body)
      let ecKey = eventCounterKey('1', event.type);
      this.eventData[ecKey] = event;
      const ec = this.eventCounters[ecKey] ?? 0;
      callback(CallbackType.DOM_EVENT, ec + ':1:' + event.type);
    };

    window.addEventListener('popstate', this.historyHandler);
    window.addEventListener('resize', this.windowHandler);
  }

  swapElementInRegistry(a, b) {
    b.vId = a.vId;
    this.els[a.vId] = b;
  }

  destroy() {
    // Remove root listeners
    this.rootListeners.forEach((o) => {
      let target = o.target || this.root;
      target.removeEventListener(o.type, o.listener, o.capture);
    });
    // Remove popstate handler
    window.removeEventListener('popstate', this.historyHandler);
    window.removeEventListener('resize', this.windowHandler);
  }

  /** 
   * @param {string} elementVId
   * @param {string} eventType
   * @param {number} n
   */
  setEventCounter(elementVId, eventType, n) {
    // Remove obsolete event data
    let ecKey = eventCounterKey(elementVId, eventType)
    delete this.eventData[ecKey];
    this.eventCounters[ecKey] = n;
  }

  resetEventCounters() {
    this.eventData = {};
    this.eventCounters = {};
  }

  /** Replace the presentation from a freshly authorized, complete render.
   * Event payloads and the old DOM registry are discarded, never replayed.
   */
  resetView(data) {
    this.resetEventCounters();
    const root = document.documentElement;
    while (root.attributes.length > 0) root.removeAttribute(root.attributes[0].name);
    root.replaceChildren();
    this.root = root;
    this.els = { '1': root };
    root.vId = '1';
    this._resettingView = true;
    try {
      this.modifyDom(data);
    } finally {
      this._resettingView = false;
    }
  }

  /** @param {?HTMLElement} rootNode */
  registerRoot(rootNode) {
    if (rootNode == null) return;
    let self = this;
    function aux(prefix, node) {
      var children = node.childNodes;
      var lastId = 0

      for (var i = 0; i < children.length; i++) {
        var child = children[i];
        var id

        if(self.config['kid']) {
          if(child.getAttribute && child.getAttribute('k')) {
            id = prefix + '_' + child.getAttribute('k');
            // `k` is an attribute string; keep the counter numeric so the next
            // unkeyed sibling (a text node) gets k + 1, not the string "k1".
            lastId = Number(child.getAttribute('k'));
          }else {
            lastId = lastId + 1;
            id = prefix + '_' + lastId;
          }
        } else {
          id = prefix + '_' + (i + 1);
        }

        child.vId = id;
        self.els[id] = child;
        aux(id, child);
      }
    }

    self.root = rootNode;
    self.els["1"] = rootNode;
    aux("1", rootNode);
  }

   /**
    * @param {string} type
    * @param {boolean} preventDefault
    */
  listenEvent(type, preventDefault) {
    this.listenRoot(type, preventDefault);
  }

  /**
   * @param {Array} data
   */
  /** @return {boolean} Every command found its node. */
  modifyDom(data) {
    // Reverse data to use pop() instead of shift()
    // pop() faster than shift()
    let atad = data.reverse();
    let r = atad.pop.bind(atad);
    // The structural commands skip a missing parent. Record that the patch
    // did not apply in full.
    let complete = true;
    while (data.length > 0) {
      switch (r()) {
        case ModifyDomProcedure.CREATE: complete = this.create(r(), r(), r(), r()) && complete; break;
        case ModifyDomProcedure.CREATE_TEXT: complete = this.createText(r(), r(), r()) && complete; break;
        case ModifyDomProcedure.REMOVE: complete = this.remove(r(), r()) && complete; break;
        case ModifyDomProcedure.SET_ATTR: this.setAttr(r(), r(), r(), r(), r()); break;
        case ModifyDomProcedure.REMOVE_ATTR: this.removeAttr(r(), r(), r(), r()); break;
        case ModifyDomProcedure.SET_STYLE: this.setStyle(r(), r(), r()); break;
        case ModifyDomProcedure.REMOVE_STYLE: this.removeStyle(r(), r()); break;
      }
    }
    return complete;
  }

   /**
    * @param {string} id
    * @param {string} childId
    * @param {string} tag
    */
  create(id, childId, xmlNs, tag) {
    var parent = this.els[id],
      child = this.els[childId],
      newElement;
    if (!parent) return false;
    if (xmlNs === 0) {
      if (this._resettingView && tag.toLowerCase() === 'script') {
        // Parsed script nodes are inert. Rebuilding the head must not execute
        // the bootstrap bundle again or create a second connection/bridge.
        const template = document.createElement('template');
        template.innerHTML = '<script></script>';
        newElement = template.content.firstChild;
      } else {
        newElement = document.createElement(tag);
      }
    } else {
      newElement = document.createElementNS(xmlNs, tag);
    }
    newElement.vId = childId;
    if(this.config['kid']) {
      var ids = childId.split('_')
      newElement.setAttribute('k', ids[ids.length - 1]);
    }
    if (child && child.parentNode === parent) {
      parent.replaceChild(newElement, child);
    } else {
      parent.appendChild(newElement);
    }
    this.els[childId] = newElement;
    return true;
  }

   /**
    * @param {string} id
    * @param {string} childId
    * @param {string} text
    */
  createText(id, childId, text) {
    var parent = this.els[id],
      child = this.els[childId],
      newElement;
    if (!parent) return false;
    newElement = document.createTextNode(text);
    newElement.vId = childId;
    if (child && child.parentNode === parent) {
      parent.replaceChild(newElement, child);
    } else {
      parent.appendChild(newElement);
    }
    this.els[childId] = newElement;
    return true;
  }

   /**
    * @param {string} id
    * @param {string} childId
    */
  remove(id, childId) {
    var parent = this.els[id],
      child = this.els[childId];
    if (!parent) return false;
    // A missing child still counts as applied. The page renderer writes an
    // empty text as nothing, so the parsed page has no node for it, and the
    // view may remove that text later. The renderer removes each node once.
    if (child) {
      parent.removeChild(child);
    }
    return true;
  }

   /**
    * @param {string} descriptor
    * @param {string} id
    * @param {string} propertyName
    */
  extractProperty(descriptor, id, propertyName) {
    let element = this.els[id];
    if (!element) {
      this.callback(
        CallbackType.EXTRACT_PROPERTY_RESPONSE,
        `${descriptor}:${PropertyType.ERROR}:${id} is missing`
      );
      return;
    }
    let value;
    try {
      value = element[propertyName];
    } catch (error) {
      this.callback(
        CallbackType.EXTRACT_PROPERTY_RESPONSE,
        `${descriptor}:${PropertyType.ERROR}:${propertyName} threw`
      );
      return;
    }
    var result, type;
    switch (typeof value) {
      case 'undefined':
        type = PropertyType.ERROR;
        result = `${propertyName} is undefined`;
        break;
      case 'function':
        type = PropertyType.ERROR;
        result = `${propertyName} is a function`;
        break;
      case 'object':
        type = PropertyType.OBJECT;
        result = JSON.stringify(value);
        break;
      case 'string':
        type = PropertyType.STRING;
        result = value;
        break;
      case 'number':
        type = PropertyType.NUMBER;
        result = value;
        break;
      case 'boolean':
        type = PropertyType.BOOLEAN;
        result = value;
        break;
    }
    this.callback(
      CallbackType.EXTRACT_PROPERTY_RESPONSE,
      `${descriptor}:${type}:${result}`
    );
  }

   /**
    * @param {string} id
    * @param {string} name
    * @param {string} value
    * @param {boolean} isProperty
    */
  setAttr(id, xmlNs, name, value, isProperty) {
    var element = this.els[id];
    if (isProperty) element[name] = value;
    else if (xmlNs === 0) {
      element.setAttribute(name, value);
    } else {
      element.setAttributeNS(xmlNs, name, value);
    }
  }

   /**
    * @param {string} id
    * @param {string} name
    * @param {boolean} isProperty
    */
  removeAttr(id, xmlNs, name, isProperty) {
    var element = this.els[id];
    if (isProperty) element[name] = undefined;
    else if (xmlNs === 0) {
      element.removeAttribute(name);
    } else {
      element.removeAttributeNS(xmlNs, name);
    }
  }

   /**
    * @param {string} id
    * @param {string} name
    * @param {string} value
    */
  setStyle(id, name, value) {
    var element = this.els[id];
    element.style.setProperty(name, value);
  }

   /**
    * @param {string} id
    * @param {string} name
    */
  removeStyle(id, name) {
    var element = this.els[id];
    element.style.removeProperty(name);
  }

   /**
    * @param {string} id
    */
  focus(id) {
    setTimeout(() => {
      var element = this.els[id];
      element.focus();
    }, 0);
  }

   /**
    * @param {string} id
    */
  element(id) {
    return this.els[id];
  }

   /**
    * @param {string} path
    * @param {boolean=} replace the URL rewrites the entry of the tab's history
    *   that the page shows, rather than adding one (pageUrlEntry)
    */
  changePageUrl(path, replace = false) {
    const target = new URL(path, document.baseURI);
    const current = window.location;
    // A path-and-query render of the current route keeps the tab's fragment and Forward entry.
    if (target.origin === current.origin && target.pathname === current.pathname &&
        target.search === current.search && !path.includes('#')) return;
    if (replace) window.history.replaceState(path, '', path);
    else window.history.pushState(path, '', path);
  }

   /**
    * @param {string} name
    * @param {string} arg
    */
  invokeCustomCallback(name, arg) {
    this.callback(CallbackType.CUSTOM_CALLBACK, [name, arg].join(':'));
  }

   /**
    * @param {string} id
    * @param {string} descriptor
    */
  uploadForm(id, descriptor) {
    let self = this;
    var form = self.els[id];
    if (!(form instanceof HTMLFormElement)) return;
    var formData = new FormData(form);
    var request = new XMLHttpRequest();
    var uri = self.config['r'] +
      'bridge' +
      '/' + self.config['sid'] +
      '/form-data' +
      '/' + descriptor;
    request.open("POST", uri + self._renderQuery, true);
//    request.upload.onprogress = function(event) {
//      var arg = [descriptor, event.loaded, event.total].join(':');
//      self.callback(CallbackType.FORM_DATA_PROGRESS, arg);
//    };
    request.send(formData);
  }

  /**
    * @param {string} id
    * @param {string} descriptor
    */
  listFiles(id, descriptor) {
    let self = this;
    let input = self.els[id];
    let files = [];
    let uri = self.config['r'] +
      'bridge' +
      '/' + self.config['sid'] +
      '/file' +
      '/' + descriptor;
    for (var i = 0; i < input.files.length; i++) {
      files.push(input.files[i]);
    }
    // Send first request with information about files
    let request = new XMLHttpRequest();
    request.open('POST', uri + "/info" + self._renderQuery, true);
    request.send(files.map((f) => `${f.name}/${f.size}`).join('\n'));
  }

  /**
   * @param {string} id
   * @param {string} descriptor
   * @param {string} fileName
   */
  uploadFile(id, descriptor, fileName) {
    let self = this;
    let input = self.els[id];
    let uri = self.config['r'] +
        'bridge' +
        '/' + self.config['sid'] +
        '/file' +
        '/' + descriptor;
    var file = null;

    for (var i = 0; i < input.files.length; i++) {
      if(input.files[i].name == fileName) {
        file = input.files[i];
      }
    }

    if(file) {
      let request = new XMLHttpRequest();
      request.open('POST', uri + self._renderQuery, true);
      request.send(file);
    } else {
      console.error(`Can't find file with name ${fileName}`);
    }
  }

  downloadFile(descriptor, name) {
    const self = this;
    const a = document.createElement('a');
    document.body.appendChild(a);
    a.style.display = 'none';
    a.download = name;
    // The descriptor selects the download. A name such as '..' or 'info'
    // in the path could change the route before the reference is checked.
    a.href = self.config['r'] +
      'bridge' +
      '/' + self.config['sid'] +
      '/file' +
      '/' + descriptor +
      '/' + (self._renderQuery ? 'download' : name) + self._renderQuery;
    a.click();
    document.body.removeChild(a);
  }

  resetForm(id) {
    let element = this.els[id];
    element.reset();
  }

  reloadCss() {
    var links = document.getElementsByTagName("link");
    for (var i = 0; i < links.length; i++) {
      var link = links[i];
      if (link.getAttribute("rel") === "stylesheet")
        link.href = link.href + "?refresh=" + new Date().getMilliseconds();
    }
  }

  /**
   * @param {string} descriptor
   * @param {string} code
   */
  evalJs(descriptor, code) {
    var result;
    var status = 0;
    try {
      result = eval(code);
    } catch (e) {
      console.error(`Error evaluating code ${code}`, e);
      result = e;
      status = 1;
    }

    if (result instanceof Promise) {
      result.then(
        (res) => this.callback(CallbackType.EVALJS_RESPONSE,`${descriptor}:0:${JSON.stringify(res)}`),
        (err) => {
          console.error(`Error evaluating code ${code}`, err);
          this.callback(CallbackType.EVALJS_RESPONSE,`${descriptor}:1:err}`)
        }
      );
    } else {
      var resultString;
      if (status === 1) resultString = result.toString();
      else resultString = JSON.stringify(result);
      this.callback(
        CallbackType.EVALJS_RESPONSE,
        `${descriptor}:${status}:${resultString}`
      );
    }
  }

  extractEventData(descriptor, id, type) {
    let data = this.eventData[eventCounterKey(id, type)];
    let result = {};
    if (!data) {
      this.callback(
        CallbackType.EXTRACT_EVENT_DATA_RESPONSE,
        `${descriptor}:${JSON.stringify(result)}`
      );
      return;
    }
    if (data && data.target) {
      const target = data.target;
      if (typeof target.value === 'string' || typeof target.value === 'number') {
        result['targetValue'] = target.value;
      }
      if (typeof target.checked === 'boolean') {
        result['targetChecked'] = target.checked;
      }
    }
    for (let propertyName in data) {
      let value = data[propertyName];
      switch (typeof value) {
        case 'string':
        case 'number':
        case 'boolean':
          result[propertyName] = value;
          break;
        case 'object':
          if (propertyName === 'detail') {
            result[propertyName] = value;
          }
          break;
        default: // do nothing
      }
    }
    this.callback(
      CallbackType.EXTRACT_EVENT_DATA_RESPONSE,
      `${descriptor}:${JSON.stringify(result)}`
    );
  }
}
