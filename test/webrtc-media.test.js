import { after, before, test } from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import { chromium } from 'playwright-core';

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

test('synthetic browser video reaches Studio and OBS over WebRTC', async () => {
  const id = `media-${Date.now()}`;
  const studio = await browser.newPage();
  const obs = await browser.newPage();
  const phone = await browser.newPage();
  try {
    await studio.goto(base);
    await studio.locator('#phoneId').fill(id);
    await studio.locator('#connect').click();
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

    await studio.getByText('Connected · waiting for video').waitFor({ timeout: 5000 });
    assert.notEqual(await studio.locator('#status').textContent(), 'Connected · receiving video');
    await phone.evaluate(() => { window.testMedia.track.enabled = true; });

    for (const page of [studio, obs]) {
      await page.waitForFunction(() => {
        const video = document.querySelector('video');
        return video.videoWidth === 160 && video.videoHeight === 90 && video.currentTime > 0.5;
      }, null, { timeout: 15000 });
    }
    const dimensions = await Promise.all([studio, obs].map(page => page.locator('video').evaluate(video => [video.videoWidth, video.videoHeight])));
    assert.deepEqual(dimensions, [[160, 90], [160, 90]]);
  } finally {
    await phone.evaluate(() => { clearInterval(window.frameTimer); window.testMedia?.track.stop(); window.testMedia?.socket.close(); for (const peer of window.testMedia?.peers.values() ?? []) peer.close(); }).catch(() => {});
    await Promise.all([studio.close(), obs.close(), phone.close()]);
  }
});
