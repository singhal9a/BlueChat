const $ = id => document.getElementById(id);
const devices = new Map();
const messages = new Set();
const connected = new Set();
const connecting = new Set();

function makeId() {
  return (window.crypto && crypto.randomUUID) ? crypto.randomUUID() : 'bb-' + Date.now() + '-' + Math.random().toString(16).slice(2);
}

function readBlobAsBase64(blob) {
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(String(reader.result).split(',')[1]);
    reader.onerror = () => reject(reader.error || new Error('Could not read the selected file'));
    reader.readAsDataURL(blob);
  });
}

function esc(s) {
  return String(s).replace(/[&<>"']/g, c => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
  }[c]));
}

function nativeCall(name, ...args) {
  try {
    if (window.Android && typeof Android[name] === 'function') {
      const result = Android[name](...args);
      return result !== false;
    }
  } catch (e) {
    setState('Android bridge error: ' + (e.message || e));
  }
  return false;
}

function setState(message, active = false) {
  $('state').textContent = message;
  $('state').classList.toggle('on', active);
}

function drawDevices() {
  const root = $('devices');
  root.innerHTML = '';
  if (!devices.size) {
    root.innerHTML = '<div class="empty">No devices found yet. Both phones should open Huddle and enable Bluetooth.</div>';
    return;
  }
  devices.forEach((d, address) => {
    const isConnected = connected.has(address);
    const isConnecting = connecting.has(address);
    const el = document.createElement('div');
    el.className = 'device';
    el.innerHTML = `<div>📱 ${esc(d.name || 'Nearby device')}<small>${esc(address)} · ${isConnected ? 'Connected' : isConnecting ? 'Connecting…' : 'Available'}</small></div><button ${(isConnected || isConnecting) ? 'disabled' : ''} data-address="${esc(address)}">${isConnected ? 'Connected' : isConnecting ? 'Connecting…' : 'Connect'}</button>`;
    root.appendChild(el);
  });
  root.querySelectorAll('button[data-address]').forEach(button => {
    button.onclick = () => connectTo(button.dataset.address);
  });
}

function connectTo(address) {
  if (!address || connecting.has(address) || connected.has(address)) return;
  connecting.add(address);
  const name = devices.get(address)?.name || 'nearby device';
  setState('Connecting to ' + name + '…', true);
  drawDevices();
  if (!nativeCall('connect', address)) {
    connecting.delete(address);
    setState('Could not start Bluetooth connection. Reopen the app and try again.');
    drawDevices();
  }
}

function updateMessageStatus(messageId, status) {
  const target = Array.from(document.querySelectorAll('.msg')).find(el => el.dataset.messageId === messageId);
  if (!target) return;
  const current = target.dataset.status || '';
  const rank = { sending: 1, sent: 2, delivered: 3, failed: 4 };
  if (current === 'delivered' && status !== 'delivered') return;
  if (rank[status] < rank[current]) return;
  target.dataset.status = status;
  const meta = target.querySelector('.meta');
  if (meta) meta.textContent = meta.textContent.replace(/ · (sending|sent|delivered|failed)$/, ' · ' + status);
}

function addMessage(packet, mine = false, status = '') {
  if (!packet.id || messages.has(packet.id)) return;
  messages.add(packet.id);
  const welcome = document.querySelector('.welcome');
  if (welcome) welcome.remove();

  const el = document.createElement('div');
  el.className = 'msg' + (mine ? ' mine' : '');
  el.dataset.messageId = packet.id;
  if (mine && status) el.dataset.status = status;

  let content = '';
  if (packet.type === 'file') {
    if (packet.uri) {
      content = `<div>📎 ${esc(packet.name || 'Attachment')}</div><small>Saved to Downloads / Huddle</small><div><button class="open-file" data-uri="${esc(packet.uri)}">Open attachment</button></div>`;
    } else if (packet.mime && packet.mime.startsWith('image/') && packet.data) {
      content = `<div>${esc(packet.name || 'Image')}</div><img src="data:${esc(packet.mime)};base64,${packet.data}" alt="${esc(packet.name || 'image')}">`;
    } else {
      content = `📎 ${esc(packet.name || 'File')}<br><small>Attachment transfer</small>`;
    }
  } else {
    content = esc(packet.body || '');
  }

  const sender = mine ? 'You' : esc(packet.fromName || 'Nearby user');
  el.innerHTML = `${content}<div class="meta">${sender} · ${new Date(packet.createdAt || Date.now()).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}${mine ? ' · ' + esc(status) : ''}</div>`;
  $('chat').appendChild(el);
  const openButton = el.querySelector('.open-file');
  if (openButton) openButton.onclick = () => nativeCall('openReceivedFile', openButton.dataset.uri);
  $('chat').scrollTop = $('chat').scrollHeight;
}

function send() {
  const value = $('message').value.trim();
  if (!value) return;
  if (!connected.size) {
    setState('Not connected. Connect to a nearby Huddle user before sending.', false);
    return;
  }
  const packet = {
    id: makeId(),
    type: 'text',
    from: 'me',
    fromName: displayName,
    body: value,
    room: 'everyone',
    createdAt: Date.now()
  };
  addMessage(packet, true, 'sending');
  const accepted = nativeCall('sendText', value, 'everyone', packet.id);
  if (!accepted) {
    updateMessageStatus(packet.id, 'failed');
    setState('Message could not be sent. Check your Bluetooth connection and try again.', false);
    return;
  }
  $('message').value = '';
}

function handleNativeEvent(event, value) {
  // Status and error events are plain strings, not JSON. Parsing them first
  // caused the UI to silently discard the most useful connection feedback.
  if (event === 'status') {
    setState(String(value), /connected|listening/i.test(String(value)));
    return;
  }
  if (event === 'error') {
    connecting.clear();
    setState(String(value || 'Bluetooth error'), false);
    drawDevices();
    return;
  }

  let packet;
  try {
    packet = typeof value === 'string' ? JSON.parse(value) : value;
  } catch (e) {
    console.warn('Invalid native event', event, value, e);
    setState('Received an unreadable Bluetooth response.', false);
    return;
  }

  if (event === 'device') {
    devices.set(packet.address, { name: packet.name || 'Nearby device' });
    drawDevices();
    return;
  }

  if (event === 'connecting') {
    if (packet.address) connecting.add(packet.address);
    setState('Connecting to ' + (packet.name || 'nearby device') + '…', true);
    drawDevices();
    return;
  }

  if (event === 'connectionFailed') {
    if (packet.address) connecting.delete(packet.address);
    setState('Connection failed: ' + (packet.reason || 'Unknown Bluetooth error'), false);
    drawDevices();
    return;
  }

  if (event === 'peer') {
    if (packet.connected) {
      connecting.delete(packet.address);
      connected.add(packet.address);
      if (!devices.has(packet.address)) devices.set(packet.address, { name: packet.name || 'Bluetooth peer' });
      else if (packet.name) devices.set(packet.address, { name: packet.name });
      setState('Connected to ' + (packet.name || 'Bluetooth peer'), true);
    } else {
      connected.delete(packet.address);
      connecting.delete(packet.address);
      setState(connected.size ? connected.size + ' Bluetooth peer(s) connected' : 'Disconnected', false);
    }
    $('peerCount').textContent = connected.size + ' connected';
    drawDevices();
    return;
  }

  if (event === 'sent') {
    updateMessageStatus(packet.messageId || '', 'sent');
    return;
  }

  if (event === 'sendFailed') {
    updateMessageStatus(packet.messageId || '', 'failed');
    setState(packet.reason || 'Message could not be sent. Check your Bluetooth connection.', false);
    return;
  }

  if (event === 'message') {
    addMessage(packet, false);
    return;
  }

  if (event === 'delivery') {
    updateMessageStatus(packet.messageId || '', 'delivered');
    return;
  }

  if (event === 'fileReceived') {
    packet.type = 'file';
    packet.id = packet.transferId || makeId();
    addMessage(packet, false);
    setState('Attachment received and saved in Downloads / Huddle.', true);
    return;
  }

  if (event === 'fileReceiveProgress') {
    const total = Number(packet.total || 0);
    const received = Number(packet.received || 0);
    const percent = total > 0 ? Math.min(100, Math.floor(received * 100 / total)) : 0;
    setState('Receiving ' + (packet.name || 'attachment') + ' · ' + percent + '%', true);
    return;
  }

  if (event === 'fileSendComplete') {
    const target = document.querySelector('[data-message-id="' + CSS.escape(packet.transferId || '') + '"] .meta');
    if (target) target.textContent = 'You · ' + new Date().toLocaleTimeString([], {hour:'2-digit',minute:'2-digit'}) + ' · transfer sent';
    setState('Attachment sent to connected phone(s).', true);
    return;
  }

  if (event === 'fileTransferError') {
    setState('Attachment failed: ' + (packet.reason || 'Bluetooth transfer error'), false);
    return;
  }
}

window.onNativeEvent = handleNativeEvent;

let displayName = localStorage.getItem('bluebridgeDisplayName') || 'Huddle user';
$('displayName').value = displayName;
nativeCall('setDisplayName', displayName);
$('displayName').addEventListener('change', () => {
  displayName = $('displayName').value.trim().slice(0, 32) || 'Huddle user';
  $('displayName').value = displayName;
  localStorage.setItem('bluebridgeDisplayName', displayName);
  nativeCall('setDisplayName', displayName);
});

$('send').onclick = send;
$('message').addEventListener('keydown', event => {
  if (event.key === 'Enter') send();
});
$('scan').onclick = () => {
  setState('Scanning for nearby Bluetooth devices…', true);
  nativeCall('scan');
};
$('file').onchange = async event => {
  const file = event.target.files[0];
  if (!file) return;
  if (!connected.size) {
    setState('Connect to a nearby person before sharing an attachment.', false);
    event.target.value = '';
    return;
  }

  const transferId = makeId();
  const mime = file.type || 'application/octet-stream';
  addMessage({id: transferId, type: 'file', name: file.name, mime, createdAt: Date.now()}, true, 'preparing');
  setState('Preparing ' + file.name + '…', true);
  try {
    if (!nativeCall('beginFileTransfer', transferId, file.name, mime, file.size, 'everyone')) {
      throw new Error('Could not start the attachment transfer.');
    }
    // Small sequential chunks avoid loading the entire attachment into memory
    // or constructing one enormous JSON/Bluetooth message.
    const chunkSize = 24 * 1024;
    let index = 0;
    for (let offset = 0; offset < file.size; offset += chunkSize) {
      const base64 = await readBlobAsBase64(file.slice(offset, Math.min(offset + chunkSize, file.size)));
      if (!nativeCall('sendFileChunk', transferId, index, base64)) {
        throw new Error('The Bluetooth connection is unavailable.');
      }
      index++;
      const percent = Math.min(100, Math.floor(Math.min(offset + chunkSize, file.size) * 100 / Math.max(file.size, 1)));
      setState('Sending ' + file.name + ' · ' + percent + '%', true);
    }
    nativeCall('endFileTransfer', transferId, file.name);
  } catch (error) {
    setState('Attachment failed: ' + (error.message || error), false);
  } finally {
    event.target.value = '';
  }
};

setTimeout(() => nativeCall('start'), 600);
