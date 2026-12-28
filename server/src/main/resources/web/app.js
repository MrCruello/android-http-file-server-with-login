'use strict';

// File names come from other people: they are only ever inserted with textContent, never as HTML.
const $ = (id) => document.getElementById(id);
const el = (tag, props = {}, ...children) => {
  const e = Object.assign(document.createElement(tag), props);
  e.append(...children);
  return e;
};

const state = { path: '', items: [], free: 0, selected: new Set(), sort: 'name', desc: false, loads: 0 };
const join = (dir, name) => dir + '/' + name;
const fileUrl = (path, extra = '') => 'api/file?path=' + encodeURIComponent(path) + extra;
const collator = new Intl.Collator(undefined, { numeric: true, sensitivity: 'base' });

// ---- Talking to the server ----

class ApiError extends Error {
  constructor(status, data) {
    super(data.error || 'The server reported an error (' + status + ').');
    this.status = status;
    this.conflicts = data.conflicts;
  }
}

async function request(method, url, body) {
  let res;
  try {
    res = await fetch('api/' + url, {
      method,
      headers: { 'X-File-Server': '1' },
      body: body === undefined ? undefined : JSON.stringify(body),
    });
  } catch {
    throw new Error('Cannot reach the device. Is the server still running?');
  }
  const data = await res.json().catch(() => ({}));
  if (!res.ok) {
    if (res.status === 401 && url !== 'login') showLogin();
    throw new ApiError(res.status, data);
  }
  return data;
}

function formatSize(n) {
  if (n < 1000) return n + ' B';
  const units = ['kB', 'MB', 'GB', 'TB'];
  let i = -1;
  do { n /= 1000; i++; } while (n >= 999.5 && i < units.length - 1);
  return (n < 10 ? n.toFixed(1) : Math.round(n)) + ' ' + units[i];
}

const dateFormat = new Intl.DateTimeFormat(undefined, { dateStyle: 'medium', timeStyle: 'short' });

let toastTimer;
function toast(text) {
  $('toast').textContent = text;
  $('toast').hidden = false;
  clearTimeout(toastTimer);
  toastTimer = setTimeout(() => { $('toast').hidden = true; }, 6000);
}

/** Runs a user action and shows its error, if any. */
async function attempt(action) {
  try {
    return await action();
  } catch (e) {
    toast(e.message);
  }
}

// ---- Login ----

function showLogin() {
  document.querySelectorAll('dialog[open]').forEach((d) => d.close());
  $('main').hidden = true;
  $('login').hidden = false;
  $('login-user').focus();
}

function showMain(user) {
  $('login').hidden = true;
  $('main').hidden = false;
  $('who').textContent = user;
  openHash();
}

$('login').addEventListener('submit', async (e) => {
  e.preventDefault();
  $('login-error').textContent = '';
  try {
    const { user } = await request('POST', 'login', { user: $('login-user').value, password: $('login-password').value });
    $('login-password').value = '';
    showMain(user);
  } catch (err) {
    $('login-error').textContent = err.message;
  }
});

$('logout').addEventListener('click', () => attempt(async () => {
  await request('POST', 'logout');
  state.path = '';
  state.items = [];
  $('rows').replaceChildren();
  history.replaceState(null, '', location.pathname);
  showLogin();
}));

// ---- Folder listing ----

function openHash() {
  let path = '';
  try {
    path = location.hash.slice(1).split('/').map(decodeURIComponent).join('/');
  } catch { /* a broken link opens the home folder */ }
  load(path.replace(/\/+$/, ''));
}
window.addEventListener('hashchange', () => { if (!$('main').hidden) openHash(); });

function go(path) {
  const hash = '#' + path.split('/').map(encodeURIComponent).join('/');
  if (location.hash === hash || (location.hash === '' && hash === '#')) load(path);
  else location.hash = hash;
}

async function load(path = state.path) {
  const ticket = ++state.loads;
  await attempt(async () => {
    const data = await request('GET', 'list?path=' + encodeURIComponent(path));
    if (ticket !== state.loads) return; // a newer click won
    if (path !== state.path) {
      state.selected.clear();
      $('filter').value = '';
    }
    Object.assign(state, { path, items: data.items, free: data.free });
    const names = new Set(data.items.map((i) => i.name));
    for (const name of state.selected) if (!names.has(name)) state.selected.delete(name);
    render();
  });
}

function crumbs(nav, path, open) {
  nav.replaceChildren();
  const parts = path.split('/').filter(Boolean);
  ['Home', ...parts].forEach((label, i) => {
    if (i) nav.append('/');
    const target = parts.slice(0, i).map((p) => '/' + p).join('');
    const b = el('button', { type: 'button', textContent: label, onclick: () => open(target) });
    if (i === parts.length) b.setAttribute('aria-current', 'page');
    nav.append(b);
  });
}

function icon(isDir) {
  const ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('class', isDir ? 'icon folder' : 'icon');
  svg.setAttribute('aria-hidden', 'true');
  const p = document.createElementNS(ns, 'path');
  p.setAttribute('d', isDir ? 'M3 6h7l2 2h9v11H3z' : 'M6 3h8l4 4v14H6zM14 3v4h4');
  svg.append(p);
  return svg;
}

function visibleItems() {
  const filter = $('filter').value.trim().toLowerCase();
  const sign = state.desc ? -1 : 1;
  return state.items
    .filter((i) => i.name.toLowerCase().includes(filter))
    .sort((a, b) => (b.dir - a.dir)
      || sign * (state.sort === 'name' ? 0 : a[state.sort] - b[state.sort])
      || (state.sort === 'name' ? sign : 1) * collator.compare(a.name, b.name));
}

function render() {
  crumbs($('crumbs'), state.path, go);
  document.title = (state.path.split('/').pop() || 'Home') + ' - File Server';
  document.querySelectorAll('[data-sort]').forEach((b) => {
    if (b.dataset.sort === state.sort) b.dataset.dir = state.desc ? 'desc' : 'asc';
    else delete b.dataset.dir;
  });
  const items = visibleItems();
  $('rows').replaceChildren(...items.map(row));
  $('empty').hidden = items.length > 0;
  $('empty').textContent = state.items.length ? 'Nothing here matches the filter.' : 'This folder is empty. Drop files here to upload them.';
  const files = state.items.filter((i) => !i.dir);
  const count = (n, word) => n + ' ' + word + (n === 1 ? '' : 's');
  $('status').textContent = [
    count(state.items.length - files.length, 'folder'),
    count(files.length, 'file') + ' (' + formatSize(files.reduce((s, f) => s + f.size, 0)) + ')',
    formatSize(state.free) + ' free',
  ].join(' \u00b7 ');
  renderSelection();
}

function row(item) {
  const date = dateFormat.format(item.mtime);
  const size = item.dir ? '' : formatSize(item.size);
  const box = el('input', { type: 'checkbox', checked: state.selected.has(item.name) });
  box.setAttribute('aria-label', 'Select ' + item.name);
  const open = el('button', { className: 'item', type: 'button', onclick: () => openItem(item) },
    icon(item.dir),
    el('span', {}, item.name, el('small', { textContent: [size, date].filter(Boolean).join(' \u00b7 ') })));
  const tr = el('tr', {},
    el('td', { className: 'check' }, el('label', {}, box)),
    el('td', { className: 'name' }, open),
    el('td', { className: 'size', textContent: size }),
    el('td', { className: 'date', textContent: date }));
  tr.classList.toggle('selected', box.checked);
  box.addEventListener('change', () => {
    state.selected[box.checked ? 'add' : 'delete'](item.name);
    tr.classList.toggle('selected', box.checked);
    renderSelection();
  });
  return tr;
}

function renderSelection() {
  const n = state.selected.size;
  $('toolbar').hidden = n > 0;
  $('selection').hidden = n === 0;
  $('selected-count').textContent = n + ' selected';
  document.querySelector('[data-act=rename]').hidden = n !== 1;
  const visible = visibleItems();
  const chosen = visible.filter((i) => state.selected.has(i.name)).length;
  $('all').checked = chosen > 0 && chosen === visible.length;
  $('all').indeterminate = chosen > 0 && chosen < visible.length;
}

$('all').addEventListener('change', () => {
  state.selected.clear();
  if ($('all').checked) visibleItems().forEach((i) => state.selected.add(i.name));
  render();
});
$('filter').addEventListener('input', () => { state.selected.clear(); render(); });
$('refresh').addEventListener('click', () => load());
document.querySelectorAll('[data-sort]').forEach((b) => b.addEventListener('click', () => {
  state.desc = state.sort === b.dataset.sort ? !state.desc : b.dataset.sort !== 'name';
  state.sort = b.dataset.sort;
  render();
}));

// ---- Dialogs ----

/** Shows a question. Resolves to { choice, value }; choice is null if cancelled. */
function ask(question) {
  // One at a time: an upload may have a question while the user is answering another.
  const answer = lastAsk.then(() => showAsk(question));
  lastAsk = answer.catch(() => {});
  return answer;
}
let lastAsk = Promise.resolve();

function showAsk({ title, text = '', input = null, buttons }) {
  const d = $('ask');
  $('ask-title').textContent = title;
  $('ask-text').textContent = text;
  $('ask-text').hidden = !text;
  const field = $('ask-input');
  field.hidden = input === null;
  field.value = input || '';
  // The first button is the one Enter presses, so the main action comes first in the page.
  $('ask-buttons').replaceChildren(
    ...buttons.map((b) => el('button', { value: b.value, textContent: b.label, className: b.className || '' })),
    el('button', { type: 'button', textContent: 'Cancel', onclick: () => d.close('') }));
  d.returnValue = '';
  d.showModal();
  if (input !== null) {
    field.focus();
    const dot = input.lastIndexOf('.');
    field.setSelectionRange(0, dot > 0 ? dot : input.length);
  }
  return new Promise((resolve) => {
    d.addEventListener('close', () => resolve({ choice: d.returnValue || null, value: field.value }), { once: true });
  });
}

async function askName(title, value, button) {
  const { choice, value: name } = await ask({ title, input: value, buttons: [{ value: 'ok', label: button, className: 'primary' }] });
  if (!choice || !name.trim()) return null;
  if (name.includes('/')) throw new Error('Names cannot contain "/".');
  return name.trim();
}

function askConflict(names) {
  const shown = names.slice(0, 10).join('\n') + (names.length > 10 ? '\n...and ' + (names.length - 10) + ' more' : '');
  return ask({
    title: names.length === 1 ? 'This name already exists here' : names.length + ' names already exist here',
    text: shown,
    buttons: [
      { value: 'keep', label: 'Keep both', className: 'primary' },
      { value: 'replace', label: 'Replace', className: 'danger' },
    ],
  });
}

let pickFolderPath = '';
let pickFolderDone = () => {};
async function showFolder(path) {
  await attempt(async () => {
    const { items } = await request('GET', 'list?path=' + encodeURIComponent(path));
    pickFolderPath = path;
    crumbs($('folders-crumbs'), path, showFolder);
    const dirs = items.filter((i) => i.dir).sort((a, b) => collator.compare(a.name, b.name));
    $('folders-list').replaceChildren(...dirs.map((d) => el('li', {},
      el('button', { className: 'item', type: 'button', onclick: () => showFolder(join(path, d.name)) }, icon(true), el('span', {}, d.name)))));
    if (!dirs.length) $('folders-list').append(el('p', { textContent: 'No folders in here.' }));
  });
}

function pickFolder(title, button) {
  $('folders-title').textContent = title;
  $('folders-ok').textContent = button;
  $('folders-list').replaceChildren();
  $('folders').showModal();
  showFolder(state.path);
  return new Promise((resolve) => { pickFolderDone = resolve; });
}
$('folders-ok').addEventListener('click', () => { pickFolderDone(pickFolderPath); $('folders').close(); });
$('folders-cancel').addEventListener('click', () => $('folders').close());
$('folders').addEventListener('close', () => pickFolderDone(null));

// ---- Actions ----

$('new-folder').addEventListener('click', () => attempt(async () => {
  const name = await askName('New folder', '', 'Create');
  if (!name) return;
  await request('POST', 'mkdir', { path: join(state.path, name) });
  await load();
}));

$('new-file').addEventListener('click', () => attempt(async () => {
  const name = await askName('New text file', 'new.txt', 'Create');
  if (!name) return;
  const path = join(state.path, name);
  await request('PUT', 'file?path=' + encodeURIComponent(path));
  await load();
  await openText(path, name);
}));

const selectedPaths = () => [...state.selected].map((name) => join(state.path, name));

const actions = {
  clear() {
    state.selected.clear();
    render();
  },
  download() {
    const items = state.items.filter((i) => state.selected.has(i.name));
    const paths = items.map((i) => join(state.path, i.name));
    if (items.length === 1 && !items[0].dir) download(fileUrl(paths[0], '&download=1'));
    else download('api/zip?' + paths.map((p) => 'path=' + encodeURIComponent(p)).join('&'));
  },
  async rename() {
    const [old] = state.selected;
    const name = await askName('Rename', old, 'Rename');
    if (!name || name === old) return;
    await request('POST', 'rename', { path: join(state.path, old), name });
    state.selected.clear();
    await load();
  },
  async delete() {
    const names = [...state.selected];
    const paths = selectedPaths();
    const { choice } = await ask({
      title: names.length === 1 ? 'Delete "' + names[0] + '"?' : 'Delete ' + names.length + ' items?',
      text: 'This cannot be undone.',
      buttons: [{ value: 'delete', label: 'Delete', className: 'danger' }],
    });
    if (!choice) return;
    try {
      await request('POST', 'delete', { paths });
    } finally {
      await load();
    }
  },
  move: () => transfer('move'),
  copy: () => transfer('copy'),
};

async function transfer(kind) {
  const paths = selectedPaths();
  const label = kind === 'move' ? 'Move' : 'Copy';
  const dest = await pickFolder(label + ' ' + (paths.length === 1 ? [...state.selected][0] : paths.length + ' items') + ' to', label + ' here');
  if (dest === null) return;
  const send = (conflict) => request('POST', kind, { paths, dest, conflict });
  toast(kind === 'move' ? 'Moving\u2026' : 'Copying\u2026');
  try {
    try {
      await send('fail');
    } catch (e) {
      if (!e.conflicts) throw e;
      const { choice } = await askConflict(e.conflicts);
      if (!choice) return toast('Nothing was changed.');
      await send(choice);
    }
    state.selected.clear();
    toast(kind === 'move' ? 'Moved.' : 'Copied.');
  } finally {
    await load();
  }
}

document.querySelectorAll('[data-act]').forEach((b) => b.addEventListener('click', () => attempt(() => actions[b.dataset.act]())));

function download(url) {
  const a = el('a', { href: url, download: '' });
  document.body.append(a);
  a.click();
  a.remove();
}

// ---- Opening files ----

const KINDS = {
  image: /\.(jpe?g|png|gif|webp|avif|bmp|svg|ico)$/i,
  video: /\.(mp4|m4v|webm|mov|3gp|mkv)$/i,
  audio: /\.(mp3|m4a|aac|ogg|oga|opus|wav|flac)$/i,
  pdf: /\.pdf$/i,
  text: /(^\.[^.]+|\.(txt|md|log|csv|tsv|json|xml|html?|css|m?js|ts|ya?ml|ini|conf|cfg|toml|sh|bat|py|java|kts?|c|h|cpp|rs|go|rb|php|sql|srt|vtt|m3u8?|properties|gradle))$/i,
};
const MAX_TEXT = 2e6;

function openItem(item) {
  const path = join(state.path, item.name);
  if (item.dir) return go(path);
  const kind = Object.keys(KINDS).find((k) => KINDS[k].test(item.name));
  if (kind === 'pdf') return window.open(fileUrl(path), '_blank', 'noopener');
  if (kind === 'text' && item.size <= MAX_TEXT) return attempt(() => openText(path, item.name));
  if (!kind || kind === 'text') return download(fileUrl(path, '&download=1'));
  const media = kind === 'image'
    ? el('img', { alt: item.name })
    : el(kind, { controls: true, autoplay: true });
  media.addEventListener('error', () => {
    if (media.isConnected) $('viewer-body').replaceChildren(el('p', { textContent: 'This browser cannot show this file. You can still download it.' }));
  });
  media.src = fileUrl(path);
  showViewer(path, item.name, media);
}

let editor = null; // { path, etag, area, crlf, saved }

function showViewer(path, name, content) {
  $('viewer-title').textContent = name;
  $('viewer-body').replaceChildren(content);
  $('viewer-save').hidden = !editor;
  $('viewer-download').onclick = () => download(fileUrl(path, '&download=1'));
  $('viewer').showModal();
}

async function openText(path, name) {
  const res = await fetch(fileUrl(path), { cache: 'no-store' });
  if (!res.ok) {
    if (res.status === 401) showLogin();
    throw new ApiError(res.status, await res.json().catch(() => ({})));
  }
  let text;
  try {
    // ignoreBOM keeps a byte order mark in the text, so saving does not remove it.
    text = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(await res.arrayBuffer());
  } catch {
    toast('This file is not UTF-8 text, so it is downloaded instead of opened.');
    return download(fileUrl(path, '&download=1'));
  }
  const area = el('textarea', { spellcheck: false, value: text });
  area.setAttribute('aria-label', 'Contents of ' + name);
  // Text areas turn Windows line endings into plain ones; remember to put them back.
  const crlf = text.includes('\r\n');
  editor = { path, etag: res.headers.get('ETag'), area, crlf, saved: area.value };
  showViewer(path, name, area);
  area.focus();
  area.setSelectionRange(0, 0);
}

$('viewer-save').addEventListener('click', () => attempt(async () => {
  const { path, etag, area, crlf } = editor;
  const value = area.value;
  const body = crlf ? value.replace(/\n/g, '\r\n') : value;
  $('viewer-save').disabled = true;
  try {
    const save = async (check) => {
      const res = await fetch(fileUrl(path, '&conflict=replace' + check), { method: 'PUT', headers: { 'X-File-Server': '1' }, body });
      const data = await res.json().catch(() => ({}));
      if (!res.ok) throw new ApiError(res.status, data);
      return data;
    };
    let result;
    try {
      result = await save('&etag=' + encodeURIComponent(etag));
    } catch (e) {
      if (e.status === 401) throw new Error('You were logged out. Copy your text, then reload the page and log in.');
      if (e.status !== 412) throw e;
      const { choice } = await ask({ title: 'Save anyway?', text: e.message, buttons: [{ value: 'yes', label: 'Overwrite', className: 'danger' }] });
      if (!choice) return;
      result = await save('');
    }
    if (editor) Object.assign(editor, { etag: result.etag, saved: value });
    toast('Saved.');
    load();
  } finally {
    $('viewer-save').disabled = false;
  }
}));

const unsaved = () => editor && editor.area.value !== editor.saved;

async function closeViewer() {
  if (unsaved()) {
    const { choice } = await ask({ title: 'Close without saving?', text: 'Your changes will be lost.', buttons: [{ value: 'yes', label: 'Discard changes', className: 'danger' }] });
    if (!choice) return;
  }
  $('viewer').close();
}
$('viewer-close').addEventListener('click', closeViewer);
$('viewer').addEventListener('cancel', (e) => { if (e.target === $('viewer') && unsaved()) { e.preventDefault(); closeViewer(); } });
$('viewer').addEventListener('close', () => { editor = null; $('viewer-body').replaceChildren(); });

// ---- Uploads: one at a time, in order ----

const queue = [];
let uploading = null;
let uploadCounts = { done: 0, failed: 0, total: 0 };
let conflictForAll = null;

$('upload').addEventListener('click', () => $('picker').click());
$('picker').addEventListener('change', () => {
  enqueue([...$('picker').files].map((file) => ({ file, rel: file.name })));
  $('picker').value = '';
});

function enqueue(files) {
  if (!files.length) return;
  if (!uploading && !queue.length) {
    uploadCounts = { done: 0, failed: 0, total: 0 };
    conflictForAll = null;
    $('uploads-list').replaceChildren();
  }
  for (const { file, rel } of files) {
    const bar = el('progress', { max: 1, value: 0 });
    const note = el('small', { textContent: 'Waiting' });
    const li = el('li', {}, rel, bar, note);
    $('uploads-list').append(li);
    queue.push({ file, dir: state.path, rel, bar, note, li });
    uploadCounts.total++;
  }
  $('uploads').hidden = false;
  if (!uploading) runQueue();
}

async function runQueue() {
  while (queue.length) {
    const job = uploading = queue.shift();
    renderUploads();
    try {
      await uploadJob(job);
      job.note.textContent = formatSize(job.file.size);
      job.bar.remove();
      uploadCounts.done++;
    } catch (e) {
      job.li.className = 'failed';
      job.bar.remove();
      job.note.textContent = e.message;
      uploadCounts.failed++;
      if (e.status === 401) {
        queue.splice(0).forEach((j) => { j.bar.remove(); j.note.textContent = 'Not uploaded'; uploadCounts.failed++; });
        showLogin();
      }
    }
  }
  uploading = null;
  renderUploads();
  if (!$('main').hidden) load();
}

function renderUploads() {
  const { done, failed, total } = uploadCounts;
  $('uploads-title').textContent = uploading
    ? 'Uploading ' + (done + failed + 1) + ' of ' + total
    : done + ' uploaded' + (failed ? ', ' + failed + ' not uploaded' : '');
  $('uploads-close').hidden = !!uploading;
  if (uploading) uploading.li.scrollIntoView({ block: 'nearest' });
}
$('uploads-close').addEventListener('click', () => { $('uploads').hidden = true; });

async function uploadJob(job) {
  const path = join(job.dir, job.rel);
  if (conflictForAll) return sendFile(job, path, conflictForAll);
  // Ask before sending: some browsers hide the server's answer if it comes in the middle of an upload.
  const head = await fetch(fileUrl(path), { method: 'HEAD' }).catch(() => { throw new Error('Cannot reach the device.'); });
  if (head.status === 401) throw new ApiError(401, { error: 'You were logged out.' });
  let mode = 'fail';
  if (head.status !== 404) {
    const more = queue.length > 0;
    const { choice } = await ask({
      title: '"' + job.rel + '" already exists',
      buttons: [
        { value: 'keep', label: 'Keep both', className: 'primary' },
        { value: 'replace', label: 'Replace', className: 'danger' },
        ...(more ? [{ value: 'keep-all', label: 'Keep both for all' }, { value: 'replace-all', label: 'Replace all', className: 'danger' }] : []),
      ],
    });
    if (!choice) throw new Error('Skipped');
    mode = choice.replace('-all', '');
    if (choice.endsWith('-all')) conflictForAll = mode;
  }
  return sendFile(job, path, mode);
}

function sendFile(job, path, mode) {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open('PUT', fileUrl(path, '&parents=1&conflict=' + mode + '&mtime=' + job.file.lastModified));
    xhr.setRequestHeader('X-File-Server', '1');
    xhr.upload.onprogress = (e) => {
      if (!e.lengthComputable) return;
      job.bar.value = e.loaded / (e.total || 1);
      job.note.textContent = formatSize(e.loaded) + ' of ' + formatSize(e.total);
    };
    xhr.onload = () => {
      let data = {};
      try { data = JSON.parse(xhr.responseText); } catch { /* keep the generic message */ }
      if (xhr.status < 300) resolve(data);
      else reject(new ApiError(xhr.status, data));
    };
    xhr.onerror = () => reject(new Error('The upload was interrupted.'));
    xhr.send(job.file);
  });
}

window.addEventListener('beforeunload', (e) => { if (uploading || unsaved()) e.preventDefault(); });

// Dropping files and folders.
let dragDepth = 0;
const hasFiles = (e) => !$('main').hidden && !document.querySelector('dialog[open]') && e.dataTransfer.types.includes('Files');
window.addEventListener('dragenter', (e) => { if (hasFiles(e)) { dragDepth++; $('drop').hidden = false; } });
window.addEventListener('dragleave', (e) => { if (hasFiles(e) && --dragDepth <= 0) { dragDepth = 0; $('drop').hidden = true; } });
window.addEventListener('dragover', (e) => e.preventDefault());
window.addEventListener('drop', (e) => {
  e.preventDefault();
  dragDepth = 0;
  $('drop').hidden = true;
  if (!hasFiles(e)) return;
  // The entries must be read before the event ends; their contents can be read later.
  const entries = [...e.dataTransfer.items].filter((i) => i.kind === 'file')
    .map((i) => ({ entry: i.webkitGetAsEntry && i.webkitGetAsEntry(), file: i.getAsFile() }));
  attempt(async () => {
    const found = [];
    for (const { entry, file } of entries) {
      if (entry) await walk(entry, '', found);
      else if (file) found.push({ file, rel: file.name });
    }
    enqueue(found);
  });
});

async function walk(entry, prefix, found) {
  const rel = prefix + entry.name;
  if (entry.isFile) {
    found.push({ file: await new Promise((ok, no) => entry.file(ok, no)), rel });
    return;
  }
  const reader = entry.createReader();
  for (;;) { // readEntries returns at most 100 at a time
    const batch = await new Promise((ok, no) => reader.readEntries(ok, no));
    if (!batch.length) break;
    for (const child of batch) await walk(child, rel + '/', found);
  }
}

// ---- Start ----

request('GET', 'me').then(({ user }) => showMain(user), (e) => { if (e.status !== 401) { showLogin(); $('login-error').textContent = e.message; } });
