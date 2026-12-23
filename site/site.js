{
  const root = document.documentElement;
  const buttons = [...document.querySelectorAll('[data-set]')];
  const show = lang => {
    root.lang = lang;
    document.title = lang === 'th' ? 'AutoBridge: แอปในมือถือ ขึ้นจอรถ' : 'AutoBridge: your phone’s apps on the car screen';
    buttons.forEach(b => b.setAttribute('aria-pressed', b.dataset.set === lang));
  };
  buttons.forEach(b => b.onclick = () => {
    show(b.dataset.set);
    try { localStorage.setItem('lang', b.dataset.set); } catch {}
  });
  show(root.lang === 'th' ? 'th' : 'en');

  // The gauges picture: two dials and a compass.
  const at = (cx, cy, r, deg) => {
    const a = deg * Math.PI / 180;
    return `${(cx + r * Math.sin(a)).toFixed(1)} ${(cy - r * Math.cos(a)).toFixed(1)}`;
  };
  const arc = (cx, cy, r, from, to) => `M${at(cx, cy, r, from)}A${r} ${r} 0 ${to - from > 180 ? 1 : 0} 1 ${at(cx, cy, r, to)}`;
  const text = (x, y, size, fill, s, weight = 400) =>
    `<text x="${x}" y="${y}" font-size="${size}" font-weight="${weight}" fill="${fill}" text-anchor="middle">${s}</text>`;
  const dial = (cx, cy, r, part, value, unit) =>
    `<circle cx="${cx}" cy="${cy}" r="${r + 26}" fill="#142b78"/>` +
    `<path d="${arc(cx, cy, r, -135, 135)}" fill="none" stroke="#2c47a3" stroke-width="16" stroke-linecap="round"/>` +
    `<path d="${arc(cx, cy, r, -135, -135 + 270 * part)}" fill="none" stroke="#a5efff" stroke-width="16" stroke-linecap="round"/>` +
    text(cx, cy + r * .16, r * .52, '#fff', value, 700) + text(cx, cy + r * .46, r * .19, '#b9c8ff', unit);
  let compass = '<circle cx="535" cy="318" r="92" fill="#fff"/>';
  for (let d = 0; d < 360; d += 15) {
    if (d % 90) compass += `<path d="M${at(535, 318, 82, d - 45)}L${at(535, 318, 72, d - 45)}" stroke="#8794c4" stroke-width="2.5"/>`;
    else {
      const [x, y] = at(535, 318, 66, d - 45).split(' ');
      compass += text(x, +y + 7, 20, d ? '#0c1638' : '#d92b20', 'NESW'[d / 90], 700);
    }
  }
  compass += text(535, 327, 26, '#0c1638', 'NE 45°', 700) + '<path d="M535 214l11 20h-22z" fill="#ffd23f"/>';
  document.getElementById('dials').innerHTML =
    dial(190, 200, 158, .39, '1,750', 'rpm') + dial(480, 118, 88, .3, '60', 'km/h') + compass;

  // Point the buttons at the newest files. Without an answer they still open GitHub's release pages.
  const point = (id, release) => {
    const apk = release?.assets.find(a => a.name.endsWith('.apk'));
    if (!apk) return;
    const link = document.getElementById(id);
    link.href = apk.browser_download_url;
    link.querySelector('b').textContent = release.tag_name.replace(/^v/, '');
  };
  fetch('https://api.github.com/repos/guitar-dev-io/autobridge/releases?per_page=30')
    .then(r => r.ok ? r.json() : [])
    .then(list => {
      point('stable', list.find(r => !r.prerelease && !r.draft));
      // Once a stable version is newer than every test version, the test link leads there too.
      point('trial', list.find(r => !r.draft));
    })
    .catch(() => {});
}
