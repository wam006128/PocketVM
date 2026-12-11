#!/usr/bin/env node
/**
 * Run the BlissOS 16.9.7 FOSS synthetic fixture in standalone Windows QEMU/WHPX.
 * The ASCII runtime contains kernel/initrd.img from bliss.iso, a disposable
 * 8 GiB ext4 data.raw and a read-only ext4 transfer.raw containing
 * pocketvm.apk and pocketvm.zip. Optional read-only apk.raw replaces the APK.
 * Optional data-overlay.qcow2 uses data.raw as a read-only backing file.
 * Optional evidence.raw is a small writable ext4 disk for Android screenshots.
 * Write the files to data.raw's media/0/Download in the early debug shell,
 * owned by UID/GID 1023 and mode 0644. Then use serial-ready and debug-exit.
 * Once `getprop sys.boot_completed` returns 1, the synthetic guest can install
 * the APK from Download and use Android `input touchscreen tap` for UI tests.
 */

import { spawn } from 'node:child_process';
import { randomUUID } from 'node:crypto';
import {
  appendFileSync, copyFileSync, existsSync, mkdirSync, readFileSync, readdirSync,
  renameSync, unlinkSync, writeFileSync,
} from 'node:fs';
import { createConnection } from 'node:net';
import { basename, dirname, join, resolve } from 'node:path';
import { createInterface } from 'node:readline';
import { setTimeout as delay } from 'node:timers/promises';

const qemu = resolve('.local/desktop-bliss-qemu/qemu-system-x86_64.exe');
const share = resolve(dirname(qemu), 'share');

async function connectPipe(name, child) {
  const path = '\\\\.\\pipe\\' + name;
  const until = Date.now() + 15000;
  while (child.exitCode === null && Date.now() < until) {
    try {
      return await new Promise((resolvePipe, reject) => {
        const socket = createConnection(path);
        socket.once('error', reject);
        socket.once('connect', () => resolvePipe(socket));
      });
    } catch {
      await delay(100);
    }
  }
  throw new Error(`QEMU private pipe unavailable: ${name}`);
}

function qmpProtocol(socket) {
  const listeners = new Map();
  let ready;
  const greeting = new Promise((resolveGreeting) => { ready = resolveGreeting; });
  createInterface(socket).on('line', (line) => {
    const response = JSON.parse(line);
    if (response.QMP) ready(response.QMP);
    listeners.get(response.id)?.(response);
  });
  function call(name, args = {}) {
    const id = randomUUID();
    return new Promise((complete, reject) => {
      const timer = setTimeout(() => {
        listeners.delete(id);
        reject(new Error(`QMP ${name} did not respond`));
      }, 20000);
      listeners.set(id, (response) => {
        clearTimeout(timer);
        listeners.delete(id);
        if (response.error) reject(new Error(response.error.desc));
        else complete(response.return);
      });
      socket.write(JSON.stringify({ execute: name, arguments: args, id }) + '\n');
    });
  }
  return { greeting, call };
}

function serialShell(socket, log) {
  let buffer = '';
  let active;
  socket.setEncoding('utf8');
  socket.on('data', (chunk) => {
    appendFileSync(log, chunk);
    if (!active) return;
    buffer += chunk;
    const start = buffer.indexOf(`\nPVM_START_${active.id}`);
    const begin = start >= 0 ? buffer.indexOf('\n', start + 1) : -1;
    const endMarker = `\nPVM_END_${active.id} `;
    const end = begin >= 0 ? buffer.indexOf(endMarker, begin) : -1;
    const finish = end >= 0 ? buffer.indexOf('\n', end + endMarker.length) : -1;
    if (finish >= 0) {
      active.complete({
        status: Number(buffer.slice(end + endMarker.length, finish).trim()),
        output: buffer.slice(begin + 1, end).trim(),
      });
    }
  });
  return async function command(text, timeout) {
    const id = randomUUID();
    const quoted = `'${text.replaceAll("'", "'\"'\"'")}'`;
    try {
      return await new Promise((complete, reject) => {
        const timer = setTimeout(() => reject(new Error('Guest serial command timed out')), timeout);
        active = { id, complete: (result) => { clearTimeout(timer); complete(result); } };
        socket.write(
          `printf '\\nPVM_START_%s\\n' ${id}; sh -c ${quoted}; printf '\\nPVM_END_%s %s\\n' ${id} "$?"\r`,
        );
      });
    } finally {
      active = undefined;
      buffer = '';
    }
  };
}

async function sendKeys(call, text) {
  const punctuation = {
    ' ': 'spc', '/': 'slash', '-': 'minus', '.': 'dot', '=': 'equal',
    '<': ['shift', 'comma'], '>': ['shift', 'dot'], '&': ['shift', '7'],
    ':': ['shift', 'semicolon'], ';': 'semicolon', '_': ['shift', 'minus'],
    '+': ['shift', 'equal'], "'": 'apostrophe', '"': ['shift', 'apostrophe'],
  };
  for (const character of text) {
    let key = punctuation[character];
    if (/^[a-z0-9]$/.test(character)) key = character;
    if (/^[A-Z]$/.test(character)) key = ['shift', character.toLowerCase()];
    if (!key) throw new Error(`Unsupported test keyboard character: ${character}`);
    const keys = (Array.isArray(key) ? key : [key]).map((data) => ({ type: 'qcode', data }));
    await call('send-key', { keys, 'hold-time': 20 });
    await delay(30);
  }
  await call('send-key', { keys: [{ type: 'qcode', data: 'ret' }] });
}

async function launch(output, runtime, mode = 'boot') {
  if (/[^ -~]|,/.test(runtime)) throw new Error('A private ASCII runtime path is required.');
  mkdirSync(output);
  const requests = join(output, 'requests');
  const responses = join(output, 'responses');
  mkdirSync(requests);
  mkdirSync(responses);
  const pipe = 'pvm-bliss-' + randomUUID();
  const args = [
    '-no-user-config', '-nodefaults', '-accel', 'whpx', '-machine', 'q35',
    '-cpu', 'Nehalem',
    '-smp', '6', '-m', mode === 'smoke' ? '512' : '6144', '-nic', 'none',
    '-display', 'none', '-monitor', 'none', '-S', '-no-reboot',
    '-qmp', `pipe:${pipe}-qmp`, '-serial', `pipe:${pipe}-uart`,
  ];
  if (mode !== 'smoke') {
    for (const file of ['kernel', 'initrd.img', 'bliss.iso', 'data.raw', 'transfer.raw']) {
      if (!existsSync(join(runtime, file))) throw new Error(`Missing test fixture ${file}`);
    }
    const cmdline = existsSync(join(runtime, 'cmdline.txt'))
      ? readFileSync(join(runtime, 'cmdline.txt'), 'utf8').trim()
      : 'root=/dev/ram0 SRC= DATA=/dev/vda console=tty0 console=ttyS0,115200 '
      + 'androidboot.console=ttyS0 androidboot.serialconsole=1 DEBUG=1 '
      + 'HWC=drm_minigbm_celadon GRALLOC=minigbm mem_sleep_default=s2idle no_console_suspend '
      + 'SET_SCREEN_OFF_TIMEOUT=2147483647 SET_POWER_ALWAYS_ON=true';
    let userdata = existsSync(join(runtime, 'data-overlay.qcow2'))
      ? 'file=data-overlay.qcow2,format=qcow2' : 'file=data.raw,format=raw';
    if (mode === 'fresh-upgrade') {
      // Preserve the known-good 0.2 import and start with a clean, disposable write layer.
      userdata = 'file=data.raw,format=raw,snapshot=on';
    }
    args.push(
      '-kernel', 'kernel', '-initrd', 'initrd.img', '-append', cmdline,
      '-device', 'virtio-vga,xres=960,yres=720',
      '-device', 'virtio-keyboard-pci', '-device', 'virtio-tablet-pci',
      '-device', 'pcie-root-port,id=upgrade-port,chassis=1',
      '-drive', `${userdata},if=none,id=userdata`,
      '-device', 'virtio-blk-pci,drive=userdata',
      '-drive', 'file=transfer.raw,format=raw,if=none,readonly=on,id=transfer',
      '-device', 'virtio-blk-pci,drive=transfer',
      '-drive', 'file=bliss.iso,format=raw,if=none,media=cdrom,readonly=on,id=disc',
      '-device', 'ide-cd,drive=disc,bus=ide.2',
    );
    if (existsSync(join(runtime, 'apk.raw'))) {
      args.push('-drive', 'file=apk.raw,format=raw,if=none,readonly=on,id=apk',
        '-device', 'virtio-blk-pci,drive=apk');
    }
    if (existsSync(join(runtime, 'evidence.raw'))) {
      args.push('-drive', 'file=evidence.raw,format=raw,if=none,id=evidence',
        '-device', 'virtio-blk-pci,drive=evidence');
    }
  }
  const sharePath = join(runtime, 'firmware');
  args.push('-L', existsSync(sharePath) ? sharePath : share);
  const child = spawn(qemu, args, { cwd: runtime, windowsHide: true });
  const log = join(output, 'qemu.log');
  child.stdout.on('data', (chunk) => appendFileSync(log, chunk));
  child.stderr.on('data', (chunk) => appendFileSync(log, chunk));
  child.on('error', (error) => appendFileSync(log, `${error.message}\n`));
  let qmpSocket;
  let uart;
  try {
    [qmpSocket, uart] = await Promise.all([
      connectPipe(pipe + '-qmp', child), connectPipe(pipe + '-uart', child),
    ]);
    const { greeting, call } = qmpProtocol(qmpSocket);
    const command = serialShell(uart, join(output, 'serial.log'));
    await Promise.race([greeting, delay(10000).then(() => { throw new Error('Missing QMP greeting'); })]);
    await call('qmp_capabilities');
    if (mode === 'smoke') {
      console.log('Standalone QEMU WHPX QMP', await call('query-status'));
      return;
    }
    await call('cont');
    console.log('Standalone WHPX guest started', await call('query-status'));
    const until = Date.now() + 45 * 60 * 1000;
    while (child.exitCode === null && Date.now() < until) {
      const name = readdirSync(requests).find((file) => /^[a-f0-9-]+\.json$/.test(file));
      if (!name) {
        await delay(200);
        continue;
      }
      const file = join(requests, name);
      const request = JSON.parse(readFileSync(file, 'utf8'));
      unlinkSync(file);
      if (Date.now() >= request.expires) continue;
      let result;
      try {
        if (request.action === 'console') {
          result = await command(request.value, request.expires - Date.now());
        } else if (request.action === 'serial-ready') {
          result = await command(
            'if test -w /sys/power/wake_lock; then echo pvm-desktop-test >/sys/power/wake_lock; fi; '
            + 'setsid sh -c "sleep 32; exec chroot /android /system/bin/sh -i" '
            + '</dev/ttyS0 >/dev/ttyS0 2>&1 & echo private-fixture-uart-shell-prepared',
            request.expires - Date.now(),
          );
        } else if (request.action === 'upgrade-media') {
          const filename = join(runtime, 'upgrade.raw');
          if (!existsSync(filename)) throw new Error('Missing read-only APK update fixture upgrade.raw');
          await call('blockdev-add', {
            'node-name': 'upgrade-media', driver: 'raw', 'read-only': true,
            file: { driver: 'file', filename, 'read-only': true },
          });
          try {
            await call('device_add', {
              driver: 'virtio-blk-pci', id: 'fixture-upgrade', drive: 'upgrade-media', bus: 'upgrade-port',
            });
          } catch (error) {
            await call('blockdev-del', { 'node-name': 'upgrade-media' });
            throw error;
          }
          result = { status: 0, output: 'Read-only APK update fixture attached' };
        } else if (request.action === 'capture' && basename(request.value) === request.value
                   && /\.(png|ppm)$/.test(request.value)) {
          const capture = join(runtime, request.value);
          await call('screendump', { filename: capture, format: request.value.split('.').at(-1) });
          copyFileSync(capture, join(output, request.value));
          result = { status: 0, output: request.value };
        } else if (request.action === 'key' && /^[a-z0-9_-]+(,[a-z0-9_-]+)*$/.test(request.value)) {
          const keys = request.value.split(',').map((data) => ({ type: 'qcode', data }));
          await call('send-key', { keys });
          result = { status: 0, output: 'Virtual keyboard event sent' };
        } else if (request.action === 'type') {
          await sendKeys(call, request.value);
          result = { status: 0, output: 'Typed through the virtual keyboard' };
        } else if (request.action === 'enter') {
          uart.write('\r');
          result = { status: 0, output: 'Serial Enter sent' };
        } else if (request.action === 'debug-exit') {
          uart.write('exit\r');
          result = { status: 0, output: 'Continued from the BlissOS debug shell' };
        } else if (request.action === 'quit') {
          await call('quit');
          return;
        } else {
          throw new Error('Invalid test action');
        }
      } catch (error) {
        result = { status: 1, output: error.message };
      }
      writeFileSync(join(responses, name), JSON.stringify(result));
    }
  } finally {
    uart?.destroy();
    qmpSocket?.destroy();
    if (child.exitCode === null) child.kill();
  }
}

async function request(output, action, value, seconds) {
  const id = randomUUID();
  const expires = Date.now() + seconds * 1000;
  const path = join(output, 'requests', id);
  const response = join(output, 'responses', `${id}.json`);
  writeFileSync(path, JSON.stringify({ action, value, expires }));
  renameSync(path, path + '.json');
  if (action === 'quit') return 0;
  while (Date.now() < expires + 1000) {
    if (existsSync(response)) {
      try {
        const result = JSON.parse(readFileSync(response, 'utf8'));
        console.log(result.output);
        return result.status;
      } catch (error) {
        if (!(error instanceof SyntaxError)) throw error;
      }
    }
    await delay(250);
  }
  throw new Error('Test broker timed out');
}

const [, , action, output, value, extra] = process.argv;
try {
  if (action === 'launch') await launch(resolve(output), resolve(value), extra);
  else if (['console', 'capture', 'key', 'type', 'enter', 'serial-ready', 'upgrade-media', 'debug-exit', 'quit'].includes(action)) {
    process.exitCode = await request(resolve(output), action, value, Number(extra) || 60);
  } else throw new Error('Usage: <launch|console|capture|key|type|enter|serial-ready|upgrade-media|debug-exit|quit> output [runtime|value]');
} catch (error) {
  console.error(error.message);
  process.exitCode = 1;
}
