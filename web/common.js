const CFG = window.LIVESHOT_CONFIG || {};

function token() {
  return new URLSearchParams(location.search).get('t') || '';
}

async function rpc(fn, args) {
  if (!CFG.supabaseUrl || CFG.supabaseUrl.includes('YOUR-PROJECT')) {
    throw new Error('Trang chưa được cấu hình (web/config.js).');
  }
  const r = await fetch(`${CFG.supabaseUrl}/rest/v1/rpc/${fn}`, {
    method: 'POST',
    headers: { apikey: CFG.anonKey, 'Content-Type': 'application/json' },
    body: JSON.stringify(args)
  });
  const text = await r.text();
  if (!r.ok) throw new Error(text || ('HTTP ' + r.status));
  return text ? JSON.parse(text) : null;
}

function imgUrl(path) {
  return `${CFG.supabaseUrl}/storage/v1/object/public/photos/${path}`;
}

function el(tag, cls, text) {
  const e = document.createElement(tag);
  if (cls) e.className = cls;
  if (text != null) e.textContent = text;
  return e;
}

async function saveImage(url, name) {
  try {
    const blob = await (await fetch(url)).blob();
    const file = new File([blob], name, { type: blob.type || 'image/jpeg' });
    // Trên iPhone/Android: mở bảng chia sẻ để "Lưu ảnh" thẳng vào thư viện
    if (navigator.canShare && navigator.canShare({ files: [file] })) {
      await navigator.share({ files: [file] });
      return;
    }
    const a = document.createElement('a');
    a.href = URL.createObjectURL(blob);
    a.download = name;
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(a.href), 5000);
  } catch (e) {
    if (e && e.name !== 'AbortError') window.open(url, '_blank');
  }
}

/**
 * Xem ảnh toàn màn hình, vuốt trái/phải để chuyển.
 * extra(photo, bar) – hàm tuỳ chọn để thêm nút riêng vào thanh công cụ.
 */
function openViewer(list, startIndex, extra) {
  let i = startIndex;
  const ov = el('div', 'viewer');
  const img = el('img');
  const bar = el('div', 'bar');
  ov.append(img, bar);
  document.body.appendChild(ov);
  document.body.style.overflow = 'hidden';

  function close() {
    ov.remove();
    document.body.style.overflow = '';
    document.removeEventListener('keydown', onKey);
  }
  function go(d) {
    i = (i + d + list.length) % list.length;
    render();
  }
  function render() {
    const p = list[i];
    img.src = imgUrl(p.path);
    bar.innerHTML = '';
    const prev = el('button', '', '‹');
    prev.onclick = () => go(-1);
    const dl = el('button', 'primary', 'Tải ảnh');
    dl.onclick = () => saveImage(imgUrl(p.path), p.file + '.jpg');
    const x = el('button', '', '✕');
    x.onclick = close;
    const next = el('button', '', '›');
    next.onclick = () => go(1);
    bar.append(prev, dl);
    if (extra) extra(p, bar, render);
    bar.append(x, next);
  }
  function onKey(e) {
    if (e.key === 'Escape') close();
    if (e.key === 'ArrowLeft') go(-1);
    if (e.key === 'ArrowRight') go(1);
  }
  let sx = null;
  img.addEventListener('touchstart', e => { sx = e.touches[0].clientX; }, { passive: true });
  img.addEventListener('touchend', e => {
    if (sx == null) return;
    const dx = e.changedTouches[0].clientX - sx;
    if (Math.abs(dx) > 50) go(dx < 0 ? 1 : -1);
    sx = null;
  });
  ov.addEventListener('click', e => { if (e.target === ov) close(); });
  document.addEventListener('keydown', onKey);
  render();
}
