(() => {
'use strict';

const el = id => document.getElementById(id);
const zh = document.documentElement.lang === 'zh';
const devices = navigator.mediaDevices;
let current;
const dialog = el('capture-dialog');
const msg = (en, cn) => zh ? cn : en;
const audio = el('send-audio');
const quality = el('sound-quality');
const suppress = el('suppress');
const status = el('setup-status');
audio.onchange = () => {
  suppress.disabled = !audio.checked;
  quality.disabled = !!current || !audio.checked;
  if (current?.audioTrack) current.audioTrack.enabled = audio.checked;
};
const scale = el('screen-scale');
const panel = document.documentElement.dataset;
const panelWidth = Number(panel.width);
const panelHeight = Number(panel.height);
const fps = Math.min(30, Number(panel.hz));
const mode = el('encoding-mode');
const codec = el('video-codec');
const rate = el('fps-limit');
const codecs = window.RTCRtpSender?.getCapabilities?.('video')?.codecs || [];
const primary = codecs.filter(c => !/^video\/(rtx|red|ulpfec|flexfec.*)$/i.test(c.mimeType));
codec.add(new Option(msg('Browser default', '浏览器默认'), ''));
for (const mime of new Set(primary.map(c => c.mimeType)))
  codec.add(new Option(mime.slice(6), mime));
codec.disabled = !window.RTCRtpTransceiver?.prototype.setCodecPreferences;
for (const value of [...new Set([15, 24, 25, 30, 50, 60, fps])].sort((a,b) => a-b))
  rate.add(new Option(value + ' fps', String(value)));
rate.value = String(fps);
const frameLimit = () => mode.value === 'manual' ? Number(rate.value) : fps;
const portrait = panelHeight > panelWidth;
const presets = [[3840,2160],[2560,1440],[1920,1080],[1280,720],[854,480]];
const boxes = [[panelWidth,panelHeight], ...presets
    .map(([w,h]) => portrait ? [h,w] : [w,h])
    .filter(([w,h]) => w !== panelWidth || h !== panelHeight)]
    .sort((a,b) => b[0]*b[1] - a[0]*a[1]);
const displayBoxes = boxes.filter(([w,h]) => w <= panelWidth && h <= panelHeight);
const defaultBox = displayBoxes.find(pair => Math.min(...pair) <= Number(panel.limit)) ||
    displayBoxes[displayBoxes.length - 1];
scale.add(new Option(msg('Device default', '设备默认') + ' (' + defaultBox.join('×') + ')', ''));
for (const box of boxes) scale.add(new Option(box.join('×'), box.join('x')));

function updateMode() {
  el('codec-row').hidden = el('fps-row').hidden = mode.value !== 'manual';
}
mode.onchange = updateMode;
updateMode();

function sendingBox() {
  return scale.value ? scale.value.split('x').map(Number) : defaultBox;
}

function scaleFactor(track) {
  const [w,h] = sendingBox();
  const {width,height} = track.getSettings();
  return Math.max(1, (width || w) / w, (height || h) / h);
}
async function resizeSender() {
  const session = current;
  if (!session?.sender || !session.pc.remoteDescription || session.resizing) return;
  session.resizing = true;
  try {
    let factor;
    do {
      factor = scaleFactor(session.sender.track);
      const params = session.sender.getParameters();
      if (params.encodings[0].scaleResolutionDownBy === factor) break;
      params.encodings[0].scaleResolutionDownBy = factor;
      await session.sender.setParameters(params);
    } while (current === session && factor !== scaleFactor(session.sender.track));
  } catch (error) {
    if (current === session) el('capture-status').textContent = error.message;
  } finally {
    session.resizing = false;
  }
}
scale.onchange = resizeSender;
el('preview').onresize = resizeSender;

function refresh() {
  localCapture = current?.started ? () => stop() : null;
  controls();
  mode.disabled = rate.disabled = !!current;
  codec.disabled = !!current || !window.RTCRtpTransceiver?.prototype.setCodecPreferences;
  scale.disabled = !!current?.started && (!current.pc?.remoteDescription || current.resizing);
  audio.disabled = !current?.audioTrack;
  el('preview').hidden = !current?.started;
  el('screen').disabled = !!current && !current.screen;
  el('camera').disabled = !!current && current.screen;

}

async function signal(session, command, offer) {
  const response = await fetch('/capture/signal', {
    method: 'POST', headers: {'Content-Type':'application/json'},
    body: JSON.stringify({id:session.id, command, offer, audioBitrate: command === 'start' ? session.audioBitrate : undefined}), keepalive:command === 'stop'
  });
  const body = await response.text();
  if (!response.ok) throw new Error(body || ('HTTP ' + response.status));
  return body;
}

function stop(message = '', leaving = false) {
  const session = current;
  current = null;
  if (session?.started && dialog.open) dialog.close();
  if (session) {
    clearTimeout(session.timer);
    session.pc?.close();
    session.stream?.getTracks().forEach(track => track.stop());
    if (session.sent) {
      const body = JSON.stringify({id: session.id, command: 'stop'});
      const queued = leaving && navigator.sendBeacon?.('/capture/signal',
          new Blob([body], {type: 'application/json'}));
      if (!queued) signal(session, 'stop').catch(() => {});
    }
  }
  el('preview').srcObject = null;
  el('capture-status').textContent = message;
  refresh();
}

function failure(error) {
  const hints = {
    NotAllowedError: msg('Allow access in browser site settings, then retry.', '请在浏览器网站设置中允许访问，然后重试。'),
    NotFoundError: msg('Connect a camera or microphone and retry.', '请连接摄像头或麦克风后重试。'),
    NotReadableError: msg('Close other apps using the device and retry.', '请关闭占用设备的应用后重试。'),
    AbortError: msg('Select a source and confirm sharing.', '请重新选择来源并确认共享。')
  };
  return error.name + ': ' + error.message + ' ' + (hints[error.name] || msg('Retry using a supported browser.', '请使用支持采集的浏览器重试。'));
}

function prepare(screen) {
  if (!dialog.open) dialog.showModal();
  el('capture-heading').textContent = label(screen ? 'screen' : 'camera');
  if (current?.started) return;
  if (current) stop();
  status.textContent = '';
  el('options').hidden = el('cast').hidden = true;
  if (location.protocol !== 'https:') { showCaptureLink(); return; }
  if (!window.RTCPeerConnection || !(screen ? devices?.getDisplayMedia : devices?.getUserMedia)) {
    status.textContent = msg('Capture unavailable. Open in a browser that supports this source.', '浏览器不支持此采集方式，请换用支持的浏览器。');
    return;
  }
  el('suppress-label').hidden = el('sound-row').hidden = !screen;
  quality.disabled = false;
  audio.checked = true;
  audio.disabled = suppress.disabled = false;
  el('audio-label').textContent = screen ? label('sendAudio') : msg('Use microphone', '使用麦克风');
  status.textContent = msg('Receiver', '接收设备') + ' · ' + panelWidth + '×' + panelHeight;
  el('cast').textContent = screen ? msg('Choose what to share', '选择共享内容') :
      msg('Start camera sharing', '开始摄像头投屏');
  el('cast').onclick = () => acquire(screen);
  el('options').hidden = el('cast').hidden = false;
}

async function acquire(screen) {
  if (current) return;
  el('options').hidden = el('cast').hidden = true;
  const audioBitrate = screen && audio.checked ? Number(quality.value) : 0;
  const session = {id: crypto.randomUUID(), screen, audioBitrate};
  current = session;
  refresh();
  status.textContent = msg('Waiting for permission…', '等待浏览器授权…');
  try {
    const manual = mode.value === 'manual';
    const [width, height] = sendingBox();
    const preferSize = manual || Boolean(scale.value);
    const ratio = panelWidth / panelHeight;
    const captureWidth = Math.round(Math.min(width, height * ratio));
    const captureHeight = Math.round(captureWidth / ratio);
    const stream = await (screen ? devices.getDisplayMedia({
      video: {
        width: {ideal: preferSize ? captureWidth : panelWidth},
        height: {ideal: preferSize ? captureHeight : panelHeight},
        aspectRatio: {ideal: panelWidth / panelHeight},
        ...(manual ? {frameRate: {ideal: frameLimit()}} : {})
      },
      audio: audio.checked ? {suppressLocalAudioPlayback: suppress.checked,
          echoCancellation: false, noiseSuppression: false, autoGainControl: false,
          channelCount: {ideal: audioBitrate === 32000 ? 1 : 2}} : false
    }) : devices.getUserMedia({
      video: preferSize ? {
        width: {ideal: width}, height: {ideal: height},
        ...(manual ? {frameRate: {ideal: frameLimit()}} : {})
      } : true,
      audio: audio.checked
    }));
    if (current !== session || !dialog.open) { stream.getTracks().forEach(t => t.stop()); return; }
    session.stream = stream;
    session.audioTrack = stream.getAudioTracks()[0];
    const track = stream.getVideoTracks()[0];
    track.onended = () => { if (current === session) { dialog.close(); stop(); } };
    audio.checked = !!session.audioTrack;
    await start();
  } catch (error) {
    if (current !== session) return;
    stop();
    status.textContent = failure(error);
    el('options').hidden = el('cast').hidden = false;
    audio.disabled = false;
    suppress.disabled = !audio.checked;
  }
}

async function start() {
  const session = current;
  if (!session?.stream || session.started) return;
  const {stream} = session;
  const track = stream.getVideoTracks()[0];
  session.started = true;
  dialog.close();
  refresh();
  try {
    el('preview').srcObject = stream;
    el('capture-status').textContent = zh ? '正在连接接收端…' : 'Connecting to receiver…';
    const pc = new RTCPeerConnection({iceServers:[]});
    session.pc = pc;
    const options = {direction:'sendonly', streams:[stream]};
    options.sendEncodings = [{scaleResolutionDownBy: scaleFactor(track), maxFramerate: frameLimit()}];
    const transceiver = pc.addTransceiver(track, options);
    const requestedCodec = mode.value === 'manual' ? codec.value : '';
    if (requestedCodec) {
      transceiver.setCodecPreferences(primary.filter(c => c.mimeType === requestedCodec));
    }
    session.sender = transceiver.sender;
    if (session.audioTrack) {
      const audioOptions = {direction:'sendonly', streams:[stream]};
      if (session.audioBitrate) {
        audioOptions.sendEncodings = [{maxBitrate: session.audioBitrate}];
        session.audioTrack.contentHint = session.audioBitrate === 32000 ? 'speech' : 'music';
      }
      pc.addTransceiver(session.audioTrack, audioOptions);
    }
    pc.onconnectionstatechange = () => {
      if (current !== session) return;
      if (pc.connectionState === 'failed') stop('WebRTC: ' + pc.connectionState);
      if (pc.connectionState === 'connected') el('capture-status').textContent =
          (zh ? '正在共享 · ' : 'Sharing · ') + track.label;
    };
    await pc.setLocalDescription(await pc.createOffer());
    const deadline = Date.now() + 25000;
    while (pc.iceGatheringState !== 'complete') {
      if (current !== session) return;
      if (Date.now() > deadline) throw new Error('ICE gathering timed out');
      await new Promise(resolve => setTimeout(resolve, 100));
    }
    if (current !== session) return;
    session.sent = true;
    await signal(session, 'start', pc.localDescription.sdp);
    if (current !== session) { await signal(session, 'stop'); return; }
    async function poll() {
      try {
        if (ws?.readyState === WebSocket.OPEN && session.boundSocket !== ws) {
          ws.send(JSON.stringify({type: 'bindShare', id: session.id}));
          session.boundSocket = ws;
        }
        const answer = await signal(session, 'status');
        if (current !== session) return;
        if (!pc.remoteDescription && answer) {
          await pc.setRemoteDescription({type:'answer', sdp:answer});
          if (current !== session) return;
          if (requestedCodec && !['sendonly', 'sendrecv'].includes(transceiver.currentDirection))
            throw new Error(msg('Receiver did not accept ', '接收端未接受 ') + requestedCodec);
          refresh();
          await resizeSender();
        }
        if (Date.now() > deadline && pc.connectionState !== 'connected' && !session.connected)
          throw new Error('Receiver connection timed out');
        if (pc.connectionState === 'connected') session.connected = true;
        if (session.connected && current === session) {
          const stats = await session.sender.getStats().catch(() => new Map());
          if (current !== session) return;
          stats.forEach(report => {
            if (report.type !== 'outbound-rtp' || !report.frameWidth || !report.frameHeight) return;
            const actualCodec = stats.get(report.codecId)?.mimeType;
            const details = [actualCodec, report.frameWidth + '×' + report.frameHeight];
            if (Number.isFinite(report.framesPerSecond)) details.push(report.framesPerSecond + ' fps');
            el('capture-status').textContent = track.label + ' · ' + msg('Sending ', '实际发送 ') +
                details.filter(Boolean).join(' · ');
          });
        }
        session.timer = setTimeout(poll, session.connected ? 3000 : 350);
      } catch (error) {
        if (current === session) stop(error.message);
      }
    }
    await poll();
  } catch (error) {
    if (current === session) stop(error.name + ': ' + error.message);
  }
}

dialog.onclose = () => { if (!dialog.open && current && !current.started) stop(); };
function openCapture(screen) {
  if (current?.started) {
    el('options').hidden = false;
    status.textContent = current.stream.getVideoTracks()[0].label;
    el('cast').hidden = el('suppress-label').hidden = true;
    quality.disabled = true;
    dialog.showModal();
  } else {
    prepare(screen);
  }
}
el('screen').onclick = () => openCapture(true);
el('camera').onclick = () => openCapture(false);
window.addEventListener('pagehide', () => stop('', true));
refresh();
})();
