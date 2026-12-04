'use strict';

const el = id => document.getElementById(id);
const zh = document.documentElement.lang === 'zh';
const labels = {
  settings : [ 'Settings', '设置' ],
  logs : [ 'Logs', '运行日志' ],
  seek : [ 'Position', '进度' ],
  play : [ 'Play', '播放' ],
  pause : [ 'Pause', '暂停' ],
  stop : [ 'Stop', '停止' ],
  open : [ 'Play URL', '播放网址' ],
  url : [ 'Media URL', '媒体网址' ],
  local : [ 'Local file', '本地文件' ],
  hint :
      [ 'Keep this page open while playing a local file.', '播放本地文件期间，请保持本页打开。' ],
  connecting : [ 'Connecting…', '连接中…' ],
  disconnected : [ 'Disconnected', '连接已断开' ],
  empty : [ 'Waiting for media', '等待播放' ],
  failed : [ 'Unable to read file', '无法读取文件' ],
  PLAYING : [ 'Playing', '正在播放' ],
  PAUSED_PLAYBACK : [ 'Paused', '已暂停' ],
  STOPPED : [ 'Stopped', '已停止' ],
  TRANSITIONING : [ 'Buffering', '正在缓冲' ],
  expired : [ 'Access expired. Reload to request access.', '授权已失效，请刷新页面重新申请。' ]
};

function label(key) {
  return labels[key]?.[zh ? 1 : 0] || key;
}

for (const node of document.querySelectorAll('[data-label]'))
  node.textContent = label(node.dataset.label);
let ws, file, key = 0, state = {}, dragging = false, received = 0;
const seconds = time => (time || '').split(':').reduce((n, v) => n * 60 + Number(v), 0) || 0;

function time(value) {
  const n = Math.floor(value);
  return [ Math.floor(n / 3600), Math.floor(n / 60) % 60, n % 60 ]
      .map((v, i) => i ? String(v).padStart(2, '0') : v)
      .join(':');
}

function confirmLeave(event) {
  event.preventDefault();
  event.returnValue = true;
}

function controls() {
  const online = ws?.readyState === WebSocket.OPEN;
  if (online && state.ownsFile && ['PLAYING', 'PAUSED_PLAYBACK', 'TRANSITIONING'].includes(state.state))
    window.addEventListener('beforeunload', confirmLeave);
  else
    window.removeEventListener('beforeunload', confirmLeave);
  for (const id of ['open', 'file'])
    el(id).disabled = !online;
  for (const id of ['toggle', 'stop'])
    el(id).disabled = !online || !state.uri;
  el('seek').disabled = !online || !seconds(state.duration);
  el('toggle').textContent = label(state.state === 'PLAYING' ? 'pause' : 'play');
}

function send(message) {
  if (ws?.readyState === WebSocket.OPEN) {
    el('error').textContent = '';
    ws.send(JSON.stringify(message));
  }
}

function progress() {
  const duration = seconds(state.duration);
  const advance =
      state.state === 'PLAYING' ? Math.min(1, (performance.now() - received) / 1000) : 0;
  const pos = Math.min(duration, seconds(state.position) + advance);
  el('seek').max = duration;
  if (!dragging)
    el('seek').value = pos;
  el('position').textContent = time(dragging ? Number(el('seek').value) : pos);
  el('duration').textContent = time(duration);
}

function connect() {
  const socket = new WebSocket('ws://' + location.hostname + ':' +
                               document.documentElement.dataset.port + '/playback');
  ws = socket;
  el('state').textContent = label('connecting');
  socket.onopen = controls;
  socket.onclose = event => {
    state = {};
    controls();
    el('state').textContent = label(event.code === 1008 ? 'expired' : 'disconnected');
    if (event.code !== 1008)
      setTimeout(connect, 2000);
  };
  socket.onmessage = async event => {
    const msg = JSON.parse(event.data);
    if (msg.type === 'read') {
      try {
        const selected = file;
        if (!selected || msg.key !== key)
          return;
        const body = await selected.slice(msg.offset, msg.offset + msg.length).arrayBuffer();
        const packet = new Uint8Array(4 + body.byteLength);
        new DataView(packet.buffer).setInt32(0, msg.id);
        packet.set(new Uint8Array(body), 4);
        if (socket.readyState === WebSocket.OPEN)
          socket.send(packet);
      } catch {
        el('error').textContent = label('failed');
        socket.close();
      }
    } else if (msg.type === 'error') {
      el('error').textContent = msg.message;
    } else if (msg.type === 'state') {
      state = msg;
      received = performance.now();
      el('state').textContent = label(state.uri ? state.state : 'empty');
      el('resource').textContent = state.localName ? label('local') + ' \u00b7 ' + state.localName : state.uri || '';
      el('title').textContent = state.title || '—';
      controls();
      progress();
    }
  };
}

el('url-form').onsubmit = event => {
  event.preventDefault();
  send({type : 'url', url : el('url').value.trim()});
};
el('file').onchange = event => {
  if (!event.target.files.length)
    return;
  file = event.target.files[0];
  event.target.value = '';
  send({type : 'file', key : ++key, name : file.name, size : file.size});
};
el('toggle').onclick = () => send({type : state.state === 'PLAYING' ? 'pause' : 'play'});
el('stop').onclick = () => send({type : 'stop'});
el('seek').oninput = () => {
  dragging = true;
  progress();
};
el('seek').onchange = () => {
  send({type : 'seek', seconds : Number(el('seek').value)});
  dragging = false;
};
setInterval(progress, 250);
connect();
