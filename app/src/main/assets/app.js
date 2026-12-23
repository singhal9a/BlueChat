const $ = id => document.getElementById(id);
const devices = new Map();
const messages = new Set();
const connected = new Set();
const connecting = new Set();

function esc(s) {
  return String(s).replace(/[&<>"']/g, c => ({
    '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;'
  }[c]));
}

function nativeCall(name, ...args) {
  try {
    if (window.Android && typeof Android[name] === 'function') {
      Android[name](...args);
      return true;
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
    root.innerHTML = '<div class="empty">No devices found yet. Both phones should open BlueBridge and enable Bluetooth.</div>';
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

function addMessage(packet, mine = false, status = '') {
  if (!packet.id || messages.has(packet.id)) return;
  messages.add(packet.id);
  const welcome = document.querySelector('.welcome');
  if (welcome) welcome.remove();

  const el = document.createElement('div');
  el.className = 'msg' + (mine ? ' mine' : '');
  el.dataset.messageId = packet.id;

  let content = '';
  if (packet.type === 'file') {
    if (packet.mime && packet.mime.startsWith('image/') && packet.data) {
      content = `<div>${esc(packet.name || 'Image')}</div><img src="data:${esc(packet.mime)};base64,${packet.data}" alt="${esc(packet.name || 'image')}">`;
    } else {
      content = `📎 ${esc(packet.name || 'File')}<br><small>Received over Bluetooth</small>`;
    }
  } else {
    content = esc(packet.body || '');
  }

  const sender = mine ? 'You' : esc(packet.fromName || 'Nearby user');
  el.innerHTML = `${content}<div class="meta">${sender} · ${new Date(packet.createdAt || Date.now()).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}${mine ? ' · ' + esc(status) : ''}</div>`;
  $('chat').appendChild(el);
  $('chat').scrollTop = $('chat').scrollHeight;
}

function send() {
  const value = $('message').value.trim();
  if (!value) return;
  if (!connected.size) {
    setState('Not connected. Connect to a nearby BlueBridge user before sending.', false);
    return;
  }
  const packet = {
    id: crypto.randomUUID(),
    type: 'text',
    from: 'me',
    fromName: displayName,
    body: value,
    room: 'everyone',
    createdAt: Date.now()
  };
  addMessage(packet, true, 'sending');
  nativeCall('sendText', value, 'everyone');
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

  if (event === 'message') {
    addMessage(packet, false);
    return;
  }

  if (event === 'delivery') {
    const target = Array.from(document.querySelectorAll('.msg')).find(el => el.dataset.messageId === (packet.messageId || ''));
    const meta = target?.querySelector('.meta');
    if (meta) meta.textContent = meta.textContent.replace(/sending|sent/g, 'delivered');
  }
}

window.onNativeEvent = handleNativeEvent;

let displayName = localStorage.getItem('bluebridgeDisplayName') || 'BlueBridge user';
$('displayName').value = displayName;
nativeCall('setDisplayName', displayName);
$('displayName').addEventListener('change', () => {
  displayName = $('displayName').value.trim().slice(0, 32) || 'BlueBridge user';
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
    setState('Not connected. Connect to a nearby user before sending a file.', false);
    event.target.value = '';
    return;
  }
  if (file.size > 7 * 1024 * 1024) {
    alert('Please choose a file smaller than 7 MB.');
    event.target.value = '';
    return;
  }
  const data = await new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => resolve(String(reader.result).split(',')[1]);
    reader.onerror = reject;
    reader.readAsDataURL(file);
  });
  const packet = {
    id: crypto.randomUUID(),
    type: 'file',
    from: 'me',
    fromName: displayName,
    name: file.name,
    mime: file.type || 'application/octet-stream',
    data,
    createdAt: Date.now()
  };
  addMessage(packet, true, 'sending');
  nativeCall('sendFile', file.name, packet.mime, data, 'everyone');
  event.target.value = '';
};

setTimeout(() => nativeCall('start'), 600);
