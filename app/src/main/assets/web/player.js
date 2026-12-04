'use strict';

const el = id => document.getElementById(id);
const zh = document.documentElement.lang === 'zh';
const labels = {
  soundQuality: ['Audio quality', '音质'],
  mono32: ['Mono · 32 kbps', '单声道 · 32 kbps'],
  stereo128: ['Stereo · 128 kbps', '双声道 · 128 kbps'],
  stereo384: ['Stereo · 384 kbps', '双声道 · 384 kbps'],
  stereo512: ['Stereo · 512 kbps', '双声道 · 512 kbps'],
  stereo256: ['Stereo · 256 kbps', '双声道 · 256 kbps'],
  encodingMode: ['Encoding mode', '编码模式'],
  automatic: ['Automatic', '自动'],
  manual: ['Manual', '手动'],
  videoCodec: ['Video codec', '视频编码'],
  fpsLimit: ['Maximum frame rate', '帧率上限'],
  playFile: ['Play file', '播放文件'],
  cancel: ['Cancel', '取消'],
  close: ['Close', '关闭'],
  cast: ['Start casting', '确认投屏'],
  screenScale: ['Maximum sending resolution', '最高发送分辨率'],
  sendAudio: ['Send audio', '投送声音'],
  suppress: ['Mute shared tab on this device', '抑制本机标签页声音'],
  endShare : ['Stop sharing', '结束共享'],
  screen : ['Share screen', '共享屏幕'],
  camera : ['Camera', '摄像头'],
  httpsHint : ['Your browser requires HTTPS to access the screen and camera. Click', '浏览器需要 HTTPS 协议才能访问屏幕和摄像头。点击'],
  continueHttps : ['to continue.', '继续访问。'],
  firstHttps : ['You may see a security warning on your first visit.', '首次访问时，你可能会遇到安全提示。'],
  live : ['Live mode', '实时模式'],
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

let localCapture = null;

function controls() {
  const online = ws?.readyState === WebSocket.OPEN;
  if (localCapture || (online && state.ownsFile &&
      ['PLAYING', 'PAUSED_PLAYBACK', 'TRANSITIONING'].includes(state.state)))
    window.addEventListener('beforeunload', confirmLeave);
  else
    window.removeEventListener('beforeunload', confirmLeave);
  for (const id of ['open', 'file-play', 'url-source', 'file-source'])
    el(id).disabled = !online;
  const live = !!(localCapture || state.live);
  el('toggle').hidden = live;
  el('timeline').hidden = live;
  el('toggle').disabled = !online || !state.uri;
  el('stop').disabled = !localCapture && (!online || (!state.uri && !state.live));
  el('stop').textContent = label(live ? 'endShare' : 'stop');
  el('title').textContent = live ? label('live') : state.title || '—';
  el('resource').hidden = live;
  if (live) el('state').textContent = label(localCapture && !state.live ? 'connecting' : 'PLAYING');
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
  const socket = new WebSocket((location.protocol === 'https:' ? 'wss://' : 'ws://') + location.hostname + ':' +
                               document.documentElement.dataset.port + '/playback');
  const uploads = new Map();
  ws = socket;
  el('state').textContent = label('connecting');
  socket.onopen = controls;
  socket.onclose = event => {
    for (const upload of uploads.values()) upload.abort();
    state = {};
    controls();
    el('state').textContent = label(event.code === 1008 ? 'expired' : 'disconnected');
    if (event.code !== 1008)
      setTimeout(connect, 2000);
  };
  socket.onmessage = async event => {
    const msg = JSON.parse(event.data);
    if (msg.type === 'read') {
      const controller = new AbortController();
      uploads.set(msg.id, controller);
      try {
        if (!file || msg.key !== key) throw new Error('File changed');
        const response = await fetch('/playback/input/' + encodeURIComponent(msg.id), {
          method: 'PUT',
          body: file.slice(msg.offset, msg.offset + msg.length),
          signal: controller.signal
        });
        if (!response.ok) throw new Error('Upload failed');
      } catch {
        if (!controller.signal.aborted && socket.readyState === WebSocket.OPEN)
          socket.send(JSON.stringify({type: 'uploadFailed', id: msg.id}));
      } finally {
        uploads.delete(msg.id);
      }
    } else if (msg.type === 'cancelRead') {
      uploads.get(msg.id)?.abort();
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

for (const type of ['url', 'file']) {
  el(type + '-source').onclick = () => el(type + '-dialog').showModal();
}
for (const button of document.querySelectorAll('[data-close]'))
  button.onclick = () => button.closest('dialog').close();

el('url-form').onsubmit = event => {
  event.preventDefault();
  send({type : 'url', url : el('url').value.trim()});
  el('url-dialog').close();
};
el('file-form').onsubmit = event => {
  event.preventDefault();
  const input = el('file');
  if (!input.files.length)
    return;
  file = input.files[0];
  input.value = '';
  el('file-dialog').close();
  send({type : 'file', key : ++key, name : file.name, size : file.size});
};
el('toggle').onclick = () => send({type : state.state === 'PLAYING' ? 'pause' : 'play'});
el('stop').onclick = () => localCapture ? localCapture() : send({type : 'stop'});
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

function showCaptureLink() {
  const address = 'https://' + location.host;
  const prompt = el('capture-link');
  const link = prompt.querySelector('a');
  link.href = address;
  link.textContent = address;
  prompt.hidden = false;
  link.focus();
}
