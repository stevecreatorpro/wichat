// The hero mesh: a message hops from @ada to @bola through nearby phones, like WiChat's
// "message journey" view. No internet is involved at any point.
(() => {
  const svg = document.getElementById("mesh-svg");
  if (!svg) return;
  const NS = "http://www.w3.org/2000/svg";
  const phones = [
    { id: "ada", x: 70, y: 300, role: "sender" },
    { id: "kemi", x: 190, y: 120, role: "" },
    { id: "tunde", x: 230, y: 270, role: "" },
    { id: "zara", x: 360, y: 90, role: "" },
    { id: "musa", x: 380, y: 240, role: "" },
    { id: "bola", x: 500, y: 150, role: "recipient" },
  ];
  const links = [["ada","kemi"],["ada","tunde"],["kemi","tunde"],["kemi","zara"],["tunde","musa"],["zara","musa"],["zara","bola"],["musa","bola"]];
  const routes = [["ada","tunde","musa","bola"], ["ada","kemi","zara","bola"], ["ada","kemi","tunde","musa","bola"]];
  const byId = Object.fromEntries(phones.map(p => [p.id, p]));
  const linkEls = {};
  const linkG = document.getElementById("links"), nodeG = document.getElementById("nodes");
  links.forEach(([a, b]) => {
    const l = document.createElementNS(NS, "line");
    l.setAttribute("x1", byId[a].x); l.setAttribute("y1", byId[a].y);
    l.setAttribute("x2", byId[b].x); l.setAttribute("y2", byId[b].y);
    l.setAttribute("class", "link");
    linkG.appendChild(l);
    linkEls[a + b] = linkEls[b + a] = l;
  });
  const nodeEls = {};
  phones.forEach(p => {
    const g = document.createElementNS(NS, "g");
    g.setAttribute("class", "node");
    g.innerHTML = `<circle class="ring" cx="${p.x}" cy="${p.y}" r="20"/><circle class="dot" cx="${p.x}" cy="${p.y}" r="12"/>` +
      `<text x="${p.x}" y="${p.y + 36}" text-anchor="middle">@${p.id}</text>` +
      (p.role ? `<text class="role" x="${p.x}" y="${p.y + 52}" text-anchor="middle">${p.role}</text>` : "");
    nodeG.appendChild(g);
    nodeEls[p.id] = g;
  });
  const packet = document.getElementById("packet");
  const journey = document.getElementById("journey");
  const reduce = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
  let run = 0, routeIndex = 0;

  const wait = ms => new Promise(r => setTimeout(r, reduce ? Math.min(ms, 150) : ms));
  function move(from, to, token) {
    return new Promise(resolve => {
      const a = byId[from], b = byId[to], dur = reduce ? 1 : 900;
      const start = performance.now();
      const step = now => {
        if (token !== run) return resolve();
        const t = Math.min(1, (now - start) / dur);
        const e = t < .5 ? 2 * t * t : 1 - Math.pow(-2 * t + 2, 2) / 2;
        packet.setAttribute("cx", a.x + (b.x - a.x) * e);
        packet.setAttribute("cy", a.y + (b.y - a.y) * e);
        t < 1 ? requestAnimationFrame(step) : resolve();
      };
      requestAnimationFrame(step);
    });
  }

  async function send() {
    const token = ++run;
    const route = routes[routeIndex++ % routes.length];
    Object.values(nodeEls).forEach(n => n.classList.remove("has", "done"));
    Object.values(linkEls).forEach(l => l.classList.remove("lit"));
    packet.style.opacity = 1;
    packet.setAttribute("cx", byId.ada.x); packet.setAttribute("cy", byId.ada.y);
    nodeEls.ada.classList.add("has");
    journey.textContent = "@ada sent it · waiting for a phone in range";
    await wait(900);
    for (let i = 1; i < route.length; i++) {
      if (token !== run) return;
      const from = route[i - 1], to = route[i];
      linkEls[from + to].classList.add("lit");
      await move(from, to, token);
      if (token !== run) return;
      nodeEls[from].classList.remove("has");
      const last = i === route.length - 1;
      nodeEls[to].classList.add(last ? "done" : "has");
      journey.textContent = last
        ? `Delivered to @bola via ${route.slice(1, -1).map(n => "@" + n).join(" → ")}`
        : `With @${to} · ${i} ${i === 1 ? "hop" : "hops"} · still sealed`;
      await wait(last ? 2600 : 500);
    }
    if (token === run) { packet.style.opacity = 0; await wait(500); if (token === run) send(); }
  }

  document.getElementById("replay").addEventListener("click", send);
  // Start when it scrolls into view (it is in the hero, so usually right away).
  const io = new IntersectionObserver(entries => {
    if (entries.some(e => e.isIntersecting)) { io.disconnect(); send(); }
  });
  io.observe(svg);
})();
