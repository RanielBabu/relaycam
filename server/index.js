import { createServer } from 'node:http';
import { readFile } from 'node:fs/promises';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { WebSocketServer } from 'ws';

const root = join(dirname(fileURLToPath(import.meta.url)), '..', 'studio');
const peers = new Map();
const key = (role, id) => `${role}:${id}`;
const send = (socket, message) => socket?.readyState === socket.OPEN && socket.send(JSON.stringify(message));
const relay = (role, id, message) => {
  for (const socket of peers.get(key(role, id)) ?? []) send(socket, message);
};
const server = createServer(async (req, res) => {
  const page = new URL(req.url, 'http://localhost').pathname === '/obs' ? 'obs.html' : 'index.html';
  try {
    res.writeHead(200, { 'content-type': 'text/html; charset=utf-8' });
    res.end(await readFile(join(root, page)));
  } catch {
    res.writeHead(500).end('Studio assets unavailable');
  }
});
const sockets = new WebSocketServer({ server });

sockets.on('connection', (socket, req) => {
  const url = new URL(req.url, 'http://localhost');
  const role = url.searchParams.get('role');
  const id = url.searchParams.get('id');
  if (!['phone', 'studio', 'obs'].includes(role) || !id) return socket.close(1008, 'role and id required');
  const ownKey = key(role, id);
  const group = peers.get(ownKey) ?? new Set();
  group.add(socket);
  peers.set(ownKey, group);
  if (role === 'phone') {
    relay('studio', id, { type: 'phone-state', id, state: 'connected' });
    relay('obs', id, { type: 'phone-state', id, state: 'connected' });
    for (const viewer of ['studio', 'obs']) if (peers.has(key(viewer, id))) send(socket, { type: 'viewer-ready', viewer });
  } else {
    send(socket, { type: 'phone-state', id, state: peers.has(key('phone', id)) ? 'connected' : 'offline' });
    relay('phone', id, { type: 'viewer-ready', viewer: role });
  }
  socket.on('message', (raw) => {
    let message;
    try { message = JSON.parse(raw.toString()); } catch { return; }
    if (!['offer', 'answer', 'ice', 'stop', 'video-received', 'camera-capabilities', 'camera-capabilities-request', 'camera-command', 'camera-result', 'obs-config', 'video-metadata', 'video-metadata-request'].includes(message.type)) return;
    if (message.type === 'obs-config') {
      if (role === 'studio' && peers.has(key('phone', id)) && typeof message.address === 'string' && typeof message.password === 'string' && typeof message.sourceName === 'string') {
        relay('phone', id, { type: 'obs-config', id, address: message.address, password: message.password, sourceName: message.sourceName });
      }
      return;
    }
    if (message.type === 'video-metadata-request') {
      if (role === 'studio' && peers.has(key('phone', id))) relay('phone', id, { ...message, id });
      return;
    }
    if (message.type === 'video-metadata') {
      if (role === 'phone') relay('studio', id, { ...message, id });
      return;
    }
    if (message.type === 'camera-capabilities-request') {
      if (role === 'studio' && peers.has(key('phone', id))) relay('phone', id, { ...message, id });
      return;
    }
    if (message.type === 'camera-command') {
      if (role === 'studio' && peers.has(key('phone', id))) relay('phone', id, { ...message, id });
      return;
    }
    if (message.type === 'camera-capabilities' || message.type === 'camera-result') {
      if (role === 'phone') relay('studio', id, { ...message, id });
      return;
    }
    if (message.type === 'video-received') {
      if (['studio', 'obs'].includes(role)) {
        const receipt = { type: 'video-received', viewer: role, id };
        if (role === 'obs' && Number.isFinite(message.width) && Number.isFinite(message.height) && Number.isFinite(message.mediaTime)) {
          receipt.width = message.width;
          receipt.height = message.height;
          receipt.mediaTime = message.mediaTime;
        }
        relay('phone', id, receipt);
      }
      return;
    }
    if (message.type === 'stop') {
      relay('studio', id, { type: 'phone-state', id, state: 'offline' });
      relay('obs', id, { type: 'phone-state', id, state: 'offline' });
      return;
    }
    const targetRole = role === 'phone' ? message.viewer : 'phone';
    if (targetRole && ['studio', 'obs', 'phone'].includes(targetRole)) {
      relay(targetRole, id, { ...message, id });
    }
  });
  socket.on('close', () => {
    group.delete(socket);
    if (!group.size) peers.delete(ownKey);
    if (role === 'phone' && !group.size) {
      relay('studio', id, { type: 'phone-state', id, state: 'offline' });
      relay('obs', id, { type: 'phone-state', id, state: 'offline' });
    }
  });
});

const port = Number(process.env.PORT || 8080);
server.listen(port, '0.0.0.0', () => console.log(`RelayCam Studio listening on http://0.0.0.0:${server.address().port}`));
