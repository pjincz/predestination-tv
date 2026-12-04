(() => {
  if (location.protocol !== 'https:') return;
'use strict';

const el = id => document.getElementById(id);
const zh = document.documentElement.lang === 'zh';
const devices = navigator.mediaDevices;
let current;
const audio = el('screen-audio');
const mic = el('camera-mic');
mic.parentElement.hidden = false;
mic.onchange = () => {
  if (current?.audioTrack && !current.screen) current.audioTrack.enabled = mic.checked;
};
audio.parentElement.hidden = false;
audio.onchange = () => {
  if (current?.screen && current.audioTrack) current.audioTrack.enabled = audio.checked;
};
const scale = el('screen-scale');
const initial = Math.max(1, Math.min(100, Math.round(100 / (window.devicePixelRatio || 1))));
let percentage = initial;
try {
  const saved = Number(localStorage.getItem('screenScale'));
  if (Number.isInteger(saved) && saved >= 1 && saved <= 100) percentage = saved;
} catch {}
for (const value of [...new Set([100, 75, 50, 33, initial, percentage])].sort((a, b) => b - a)) {
  scale.add(new Option(value + '%', String(value)));
}
scale.value = String(percentage);
scale.parentElement.hidden = false;
scale.onchange = async () => {
  const value = Number(scale.value);
  const session = current;
  try {
    if (session?.sender) {
      session.resizing = true;
      refresh();
      const parameters = session.sender.getParameters();
      parameters.encodings[0].scaleResolutionDownBy = 100 / value;
      await session.sender.setParameters(parameters);
      if (current !== session) return;
    }
    percentage = value;
    try { localStorage.setItem('screenScale', String(value)); } catch {}
  } catch (error) {
    if (current === session) el('capture-status').textContent = error.message;
  } finally {
    if (session) session.resizing = false;
    scale.value = String(percentage);
    refresh();
  }
};

function refresh() {
  localCapture = current ? () => stop() : null;
  controls();
  audio.disabled = !!current && (!current.screen || !current.audioTrack);
  mic.disabled = !!current && (current.screen || !current.audioTrack);
  scale.disabled = !!current && (!current.sender || !current.pc.remoteDescription || current.resizing);
  el('preview').hidden = !current?.stream;
  el('screen').disabled = !!current || !devices?.getDisplayMedia || !window.RTCPeerConnection;
  el('camera').disabled = !!current || !devices?.getUserMedia || !window.RTCPeerConnection;
}

async function signal(session, command, offer) {
  const response = await fetch('/capture/signal', {
    method: 'POST', headers: {'Content-Type':'application/json'},
    body: JSON.stringify({id:session.id, command, offer}), keepalive:command === 'stop'
  });
  const body = await response.text();
  if (!response.ok) throw new Error(body || ('HTTP ' + response.status));
  return body;
}

function stop(message = '', leaving = false) {
  const session = current;
  current = null;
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

async function start(screen) {
  if (current) return;
  const session = {id: crypto.randomUUID(), screen};
  current = session;
  refresh();
  try {
    const stream = await (screen ? devices.getDisplayMedia({
      video: true, audio: audio.checked ? {suppressLocalAudioPlayback: true} : false
    }) :
                                   devices.getUserMedia({video:true, audio:mic.checked}));
    if (current !== session) { stream.getTracks().forEach(track => track.stop()); return; }
    session.stream = stream;
    session.audioTrack = stream.getAudioTracks()[0];
    refresh();
    const track = stream.getVideoTracks()[0];
    track.onended = () => { if (current === session) stop(); };
    el('preview').srcObject = stream;
    el('capture-status').textContent = zh ? '正在连接接收端…' : 'Connecting to receiver…';
    const pc = new RTCPeerConnection({iceServers:[]});
    session.pc = pc;
    const options = {direction:'sendonly', streams:[stream]};
    if (screen) options.sendEncodings = [{scaleResolutionDownBy: 100 / percentage}];
    const transceiver = pc.addTransceiver(track, options);
    if (screen) session.sender = transceiver.sender;
    if (session.audioTrack) {
      pc.addTransceiver(session.audioTrack, {direction:'sendonly', streams:[stream]});
    }
    const audioHint = screen && audio.checked && !session.audioTrack ?
        (zh ? '（未获取到共享音轨）' : ' (no audio track supplied)') : '';
    pc.onconnectionstatechange = () => {
      if (current !== session) return;
      if (pc.connectionState === 'failed') stop('WebRTC: ' + pc.connectionState);
      if (pc.connectionState === 'connected') el('capture-status').textContent =
          (zh ? '正在共享 · ' : 'Sharing · ') + track.label + audioHint;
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
          refresh();
        }
        if (Date.now() > deadline && pc.connectionState !== 'connected' && !session.connected)
          throw new Error('Receiver connection timed out');
        if (pc.connectionState === 'connected') session.connected = true;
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

el('screen').onclick = () => start(true);
el('camera').onclick = () => start(false);
window.addEventListener('pagehide', () => stop('', true));
refresh();
})();
