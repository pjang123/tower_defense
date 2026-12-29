"""A web page that shows every running match from above, a few times a second."""
import json
import os
import threading
import time

from . import servers

PAGE = servers.WORK_DIR / "live.html"
DATA = servers.WORK_DIR / "live.js"  # a script instead of plain data, so the page works without a web server


class Live:
    def __init__(self, count):
        self.slots = [None] * count
        self.written = 0
        self.lock = threading.Lock()
        PAGE.write_text(TEMPLATE, encoding="utf-8")

    def watcher(self, slot, map_id, strategies):
        names = [s.label() for s in strategies]
        plays = [("%s; sends %s" % (", ".join(s.tuned["mix"]), ", ".join(s.tuned["mobs"]))) if s.tuned else "" for s in strategies]

        def watch(drawing, turn):
            self.slots[slot] = {
                "map": map_id, "names": names, "plays": plays, "seconds": turn["seconds"], "drawing": drawing, "mobs": turn["mob_spots"],
                "players": [{"castle": p["my_castle"], "gold": p["gold"], "income": p["income_per_second"],
                             "towers": {k: t["level"] for k, t in p["my_towers"].items()}} for p in turn["players"]]}
            self.write()
        return watch

    def write(self):
        with self.lock:
            if time.time() - self.written < 0.4:
                return
            self.written = time.time()
            temporary = DATA.with_suffix(".tmp")
            temporary.write_text("show(" + json.dumps({"time": time.time(), "matches": self.slots}, separators=(",", ":")) + ")", encoding="utf-8")
            try:
                os.replace(temporary, DATA)
            except PermissionError:
                pass  # the browser is reading it; the next write is moments away


TEMPLATE = """<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>Live matches</title>
<style>
:root{color-scheme:light;--page:#f7f7f5;--surface:#fff;--ink:#191919;--ink2:#666;--road:#dedbd2;--plot:#ecebe7;--blue:#257de0;--red:#ec4647}
@media (prefers-color-scheme:dark){:root{color-scheme:dark;--page:#111;--surface:#191919;--ink:#efefef;--ink2:#9c9c9c;--road:#3d3b36;--plot:#272726;--blue:#338ced;--red:#eb6263}}
*{box-sizing:border-box}body{margin:0;background:var(--page);color:var(--ink);font:14px/1.45 system-ui,sans-serif;padding:18px}
h1{font-size:22px;margin:0}p{margin:2px 0 14px;color:var(--ink2)}a{color:var(--blue)}
#grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(min(100%,430px),1fr));gap:14px}
.card{background:var(--surface);border-radius:10px;padding:12px 14px;min-width:0}.top{display:flex;justify-content:space-between;gap:14px;color:var(--ink2)}.top b{color:var(--ink);font-size:18px}
canvas{width:100%;height:230px;display:block;margin:6px 0}
.side{display:grid;grid-template-columns:44px 1fr auto;gap:8px;align-items:center;margin-top:4px}.bar{height:8px;border-radius:4px;background:var(--plot)}.bar i{display:block;height:8px;border-radius:4px}
.num{font-variant-numeric:tabular-nums;color:var(--ink2);text-align:right}.plays{color:var(--ink2);font-size:12px;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;grid-column:2/4}
.card.done canvas{opacity:.35}.key{display:inline-block;width:9px;height:9px;margin:0 4px 0 10px}
</style></head><body><h1>Live matches</h1>
<p><span id="state">Waiting for matches.</span><span class="key" style="background:var(--blue)"></span>Blue towers<span class="key" style="background:var(--red)"></span>Red towers<span class="key" style="background:var(--ink);border-radius:5px"></span>Mobs. Bigger squares are higher levels. &nbsp; <a href="results.html">Results</a></p>
<div id="grid"></div><script>
const grid=document.getElementById('grid'),state=document.getElementById('state'),best={};let last=0;
const css=n=>getComputedStyle(document.documentElement).getPropertyValue(n).trim();
function card(i){let c=grid.children[i];while(!c){const d=document.createElement('div');d.className='card';d.innerHTML='<div class="top"><b></b><span></span></div><canvas></canvas>'+['Blue','Red'].map(n=>`<div class="side"><span>${n}</span><div class="bar"><i style="background:var(--${n.toLowerCase()})"></i></div><span class="num"></span><span class="plays"></span></div>`).join('');grid.append(d);c=grid.children[i]}return c}
function show(d){waiting();if(d.time===last){if(Date.now()/1000-d.time>20)state.textContent='No match is running right now.';return}last=d.time;
 const on=d.matches.filter(Boolean); on.forEach((m,i)=>{if(best[i]&&best[i].s===m.seconds&&best[i].key===i+m.names.join())return;const c=card(i),t=c.querySelector('.top');t.children[0].textContent=Math.floor(m.seconds/60)+':'+String(m.seconds%60).padStart(2,'0');t.children[1].textContent=m.names.join(' vs ');
  const key=i+m.names.join();if(best[i]?.key!==key||m.seconds<best[i].s)best[i]={key,full:Math.max(...m.players.map(p=>p.castle))};if(best[i].s!==m.seconds)best[i].moved=Date.now();best[i].s=m.seconds;
  c.querySelectorAll('.side').forEach((s,k)=>{const p=m.players[k];s.querySelector('i').style.width=Math.min(100,100*p.castle/best[i].full)+'%';s.querySelector('.num').textContent=`castle ${p.castle}, gold ${p.gold.toLocaleString()} (+${p.income}/s)`;const q=s.querySelector('.plays');q.textContent=q.title=m.plays[k]});draw(c.querySelector('canvas'),m)})}
// a match whose clock stands still has ended; its server waits until the whole group is done
function waiting(){let on=0,off=0;[...grid.children].forEach((c,i)=>{const done=best[i]&&Date.now()-best[i].moved>5000;c.classList.toggle('done',done);done?off++:on++;
  if(done)c.querySelector('.top').children[1].textContent='Finished. Waiting for the next match.'});if(on+off)state.textContent=`${on} playing, sped up`+(off?`, ${off} finished and waiting.`:'.')}
function draw(cv,m){const r=devicePixelRatio||1,W=cv.clientWidth,H=cv.clientHeight;cv.width=W*r;cv.height=H*r;const g=cv.getContext('2d');g.scale(r,r);
 const lanes=['1','2'].map(a=>m.drawing[a]),all=lanes.flatMap(l=>[...l.road,...Object.values(l.plots)]);let X=all.map(p=>p[0]),Z=all.map(p=>p[1]);
 let x0=Math.min(...X),x1=Math.max(...X),z0=Math.min(...Z),z1=Math.max(...Z);const flip=(z1-z0)>(x1-x0),w=flip?z1-z0:x1-x0,h=flip?x1-x0:z1-z0,s=Math.min((W-12)/w,(H-12)/h),ox=(W-w*s)/2,oy=(H-h*s)/2;
 const at=p=>flip?[ox+(p[1]-z0)*s,oy+(p[0]-x0)*s]:[ox+(p[0]-x0)*s,oy+(p[1]-z0)*s],dot=(p,k,c)=>{const [x,y]=at(p);g.fillStyle=c;g.fillRect(x-k/2,y-k/2,k,k)};
 lanes.forEach((l,k)=>{Object.values(l.plots).forEach(p=>dot(p,Math.max(2,2.2*s),css('--plot')));l.road.forEach(p=>dot(p,Math.max(2.5,3*s),css('--road')));
  Object.entries(m.players[k].towers).forEach(([id,v])=>l.plots[id]&&dot(l.plots[id],4+1.5*v,css(k?'--red':'--blue')))});
 g.fillStyle=css('--ink');m.mobs.forEach(p=>{const [x,y]=at(p);g.beginPath();g.arc(x,y,2.2,0,7);g.fill()})}
setInterval(()=>{const s=document.createElement('script');s.src='live.js?'+Date.now();s.onload=s.onerror=()=>s.remove();document.head.append(s)},500);
</script></body></html>
"""
