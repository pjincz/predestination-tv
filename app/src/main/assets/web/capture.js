(() => {
  if (location.protocol !== 'https:') return;
'use strict';

const el = id => document.getElementById(id);
const zh = document.documentElement.lang === 'zh';
const devices = navigator.mediaDevices;
let current;
function refresh() {
  localCapture = current ? () => stop() : null;
  controls();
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
  const session = {id: crypto.randomUUID()};
  current = session;
  refresh();
  try {
    const stream = await (screen ? devices.getDisplayMedia({video:true, audio:false}) :
                                   devices.getUserMedia({video:true}));
    if (current !== session) { stream.getTracks().forEach(track => track.stop()); return; }
    session.stream = stream;
    refresh();
    const track = stream.getVideoTracks()[0];
    track.onended = () => { if (current === session) stop(); };
    el('preview').srcObject = stream;
    el('capture-status').textContent = zh ? '正在连接接收端…' : 'Connecting to receiver…';
    const pc = new RTCPeerConnection({iceServers:[]});
    session.pc = pc;
    pc.addTransceiver(track, {direction:'sendonly', streams:[stream]});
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
        if (!pc.remoteDescription && answer) await pc.setRemoteDescription({type:'answer', sdp:answer});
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
