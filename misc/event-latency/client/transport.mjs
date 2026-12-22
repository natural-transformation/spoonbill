// The same client runs against releases with plain sockets and servers
// requiring a render reference. Keep generation numbers as decimal text.
export function transport(html) {
  const render = /,render:'([^']+)'/.exec(html)?.[1];
  const guarded = html.includes(',auth:true');
  const socket = Boolean(render) && !guarded;
  return {
    guarded,
    render: render ? '&__spoonbill_render=' + encodeURIComponent(render) : '',
    poll: /lpw:\d+/.test(html),
    socket,
    id: socket ? crypto.randomUUID() : null,
    seen: 0, revision: 0, attempt: 0, syncing: false,
  };
}

export function socketQuery(page, reconnecting = false) {
  if (page.socket) {
    page.syncing = true;
    return `?resume=${++page.attempt}&page=${page.id}&seen=${page.seen}${page.render}`;
  }
  return reconnecting || page.render ? '?__spoonbill_location=%2F' + page.render : '';
}

export function pollQuery(page, id, seen) {
  return id ? `?page=${id}&seen=${seen}${page.render}` : '';
}

// Each resumed socket echoes the cursor before sending numbered frames.
export function readSocket(page, ws, text) {
  if (!page.socket) return text;
  if (page.syncing) {
    if (text !== '@' + page.seen) throw new Error('Invalid benchmark socket cursor');
    page.syncing = false;
    return null;
  }
  const match = /^(\d+):(\d+):(\[.*\])$/s.exec(text);
  if (!match || Number(match[1]) !== page.seen + 1) throw new Error('Invalid benchmark socket frame');
  page.seen++;
  page.revision = Number(match[2]);
  ws.send('@' + page.seen);
  return match[3];
}
