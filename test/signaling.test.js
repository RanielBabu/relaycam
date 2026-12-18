import { after, before, test } from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import WebSocket from 'ws';

let server;
let base;
before(async () => {
  server = spawn(process.execPath, ['server/index.js'], { env: { ...process.env, PORT: '0' }, stdio: ['ignore', 'pipe', 'inherit'] });
  let output = '';
  server.stdout.on('data', chunk => { output += chunk; });
  await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('server startup timeout')), 5000);
    const check = () => {
      const match = output.match(/http:\/\/0\.0\.0\.0:(\d+)/);
      if (match) { clearTimeout(timer); base = `http://127.0.0.1:${match[1]}`; resolve(); }
      else setTimeout(check, 20);
    };
    check();
  });
});
after(() => server?.kill());

const queues = new WeakMap();
const waiters = new WeakMap();
function connect(role, id) {
  const socket = new WebSocket(`${base.replace('http', 'ws')}/?role=${role}&id=${id}`);
  const queue = [];
  const pending = [];
  queues.set(socket, queue);
  waiters.set(socket, pending);
  socket.on('message', raw => {
    const message = JSON.parse(raw.toString());
    const index = pending.findIndex(waiter => waiter.type === message.type);
    if (index < 0) queue.push(message);
    else pending.splice(index, 1)[0].resolve(message);
  });
  return once(socket, 'open').then(() => socket);
}
function next(socket, type) {
  const queue = queues.get(socket);
  const index = queue.findIndex(message => message.type === type);
  if (index >= 0) return Promise.resolve(queue.splice(index, 1)[0]);
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`timed out waiting for ${type}`)), 2000);
    waiters.get(socket).push({ type, resolve: message => { clearTimeout(timer); resolve(message); } });
  });
}

test('a reconnected viewer receives viewer-ready so the phone can offer on a fresh peer', async () => {
  const id = `reconnect-${Date.now()}`;
  const phone = await connect('phone', id);
  const firstViewer = await connect('studio', id);
  try {
    assert.equal((await next(phone, 'viewer-ready')).viewer, 'studio');
    firstViewer.close();
    await new Promise(resolve => setTimeout(resolve, 50));
    const viewer = await connect('studio', id);
    try {
      assert.equal((await next(phone, 'viewer-ready')).viewer, 'studio');
      const offer = next(viewer, 'offer');
      phone.send(JSON.stringify({ type: 'offer', viewer: 'studio', sdp: 'fresh-offer' }));
      assert.equal((await offer).sdp, 'fresh-offer');
    } finally { viewer.close(); }
  } finally { phone.close(); }
});

test('camera commands and results stay on the matching phone feed', async () => {
  const id = `camera-${Date.now()}`;
  const studio = await connect('studio', id);
  const otherStudio = await connect('studio', `${id}-other`);
  const phone = await connect('phone', id);
  const otherPhone = await connect('phone', `${id}-other`);
  try {
    const request = next(phone, 'camera-capabilities-request');
    studio.send(JSON.stringify({ type: 'camera-capabilities-request' }));
    assert.equal((await request).type, 'camera-capabilities-request');
    const command = next(phone, 'camera-command');
    studio.send(JSON.stringify({ type: 'camera-command', commandId: 'cmd-1', control: 'zoom', value: 2 }));
    assert.equal((await command).commandId, 'cmd-1');
    const capability = next(studio, 'camera-capabilities');
    phone.send(JSON.stringify({ type: 'camera-capabilities', cameras: [] }));
    assert.deepEqual((await capability).cameras, []);
    const result = next(studio, 'camera-result');
    phone.send(JSON.stringify({ type: 'camera-result', commandId: 'cmd-1', status: 'failed', reason: 'unsupported' }));
    assert.equal((await result).commandId, 'cmd-1');
    assert.equal(queues.get(otherPhone).some(message => message.type === 'camera-command'), false);
    assert.equal(queues.get(otherStudio).some(message => message.type === 'camera-result'), false);
  } finally { studio.close(); otherStudio.close(); phone.close(); otherPhone.close(); }
});

test('Studio and OBS receive the phone offer/answer and offline state for their own feed', async () => {
  const id = `transport-${Date.now()}`;
  const studio = await connect('studio', id);
  const obs = await connect('obs', id);
  try {
    assert.equal((await next(studio, 'phone-state')).state, 'offline');
    assert.equal((await next(obs, 'phone-state')).state, 'offline');
    const studioConnected = next(studio, 'phone-state');
    const obsConnected = next(obs, 'phone-state');
    const phone = await connect('phone', id);
    assert.equal((await studioConnected).state, 'connected');
    assert.equal((await obsConnected).state, 'connected');
    assert.deepEqual((await next(phone, 'viewer-ready')).viewer, 'studio');
    assert.deepEqual((await next(phone, 'viewer-ready')).viewer, 'obs');
    const offerArrived = next(studio, 'offer');
    phone.send(JSON.stringify({ type: 'offer', viewer: 'studio', sdp: 'offer-sdp' }));
    assert.equal((await offerArrived).sdp, 'offer-sdp');
    const answerPromise = next(phone, 'answer');
    studio.send(JSON.stringify({ type: 'answer', viewer: 'studio', sdp: 'answer-sdp' }));
    const answer = await answerPromise;
    assert.equal(answer.viewer, 'studio');
    assert.equal(answer.sdp, 'answer-sdp');
    const obsOffer = next(obs, 'offer');
    phone.send(JSON.stringify({ type: 'offer', viewer: 'obs', sdp: 'obs-offer' }));
    assert.equal((await obsOffer).sdp, 'obs-offer');
    const candidatePromise = next(obs, 'ice');
    phone.send(JSON.stringify({ type: 'ice', viewer: 'obs', candidate: { candidate: 'host-candidate' } }));
    assert.deepEqual((await candidatePromise).candidate, { candidate: 'host-candidate' });
    const offline = next(studio, 'phone-state');
    phone.send(JSON.stringify({ type: 'stop' }));
    assert.equal((await offline).state, 'offline');
    assert.match(await (await fetch(`${base}/obs?id=${id}`)).text(), /RelayCam · waiting for phone/);
    assert.match(await (await fetch(`${base}/`)).text(), /RelayCam Studio/);
    phone.close();
  } finally {
    studio.close(); obs.close();
  }
});

test('OBS connection details and source mapping are sent only to the mapped phone', async () => {
  const id = `obs-config-${Date.now()}`;
  const studio = await connect('studio', id);
  const phone = await connect('phone', id);
  const otherPhone = await connect('phone', `${id}-other`);
  try {
    const config = next(phone, 'obs-config');
    studio.send(JSON.stringify({ type: 'obs-config', address: 'ws://192.168.1.9:4455', password: 'secret', sourceName: 'RelayCam Main' }));
    assert.deepEqual(await config, { type: 'obs-config', address: 'ws://192.168.1.9:4455', password: 'secret', sourceName: 'RelayCam Main', id });
    assert.equal(queues.get(otherPhone).some(message => message.type === 'obs-config'), false);
  } finally { studio.close(); phone.close(); otherPhone.close(); }
});
