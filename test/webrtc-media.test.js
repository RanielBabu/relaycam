import { after, before, test } from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { chromium } from 'playwright-core';
import WebSocket from 'ws';

let server;
let browser;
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
  browser = await chromium.launch({ channel: 'chrome', headless: true, args: ['--autoplay-policy=no-user-gesture-required'] });
});
after(async () => {
  await browser?.close();
  server?.kill();
});

test('Studio keeps two independent feeds playing while the Target phone changes', async () => {
  const ids = [`multi-a-${Date.now()}`, `multi-b-${Date.now()}`];
  const colors = ['#ff0000', '#0000ff'];
  const dimensions = [[160, 90], [320, 180]];
  const studio = await browser.newPage();
  const phones = [];
  const receivers = [];
  try {
    await studio.goto(base);
    for (const id of ids) {
      await studio.locator('#phoneId').fill(id);
      await studio.locator('#addFeed').click();
      const phone = await browser.newPage();
      phones.push(phone);
      await phone.goto(base);
      await phone.evaluate(async ({ id, color, width, height }) => {
        const socket = new WebSocket(`${location.origin.replace('http', 'ws')}/?role=phone&id=${id}`);
        const peers = new Map();
        const canvas = document.createElement('canvas');
        canvas.width = width;
        canvas.height = height;
        const context = canvas.getContext('2d');
        let frame = 0;
        window.frameTimer = setInterval(() => {
          context.fillStyle = color;
          context.fillRect(0, 0, canvas.width, canvas.height);
          frame++;
        }, 50);
        const track = canvas.captureStream(20).getVideoTracks()[0];
        socket.onmessage = async ({ data }) => {
          const message = JSON.parse(data);
          if (message.type === 'viewer-ready') {
            const peer = new RTCPeerConnection({ iceServers: [] });
            peers.set(message.viewer, peer);
            peer.addTrack(track, new MediaStream([track]));
            peer.onicecandidate = ({ candidate }) => candidate && socket.send(JSON.stringify({ type: 'ice', viewer: message.viewer, candidate }));
            const offer = await peer.createOffer();
            await peer.setLocalDescription(offer);
            socket.send(JSON.stringify({ type: 'offer', viewer: message.viewer, sdp: offer.sdp }));
          } else if (message.type === 'answer') {
            await peers.get(message.viewer)?.setRemoteDescription(message);
          } else if (message.type === 'ice') {
            await peers.get(message.viewer)?.addIceCandidate(message.candidate);
          }
        };
        window.testMedia = { socket, peers, track };
        await new Promise((resolve, reject) => {
          socket.onopen = resolve;
          socket.onerror = reject;
        });
      }, { id, color: colors[ids.indexOf(id)], width: dimensions[ids.indexOf(id)][0], height: dimensions[ids.indexOf(id)][1] });
      const obs = await browser.newPage();
      receivers.push(obs);
      await obs.goto(`${base}/obs?id=${id}`);
    }

    await Promise.all(ids.map(id => studio.locator(`[data-phone-id="${id}"] video`).waitFor({ state: 'attached' })));
    const videos = [...ids.map(id => studio), ...receivers];
    await Promise.all(videos.map((page, index) => page.waitForFunction(({ id, studioPage, width, height }) => {
      const video = document.querySelector(studioPage ? `[data-phone-id="${id}"] video` : 'video');
      return video.videoWidth === width && video.videoHeight === height && video.currentTime > 0.5;
    }, { id: ids[index % 2], studioPage: index < 2, ...Object.fromEntries(['width', 'height'].map((key, axis) => [key, dimensions[index % 2][axis]])) }, { timeout: 15000 })));
    const before = await Promise.all(ids.map(id => studio.locator(`[data-phone-id="${id}"] video`).evaluate(video => video.currentTime)));
    await studio.locator(`[data-phone-id="${ids[1]}"] button[aria-label^="Make Target"]`).click();
    assert.equal(await studio.locator('[aria-pressed="true"]').getAttribute('data-phone-id'), ids[1]);
    await Promise.all(ids.map((id, index) => studio.waitForFunction(({ id, start }) => document.querySelector(`[data-phone-id="${id}"] video`).currentTime > start + 0.5, { id, start: before[index] }, { timeout: 10000 })));
    await studio.waitForFunction(ids => ids.every(id => {
      const quality = document.querySelector(`[data-phone-id="${id}"] .feed-quality`)?.textContent ?? '';
      return /Bitrate: [1-9]/.test(quality) && /Frame rate: [1-9]/.test(quality);
    }), ids, { timeout: 10000 });
    for (const [index, id] of ids.entries()) {
      const quality = await studio.locator(`[data-phone-id="${id}"] .feed-quality`).textContent();
      assert.match(quality, new RegExp(`Resolution: ${dimensions[index][0]} × ${dimensions[index][1]}`));
      assert.match(quality, /Latency: Not established/);
      assert.match(quality, /Dropped frames: (\d+|Not reported)/);
    }
    const pixelSamples = await Promise.all(videos.map((page, index) => page.locator(index < 2 ? `[data-phone-id="${ids[index]}"] video` : 'video').evaluate(video => {
      const canvas = document.createElement('canvas');
      canvas.width = canvas.height = 1;
      const context = canvas.getContext('2d');
      context.drawImage(video, 0, 0, 1, 1);
      return [...context.getImageData(0, 0, 1, 1).data];
    })));
    assert.ok(pixelSamples[0][0] > pixelSamples[0][2], 'phone A should map to its red Studio feed');
    assert.ok(pixelSamples[1][2] > pixelSamples[1][0], 'phone B should map to its blue Studio feed');
    assert.ok(pixelSamples[2][0] > pixelSamples[2][2], 'phone A should map to its red OBS feed');
    assert.ok(pixelSamples[3][2] > pixelSamples[3][0], 'phone B should map to its blue OBS feed');
  } finally {
    await Promise.all(phones.map(phone => phone.evaluate(() => { clearInterval(window.frameTimer); window.testMedia?.track.stop(); window.testMedia?.socket.close(); for (const peer of window.testMedia?.peers.values() ?? []) peer.close(); }).catch(() => {})));
    await Promise.all([studio, ...phones, ...receivers].map(page => page.close()));
  }
});

test('camera controls report capabilities and send commands only to the Target phone', async () => {
  const ids = [`control-a-${Date.now()}`, `control-b-${Date.now()}`];
  const studio = await browser.newPage();
  const phones = [];
  const received = new Map();
  const pending = new Map();
  const connectFakePhone = async id => {
    const socket = new WebSocket(`${base.replace('http', 'ws')}/?role=phone&id=${id}`);
    phones.push(socket);
    received.set(id, []);
    socket.on('message', raw => {
      const message = JSON.parse(raw.toString());
      received.get(id).push(message);
      const waiters = pending.get(`${id}:${message.type}`) ?? [];
      waiters.shift()?.(message);
      if (message.type === 'camera-capabilities-request') socket.send(JSON.stringify({
        type: 'camera-capabilities', selectedCamera: 'back-0', cameras: [
          { id: 'back-0', facing: 'back', focalLengthsMm: [4.2], physicalLenses: [], physicalLensSelectionAvailable: false, autofocus: true, focusLock: true, manualFocus: true, minFocusDistanceDiopters: 8, tapToFocus: true, zoom: { available: true, min: 1, max: 4, type: 'sensor' } },
          { id: 'front-0', facing: 'front', focalLengthsMm: [2.8], physicalLenses: [], physicalLensSelectionAvailable: false, autofocus: false, focusLock: false, manualFocus: false, minFocusDistanceDiopters: 0, tapToFocus: false, zoom: { available: false, min: 1, max: 1, type: 'sensor' } }
        ]
      }));
      if (message.type === 'camera-command') socket.send(JSON.stringify({
        type: 'camera-result', commandId: message.commandId, control: message.control,
        status: message.control === 'tap-focus' ? 'accepted' : 'applied',
        applied: message.control === 'tap-focus' ? { x: 0.5, y: 0.5, state: 'focused' } : message.value ?? 'focused',
        confirmed: message.control !== 'tap-focus'
      }));
    });
    await once(socket, 'open');
    socket.send(JSON.stringify({ type: 'camera-capabilities', selectedCamera: 'back-0', cameras: [
      { id: 'back-0', facing: 'back', focalLengthsMm: [4.2], physicalLenses: [], physicalLensSelectionAvailable: false, autofocus: true, focusLock: true, manualFocus: true, minFocusDistanceDiopters: 8, tapToFocus: true, zoom: { available: true, min: 1, max: 4, type: 'sensor' } },
      { id: 'front-0', facing: 'front', focalLengthsMm: [2.8], physicalLenses: [], physicalLensSelectionAvailable: false, autofocus: false, focusLock: false, manualFocus: false, minFocusDistanceDiopters: 0, tapToFocus: false, zoom: { available: false, min: 1, max: 1, type: 'sensor' } }
    ] }));
    return socket;
  };
  const waitMessage = (id, type) => new Promise(resolve => {
    const match = received.get(id).find(message => message.type === type && !message.__consumed);
    if (match) { match.__consumed = true; resolve(match); return; }
    const key = `${id}:${type}`;
    pending.set(key, [...(pending.get(key) ?? []), resolve]);
  });
  try {
    await studio.goto(base);
    for (const id of ids) {
      await studio.locator('#phoneId').fill(id);
      await studio.locator('#addFeed').click();
      await connectFakePhone(id);
      await studio.waitForFunction(id => document.querySelector(`[data-phone-id="${id}"] [aria-label^="Select camera"]`).options.length === 2, id);
    }

    const first = studio.locator(`[data-phone-id="${ids[0]}"]`);
    const second = studio.locator(`[data-phone-id="${ids[1]}"]`);
    assert.equal(await first.locator('[aria-label^="Select camera"]').isEnabled(), true);
    assert.equal(await second.locator('[aria-label^="Select camera"]').isEnabled(), false);
    await first.locator('[aria-label^="Select camera"]').selectOption('front-0');
    assert.equal((await waitMessage(ids[0], 'camera-command')).control, 'camera');
    await studio.waitForFunction(id => /camera applied/.test(document.querySelector(`[data-phone-id="${id}"] .camera-result`).textContent), ids[0]);
    assert.match(await first.locator('.camera-result').textContent(), /camera applied · front-0/);
    assert.doesNotMatch(await first.locator('.camera-result').textContent(), /adjusted/);
    assert.equal(received.get(ids[1]).some(message => message.type === 'camera-command'), false);
    await second.locator('button[aria-label^="Make Target"]').click();
    assert.equal(await second.locator('[aria-label^="Select camera"]').isEnabled(), true);
    await second.locator('input[type=range]').first().evaluate(input => { input.value = '2.5'; input.dispatchEvent(new Event('change', { bubbles: true })); });
    const zoom = await waitMessage(ids[1], 'camera-command');
    assert.equal(zoom.control, 'zoom');
    assert.equal(zoom.value, 2.5);
    assert.equal(received.get(ids[0]).filter(message => message.type === 'camera-command').length, 1);
    await second.locator('.camera-result').waitFor({ state: 'visible' });
    await studio.waitForFunction(id => /applied/.test(document.querySelector(`[data-phone-id="${id}"] .camera-result`).textContent), ids[1]);
    assert.match(await second.locator('.camera-result').textContent(), /applied/);
    await second.locator('video').click({ position: { x: 20, y: 20 } });
    assert.equal((await waitMessage(ids[1], 'camera-command')).control, 'tap-focus');
    await studio.waitForFunction(id => /tap-focus accepted.*reported/.test(document.querySelector(`[data-phone-id="${id}"] .camera-result`).textContent), ids[1]);
    assert.match(await second.locator('.camera-result').textContent(), /reported \{"x":0\.5,"y":0\.5,"state":"focused"\}/);
    assert.doesNotMatch(await second.locator('.camera-result').textContent(), /\[object Object\]/);
  } finally {
    await studio.close();
    phones.forEach(phone => phone.close());
  }
});

test('Target exposure and white-balance commands leave both live synthetic feeds advancing', async () => {
  const ids = [`exposure-a-${Date.now()}`, `exposure-b-${Date.now()}`];
  const studio = await browser.newPage();
  const phones = [];
  try {
    await studio.goto(base);
    for (const id of ids) {
      await studio.locator('#phoneId').fill(id);
      await studio.locator('#addFeed').click();
      const phone = await browser.newPage(); phones.push(phone);
      await phone.goto(base);
      await phone.evaluate(async id => {
        const socket = new WebSocket(`${location.origin.replace('http', 'ws')}/?role=phone&id=${id}`);
        const peer = new RTCPeerConnection({ iceServers: [] });
        const canvas = document.createElement('canvas'); canvas.width = 160; canvas.height = 90;
        const context = canvas.getContext('2d'); let frame = 0;
        window.frameTimer = setInterval(() => { context.fillStyle = frame++ % 2 ? '#fc0' : '#39f'; context.fillRect(0, 0, 160, 90); }, 40);
        const track = canvas.captureStream(24).getVideoTracks()[0];
        peer.addTrack(track, new MediaStream([track]));
        peer.onicecandidate = ({ candidate }) => candidate && socket.send(JSON.stringify({ type: 'ice', viewer: 'studio', candidate }));
        socket.onmessage = async ({ data }) => {
          const message = JSON.parse(data);
          if (message.type === 'viewer-ready') {
            const offer = await peer.createOffer(); await peer.setLocalDescription(offer);
            socket.send(JSON.stringify({ type: 'offer', viewer: 'studio', sdp: offer.sdp }));
          } else if (message.type === 'answer') await peer.setRemoteDescription(message);
          else if (message.type === 'ice') await peer.addIceCandidate(message.candidate);
          else if (message.type === 'camera-capabilities-request') socket.send(JSON.stringify({
            type: 'camera-capabilities', selectedCamera: 'back', cameras: [{
              id: 'back', facing: 'back', autofocus: true, focusLock: true, manualFocus: true,
              zoom: { available: false, min: 1, max: 1, type: 'sensor' },
              exposure: { auto: true, manual: true, isoMin: 50, isoMax: 800, exposureTimeMinNs: 100000, exposureTimeMaxNs: 30000000 },
              whiteBalance: { auto: true, manual: true, temperatureMin: 2000, temperatureMax: 9000 }
            }]
          }));
          else if (message.type === 'camera-command') {
            window.commands = [...(window.commands ?? []), message];
            const result = { type: 'camera-result', commandId: message.commandId, control: message.control };
            if (message.control === 'manual-white-balance') Object.assign(result, { status: 'applied', confirmed: false });
            else if (message.control === 'auto-exposure') Object.assign(result, { status: 'failed', reason: 'exposure mode could not be changed' });
            else Object.assign(result, { status: 'applied', confirmed: true, applied: { iso: 250, exposureTimeNs: 12000000 } });
            socket.send(JSON.stringify(result));
          }
        };
        window.testPhone = { socket, peer, track };
        await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = reject; });
        socket.send(JSON.stringify({ type: 'camera-capabilities', selectedCamera: 'back', cameras: [{
          id: 'back', facing: 'back', autofocus: true, focusLock: true, manualFocus: true,
          zoom: { available: false, min: 1, max: 1, type: 'sensor' },
          exposure: { auto: true, manual: true, isoMin: 50, isoMax: 800, exposureTimeMinNs: 100000, exposureTimeMaxNs: 30000000 },
          whiteBalance: { auto: true, manual: true, temperatureMin: 2000, temperatureMax: 9000 }
        }] }));
      }, id);
      await studio.waitForFunction(id => document.querySelector(`[data-phone-id="${id}"] video`)?.videoWidth === 160, id, { timeout: 10000 });
    }

    const firstVideo = studio.locator(`[data-phone-id="${ids[0]}"] video`);
    const secondVideo = studio.locator(`[data-phone-id="${ids[1]}"] video`);
    const initialTimes = await Promise.all([firstVideo, secondVideo].map(video => video.evaluate(element => element.currentTime)));
    const firstFeed = studio.locator(`[data-phone-id="${ids[0]}"]`);
    const secondFeed = studio.locator(`[data-phone-id="${ids[1]}"]`);
    await firstFeed.locator('input[type=range]').nth(2).evaluate(input => { input.value = '200'; input.dispatchEvent(new Event('change', { bubbles: true })); });
    await firstFeed.locator('.camera-result').waitFor({ state: 'visible' });
    await studio.waitForFunction(id => /adjusted.*250/.test(document.querySelector(`[data-phone-id="${id}"] .camera-result`).textContent), ids[0]);
    await firstFeed.locator('input[type=range]').nth(4).evaluate(input => { input.value = '5000'; input.dispatchEvent(new Event('change', { bubbles: true })); });
    await phones[0].waitForFunction(() => window.commands?.length === 2, null, { timeout: 5000 });
    await studio.waitForFunction(id => /unconfirmed/.test(document.querySelector(`[data-phone-id="${id}"] .camera-result`).textContent), ids[0]);
    await secondFeed.locator('button[aria-label^="Make Target phone"]').click();
    await secondFeed.locator('button').filter({ hasText: 'Auto exposure' }).click();
    await phones[1].waitForFunction(() => window.commands?.length === 1, null, { timeout: 5000 });
    await studio.waitForFunction(id => /failed: exposure mode could not be changed/.test(document.querySelector(`[data-phone-id="${id}"] .camera-result`).textContent), ids[1]);
    const commandsSeen = await Promise.all(phones.map(phone => phone.evaluate(() => window.commands ?? [])));
    assert.deepEqual(commandsSeen[0].map(command => command.control), ['manual-exposure', 'manual-white-balance']);
    assert.deepEqual(commandsSeen[1].map(command => command.control), ['auto-exposure']);
    assert.deepEqual(commandsSeen[0][0].value, { iso: 200, exposureTimeNs: 10000000 });
    await Promise.all([firstVideo, secondVideo].map((video, index) => video.evaluate(async (element, start) => {
      await new Promise((resolve, reject) => {
        const timer = setTimeout(() => reject(new Error('video did not continue after camera control')), 5000);
        const poll = () => element.currentTime > start + 0.4 ? (clearTimeout(timer), resolve()) : requestAnimationFrame(poll);
        poll();
      });
    }, initialTimes[index])));
  } finally {
    await Promise.all(phones.map(phone => phone.evaluate(() => { clearInterval(window.frameTimer); window.testPhone?.track.stop(); window.testPhone?.socket.close(); window.testPhone?.peer.close(); }).catch(() => {})));
    await Promise.all([studio, ...phones].map(page => page.close()));
  }
});

test('Studio exposes only advertised stream profiles and reports profile command outcomes', async () => {
  const id = `profiles-${Date.now()}`;
  const studio = await browser.newPage();
  const phone = new WebSocket(`${base.replace('http', 'ws')}/?role=phone&id=${id}`);
  const received = [];
  let profileRequests = 0;
  phone.on('message', raw => {
    const message = JSON.parse(raw.toString());
    received.push(message);
    if (message.type === 'camera-capabilities-request') phone.send(JSON.stringify({
      type: 'camera-capabilities', selectedCamera: 'back-0', cameras: [{
        id: 'back-0', facing: 'back', focalLengthsMm: [4.2], physicalLenses: [], physicalLensSelectionAvailable: false,
        autofocus: true, focusLock: true, manualFocus: true, minFocusDistanceDiopters: 8, tapToFocus: true,
        zoom: { available: true, min: 1, max: 4, type: 'sensor' },
        profiles: [
          { id: '1280x720@30', width: 1280, height: 720, fps: 30 },
          { id: '640x480@24', width: 640, height: 480, fps: 24 },
          { id: '320x240@15', width: 320, height: 240, fps: 15 }
        ],
        activeProfile: '1280x720@30'
      }]
    }));
    if (message.type === 'camera-command' && message.control === 'profile') {
      const adjusted = profileRequests++ > 0;
      const selectedProfile = message.value;
      const capture = selectedProfile === '640x480@24' ? { width: 640, height: 480, fps: 24 } : { width: 320, height: 240, fps: 15 };
      const encoded = adjusted ? { width: 160, height: 120, fps: 8 } : { width: 640, height: 480, fps: 24 };
      phone.send(JSON.stringify({
        type: 'camera-result', commandId: message.commandId, control: 'profile', status: adjusted ? 'adjusted' : 'applied',
        applied: { capture: selectedProfile, captureMeasured: capture, encoded }, confirmed: true
      }));
      phone.send(JSON.stringify({ type: 'video-metadata', capture, encoded }));
    }
  });
  await once(phone, 'open');
  try {
    await studio.goto(base);
    await studio.locator('#phoneId').fill(id);
    await studio.locator('#addFeed').click();
    await studio.waitForFunction(id => document.querySelector(`[data-phone-id="${id}"] .profile-select`)?.options.length === 3, id);
    const card = studio.locator(`[data-phone-id="${id}"]`);
    assert.equal(await card.locator('.profile-select').isEnabled(), true);
    await card.locator('.profile-select').selectOption('640x480@24');
    await new Promise(resolve => setTimeout(resolve, 250));
    assert.equal(received.some(message => message.type === 'camera-command' && message.control === 'profile' && message.value === '640x480@24'), true);
    await studio.waitForFunction(() => document.querySelector('.camera-result').textContent.length > 0 && !document.querySelector('.camera-result').textContent.startsWith('Applying'), null, { timeout: 3000 });
    assert.match(await card.locator('.camera-result').textContent(), /profile.*applied/);
    assert.match(await card.locator('.camera-result').textContent(), /capture 640×480 @ 24 fps; encoded 640×480 @ 24 fps/);
    assert.equal(await card.locator('.profile-select').inputValue(), '640x480@24');
    await studio.waitForFunction(id => /Encoded: 640×480 @ 24 fps/.test(document.querySelector(`[data-phone-id="${id}"] .video-metadata`).textContent), id);

    await card.locator('.profile-select').selectOption('320x240@15');
    await new Promise(resolve => setTimeout(resolve, 250));
    await studio.waitForFunction(() => /profile.*adjusted/.test(document.querySelector('.camera-result').textContent));
    assert.match(await card.locator('.camera-result').textContent(), /encoded 160×120 @ 8 fps/);
    assert.equal(await card.locator('.profile-select').inputValue(), '320x240@15');
    await studio.waitForFunction(id => /Encoded: 160×120 @ 8 fps/.test(document.querySelector(`[data-phone-id="${id}"] .video-metadata`).textContent), id);
  } finally {
    await studio.close();
    phone.close();
  }
});

test('synthetic browser video reaches Studio and OBS over WebRTC', async () => {
  const id = `media-${Date.now()}`;
  const studio = await browser.newPage();
  const obs = await browser.newPage();
  const phone = await browser.newPage();
  try {
    await studio.goto(base);
    await studio.locator('#phoneId').fill(id);
    await studio.locator('#addFeed').click();
    await obs.goto(`${base}/obs?id=${id}`);
    await phone.goto(base);

    await phone.evaluate(async ({ id }) => {
      const socket = new WebSocket(`${location.origin.replace('http', 'ws')}/?role=phone&id=${id}`);
      const peers = new Map();
      const canvas = document.createElement('canvas');
      canvas.width = 160;
      canvas.height = 90;
      const context = canvas.getContext('2d');
      let frame = 0;
      window.frameTimer = setInterval(() => {
        context.fillStyle = frame++ % 2 ? '#ff0000' : '#00ff00';
        context.fillRect(0, 0, canvas.width, canvas.height);
      }, 50);
      const track = canvas.captureStream(20).getVideoTracks()[0];
      track.enabled = false;
      socket.onmessage = async ({ data }) => {
        const message = JSON.parse(data);
        if (message.type === 'viewer-ready') {
          const peer = new RTCPeerConnection({ iceServers: [] });
          peers.set(message.viewer, peer);
          peer.addTrack(track, new MediaStream([track]));
          peer.onicecandidate = ({ candidate }) => candidate && socket.send(JSON.stringify({ type: 'ice', viewer: message.viewer, candidate }));
          const offer = await peer.createOffer();
          await peer.setLocalDescription(offer);
          socket.send(JSON.stringify({ type: 'offer', viewer: message.viewer, sdp: offer.sdp }));
        } else if (message.type === 'answer') {
          await peers.get(message.viewer)?.setRemoteDescription(message);
        } else if (message.type === 'ice') {
          await peers.get(message.viewer)?.addIceCandidate(message.candidate);
        }
      };
      window.testMedia = { socket, peers, track };
      await new Promise((resolve, reject) => {
        socket.onopen = resolve;
        socket.onerror = reject;
      });
    }, { id });

    await studio.waitForFunction(id => document.querySelector(`[data-phone-id="${id}"] .status`)?.textContent === 'Connected · waiting for video', id, { timeout: 5000 });
    assert.notEqual(await studio.locator(`[data-phone-id="${id}"] .status`).textContent(), 'Connected · receiving video');
    await phone.evaluate(() => { window.testMedia.track.enabled = true; });

    for (const page of [studio, obs]) {
      await page.waitForFunction(() => {
        const video = document.querySelector('video');
        return video.videoWidth === 160 && video.videoHeight === 90 && video.currentTime > 0.5;
      }, null, { timeout: 15000 });
    }
    const dimensions = await Promise.all([studio, obs].map(page => page.locator('video').evaluate(video => [video.videoWidth, video.videoHeight])));
    assert.deepEqual(dimensions, [[160, 90], [160, 90]]);
    const quality = studio.locator(`[data-phone-id="${id}"] .feed-quality`);
    await quality.waitFor({ state: 'visible' });
    await studio.waitForFunction(id => {
      const text = document.querySelector(`[data-phone-id="${id}"] .feed-quality`)?.textContent ?? '';
      return /Bitrate: [1-9]/.test(text) && /Frame rate: [1-9]/.test(text);
    }, id, { timeout: 10000 });
    const qualityText = await quality.textContent();
    assert.match(qualityText, /Latency: Not established/);
    assert.match(qualityText, /Resolution: 160 × 90/);
    assert.match(qualityText, /Frame rate: \d+ fps/);
    assert.match(qualityText, /Bitrate: \d+(\.\d+)? kbps/);
    assert.match(qualityText, /Dropped frames: \d+/);
  } finally {
    await phone.evaluate(() => { clearInterval(window.frameTimer); window.testMedia?.track.stop(); window.testMedia?.socket.close(); for (const peer of window.testMedia?.peers.values() ?? []) peer.close(); }).catch(() => {});
    await Promise.all([studio.close(), obs.close(), phone.close()]);
  }
});

test('an interrupted phone feed stays identifiable and recovers without stopping another feed', async () => {
  const ids = [`recover-a-${Date.now()}`, `recover-b-${Date.now()}`];
  const studio = await browser.newPage();
  const phones = [];
  const receivers = [];
  async function startPhone(id, color) {
    const phone = await browser.newPage();
    phones.push(phone);
    await phone.goto(base);
    await phone.evaluate(async ({ id, color }) => {
      const socket = new WebSocket(`${location.origin.replace('http', 'ws')}/?role=phone&id=${id}`);
      const peers = new Map();
      window.videoReceipts = [];
      const canvas = document.createElement('canvas');
      canvas.width = 160;
      canvas.height = 90;
      const context = canvas.getContext('2d');
      window.frameTimer = setInterval(() => { context.fillStyle = color; context.fillRect(0, 0, 160, 90); }, 50);
      const track = canvas.captureStream(20).getVideoTracks()[0];
      socket.onmessage = async ({ data }) => {
        const message = JSON.parse(data);
        if (message.type === 'viewer-ready') {
          peers.get(message.viewer)?.close();
          const peer = new RTCPeerConnection({ iceServers: [] });
          peers.set(message.viewer, peer);
          peer.addTrack(track, new MediaStream([track]));
          peer.onicecandidate = ({ candidate }) => candidate && socket.send(JSON.stringify({ type: 'ice', viewer: message.viewer, candidate }));
          const offer = await peer.createOffer();
          await peer.setLocalDescription(offer);
          socket.send(JSON.stringify({ type: 'offer', viewer: message.viewer, sdp: offer.sdp }));
        } else if (message.type === 'answer') await peers.get(message.viewer)?.setRemoteDescription(message);
        else if (message.type === 'ice') await peers.get(message.viewer)?.addIceCandidate(message.candidate);
        else if (message.type === 'video-received') window.videoReceipts.push(message);
      };
      window.testMedia = { socket, peers };
      await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = reject; });
    }, { id, color });
    return phone;
  }
  try {
    await studio.goto(base);
    for (const [index, id] of ids.entries()) {
      await studio.locator('#phoneId').fill(id);
      await studio.locator('#addFeed').click();
      await startPhone(id, index ? '#0000ff' : '#ff0000');
      const obs = await browser.newPage();
      receivers.push(obs);
      await obs.goto(`${base}/obs?id=${id}`);
    }
    await Promise.all(ids.flatMap((id, index) => [
      studio.locator(`[data-phone-id="${id}"] video`).waitFor({ state: 'attached' }),
      receivers[index].waitForFunction(() => document.querySelector('video').videoWidth === 160, null, { timeout: 15000 })
    ]));
    await phones[1].waitForFunction(() => window.videoReceipts.some(receipt => receipt.viewer === 'obs' && receipt.width > 0 && receipt.height > 0 && receipt.mediaTime > 0));
    const stableBefore = await studio.locator(`[data-phone-id="${ids[1]}"] video`).evaluate(video => video.currentTime);
    await phones[0].evaluate(() => window.testMedia.socket.close());
    await studio.waitForFunction(id => document.querySelector(`[data-phone-id="${id}"] .status`).textContent === 'Offline', ids[0]);
    assert.equal(await receivers[0].locator('#offline').isVisible(), true);
    assert.match(await studio.locator(`[data-phone-id="${ids[0]}"] .obs-url`).textContent(), new RegExp(ids[0]));
    await studio.waitForFunction(({ id, start }) => document.querySelector(`[data-phone-id="${id}"] video`).currentTime > start + 0.5, { id: ids[1], start: stableBefore });

    const recoveredPhone = await startPhone(ids[0], '#ff0000');
    await receivers[0].waitForFunction(() => document.querySelector('video').videoWidth === 160 && document.querySelector('video').currentTime > 0.5, null, { timeout: 15000 });
    await recoveredPhone.waitForFunction(() => window.videoReceipts.some(receipt => receipt.viewer === 'obs' && receipt.width > 0 && receipt.height > 0 && receipt.mediaTime > 0));
    const receipt = await recoveredPhone.evaluate(() => window.videoReceipts.find(item => item.viewer === 'obs'));
    assert.ok(receipt.width > 0 && receipt.height > 0 && receipt.mediaTime > 0, 'OBS recovery acknowledgement must follow a decoded video frame');
    await studio.waitForFunction(id => document.querySelector(`[data-phone-id="${id}"] .status`).textContent === 'Connected · receiving video', ids[0]);
    assert.equal(await receivers[0].locator('#offline').isVisible(), false);
    assert.ok(await studio.locator(`[data-phone-id="${ids[1]}"] video`).evaluate(video => video.currentTime) > stableBefore);
  } finally {
    await Promise.all(phones.map(phone => phone.evaluate(() => { clearInterval(window.frameTimer); window.testMedia?.socket.close(); for (const peer of window.testMedia?.peers.values() ?? []) peer.close(); }).catch(() => {})));
    await Promise.all([studio.close(), ...phones.map(phone => phone.close()), ...receivers.map(page => page.close())]);
  }
});

test('Studio provisions OBS connection details and a stable source for each phone', async () => {
  const studio = await browser.newPage();
  const id = `tally-${Date.now()}`;
  const phone = new WebSocket(`${base.replace('http', 'ws')}/?role=phone&id=${id}`);
  const received = [];
  phone.on('message', raw => received.push(JSON.parse(raw.toString())));
  try {
    await once(phone, 'open');
    await studio.goto(base);
    await studio.locator('#obsAddress').fill('ws://192.168.1.9:4455');
    await studio.locator('#obsPassword').fill('secret');
    await studio.locator('#phoneId').fill(id);
    await studio.locator('#addFeed').click();
    await studio.locator(`[data-phone-id="${id}"] [aria-label="OBS source for ${id}"]`).fill('RelayCam tally-1');
    await studio.locator('#saveObsSettings').click();
    await studio.locator(`[data-phone-id="${id}"] [aria-label="Send OBS settings to phone ${id}"]`).click();
    await studio.waitForTimeout(50);
    assert.deepEqual(received.find(message => message.type === 'obs-config'), {
      type: 'obs-config', id, address: 'ws://192.168.1.9:4455', password: 'secret', sourceName: 'RelayCam tally-1'
    });
    assert.equal(await studio.evaluate(() => localStorage.getItem('relaycam.obs.address')), 'ws://192.168.1.9:4455');
  } finally { phone.close(); await studio.close(); }
});

test('focus peaking follows current Studio preview frames without changing OBS video', async () => {
  const id = `peaking-${Date.now()}`;
  const studio = await browser.newPage();
  const obs = await browser.newPage();
  try {
    await studio.goto(base);
    await studio.locator('#phoneId').fill(id);
    await studio.locator('#addFeed').click();
    const preview = studio.locator(`[data-phone-id="${id}"] video`);
    await preview.evaluate(video => {
      const source = document.createElement('canvas');
      source.width = 160;
      source.height = 90;
      const context = source.getContext('2d');
      context.fillStyle = '#000';
      context.fillRect(0, 0, 80, 90);
      context.fillStyle = '#fff';
      context.fillRect(80, 0, 80, 90);
      video.srcObject = source.captureStream(10);
      window.peakingTrack = video.srcObject.getVideoTracks()[0];
    });
    await obs.goto(`${base}/obs?id=${id}`);
    await obs.locator('video').evaluate(video => {
      const source = document.createElement('canvas');
      source.width = 160;
      source.height = 90;
      const context = source.getContext('2d');
      context.fillStyle = '#000';
      context.fillRect(0, 0, 80, 90);
      context.fillStyle = '#fff';
      context.fillRect(80, 0, 80, 90);
      video.srcObject = source.captureStream(10);
    });
    await obs.waitForFunction(() => document.querySelector('video').currentTime > 0.2);

    const card = studio.locator(`[data-phone-id="${id}"]`);
    const toggle = card.getByRole('button', { name: 'Enable focus peaking' });
    await toggle.click();
    await studio.waitForFunction(id => {
      const overlay = document.querySelector(`[data-phone-id="${id}"] .focus-peaking`);
      return overlay && overlay.dataset.state === 'current' && overlay.dataset.edgePixels !== '0';
    }, id);
    assert.equal(await card.locator('.focus-peaking').isVisible(), true);
    const overlayPixel = await card.locator('.focus-peaking').evaluate(canvas => [...canvas.getContext('2d').getImageData(79, 45, 1, 1).data]);
    const receivedPixel = await obs.locator('video').evaluate(video => {
      const sample = document.createElement('canvas');
      sample.width = sample.height = 1;
      const context = sample.getContext('2d');
      context.drawImage(video, 80, 45, 1, 1, 0, 0, 1, 1);
      return [...context.getImageData(0, 0, 1, 1).data];
    });
    assert.ok(overlayPixel[1] > overlayPixel[0] && overlayPixel[3] > 0, 'Studio should show a green edge overlay');
    assert.ok(receivedPixel[0] > 240 && receivedPixel[1] > 240 && receivedPixel[2] > 240, 'the received video should remain white at the edge');
    await card.getByRole('button', { name: 'Disable focus peaking' }).click();
    assert.equal(await card.locator('.focus-peaking').isVisible(), false);
    assert.equal(await obs.locator('canvas, .focus-peaking').count(), 0);
    await card.getByRole('button', { name: 'Enable focus peaking' }).click();
    await studio.evaluate(() => window.peakingTrack.stop());
    await card.getByRole('status').filter({ hasText: 'Focus peaking paused: preview frames are not current.' }).waitFor({ state: 'visible', timeout: 3000 });
    assert.equal(await card.locator('.focus-peaking').isVisible(), false);
  } finally {
    await Promise.all([studio.close(), obs.close()]);
  }
});
