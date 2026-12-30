"""Writes the results as one web page that opens in any browser."""
import json
import shutil
import time
from html import escape

from . import report, servers

LATEST = servers.WORK_DIR / "results.html"


def pretty(name):
    return name.replace(":", ": ").replace("_", " ").capitalize()


def write(folder, status, history=None, values=None, check=None, kills=None):
    summary, tables = report.analyse(folder)
    data = {"status": status, "time": time.strftime("%H:%M"), "summary": summary, "history": history or [],
            "numbers": values, "check": check, "kills": kills, "target": report.TARGET_MINUTES,
            "tables": {k: {"header": h, "rows": [[pretty(str(c)) if i == 0 and k not in ("strategies", "coach", "maps") else c for i, c in enumerate(r)] for r in rows]}
                       for k, (h, rows) in tables.items()}}
    text = TEMPLATE.replace("/*DATA*/null", json.dumps(data).replace("</", "<\\/")).replace("<!--STATUS-->", escape(status))
    (folder / "report.html").write_text(text, encoding="utf-8")
    shutil.copy(folder / "report.html", LATEST)


TEMPLATE = """<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Tower Defense balance</title>
<style>
:root{color-scheme:light;--page:#f7f7f5;--surface:#fff;--ink:#191919;--ink2:#666;--grid:#e6e6e3;--series:#257de0;--wash:#cce3fd}
@media (prefers-color-scheme:dark){:root{color-scheme:dark;--page:#111;--surface:#191919;--ink:#efefef;--ink2:#9c9c9c;--grid:#333;--series:#338ced;--wash:#0f4a96}}
*{box-sizing:border-box}body{margin:0;background:var(--page);color:var(--ink);font:15px/1.5 system-ui,sans-serif}
main{max-width:1080px;margin:auto;padding:28px 18px 60px}h1{font-size:24px;margin:0}h2{font-size:18px;margin:0 0 2px}
.sub,.note{color:var(--ink2);margin:0 0 14px;max-width:75ch}section{background:var(--surface);border-radius:10px;padding:18px;margin-top:16px}
.tiles{display:grid;grid-template-columns:repeat(auto-fit,minmax(170px,1fr));gap:12px;margin-top:16px}
.tile{background:var(--surface);border-radius:10px;padding:14px 18px}.tile b{display:block;font-size:26px;font-weight:600}.tile span{color:var(--ink2);font-size:13px}
.hero{grid-column:span 2}.hero b{font-size:48px;line-height:1.15}@media(max-width:480px){.hero{grid-column:auto}}
.two{display:grid;grid-template-columns:repeat(auto-fit,minmax(400px,1fr));gap:16px}.two section{min-width:0}
@media(max-width:480px){.two{grid-template-columns:1fr}}
.scroll{overflow-x:auto}table{border-collapse:collapse;width:100%;font-size:14px}th,td{text-align:left;padding:6px 12px 6px 0;border-bottom:1px solid var(--grid);white-space:nowrap}
td.wrap{white-space:normal;min-width:240px;color:var(--ink2)}td.n{font-variant-numeric:tabular-nums}
th{color:var(--ink2);font-weight:500;font-size:13px;vertical-align:bottom;white-space:normal}th button{all:unset;cursor:pointer}th button:focus-visible{outline:2px solid var(--series)}
.range{position:relative;display:inline-block;width:130px;height:14px;vertical-align:middle;margin-right:8px}
.range i{position:absolute;top:4px;height:6px;border-radius:3px;background:var(--wash)}.range u{position:absolute;left:50%;top:0;height:14px;border-left:1.5px dashed var(--ink2)}
.range s{position:absolute;top:2px;width:10px;height:10px;margin-left:-5px;border-radius:5px;background:var(--series);box-shadow:0 0 0 2px var(--surface)}
svg{display:block;width:100%;height:auto;overflow:visible}svg text{fill:var(--ink2);font:12px system-ui,sans-serif}svg .v{fill:var(--ink)}
#tip{position:fixed;pointer-events:none;background:var(--ink);color:var(--surface);padding:6px 9px;border-radius:6px;font-size:13px;opacity:0;white-space:pre-line;max-width:280px}
nav{margin-top:12px}nav a{color:var(--series);margin-right:14px}.more{margin-top:10px;color:var(--series);background:none;border:0;padding:0;font:inherit;cursor:pointer}
</style></head><body><main>
<h1>Tower Defense balance</h1><p class="sub" id="status"><!--STATUS--></p><nav><a href="live.html">Watch all matches live</a></nav><div id="app"></div></main><div id="tip" role="status"></div>
<script>
const D=/*DATA*/null, app=document.getElementById('app'), tip=document.getElementById('tip'), p=x=>Math.round(100*x)+'%';
document.getElementById('status').textContent=`${D.status}. Updated at ${D.time}.`+(D.status==='Finished'?'':' This page reloads itself every minute.');
if(D.status!=='Finished')setTimeout(()=>location.reload(),60000);
const el=(t,h,c)=>{const e=document.createElement(t);if(c)e.className=c;if(h!==undefined)e.innerHTML=h;return e};
const esc=s=>String(s).replace(/&/g,'&amp;').replace(/</g,'&lt;');
const section=(title,note,parent=app)=>{const s=el('section');s.append(el('h2',title));if(note)s.append(el('p',note,'note'));parent.append(s);return s};
document.addEventListener('mousemove',e=>{const t=e.target.closest('[data-tip]');tip.style.opacity=t?1:0;if(t){tip.textContent=t.dataset.tip;tip.style.left=Math.min(e.clientX+14,innerWidth-tip.offsetWidth-8)+'px';tip.style.top=Math.min(e.clientY+14,innerHeight-tip.offsetHeight-8)+'px'}});
const S=D.summary, tiles=el('div',undefined,'tiles');
[['Typical match',S.median.toFixed(1)+' min',`target ${D.target} min`,'hero'],['Matches played',S.matches.toLocaleString()],['Within 5 min of target',p(S.on_target)],['Reached Armageddon',p(S.armageddon),'or the time limit'],['Player with more gold won',S.richer_won==null?'-':p(S.richer_won)]]
 .forEach(([a,b,c,k])=>tiles.append(el('div',`<span>${a}</span><b>${b}</b><span>${c||''}</span>`,'tile '+(k||''))));app.append(tiles);
function table(parent,key,limit){
 const T=typeof key==='string'?D.tables[key]:key,H=T.header,rows=T.rows.slice();
 // a win rate followed by its 95% range is drawn as a dot on a 0-100% line
 const ci=H.indexOf('95% range'),wr=ci-1,cols=H.map((_,i)=>i).filter(i=>i!==ci),box=el('div',undefined,'scroll'),t=el('table'),hr=el('tr');
 const num=v=>{const m=String(v).match(/^-?[\\d.]+/);return m?+m[0]:-1};let open=false,sorted=null;
 cols.forEach(i=>{const th=el('th');const b=el('button',esc(H[i])+(i===wr?' <span style="font-weight:400">(band: likely range)</span>':''));b.onclick=()=>{const text=rows.some(r=>num(r[i])<0&&r[i]!=='-');const dir=sorted===i?-1:1;sorted=dir===1?i:null;const by=(a,b)=>dir*(text?String(a[i]).localeCompare(b[i]):num(b[i])-num(a[i])),teams=[];
  // students (marked with an arrow) stay below their coach
  rows.forEach(r=>String(r[0])[0]==='\\u21b3'?teams[teams.length-1].push(r):teams.push([r]));
  rows.splice(0,rows.length,...teams.sort((a,b)=>by(a[0],b[0])).flatMap(([head,...s])=>[head,...s.sort(by)]));draw()};th.append(b);hr.append(th)});
 const head=el('thead'),body=el('tbody');head.append(hr);t.append(head,body);box.append(t);parent.append(box);let more;
 function draw(){body.replaceChildren(...rows.slice(0,open||!limit?undefined:limit).map(r=>{const tr=el('tr');cols.forEach(i=>{let v=esc(r[i]),c=i?'n':'';
  if(i===wr&&ci>0&&r[i]!=='-'){const [a,b]=r[ci].split('-').map(parseFloat),w=parseFloat(r[i]);v=`<span class="range" data-tip="${esc(r[0])}: ${r[i]}\\nLikely range: ${r[ci]}"><i style="left:${a}%;width:${b-a}%"></i><u></u><s style="left:${w}%"></s></span>${r[i]}`}
  if(H[i]==='Towers and mobs'||H[i]==='Why')c='wrap';tr.append(el('td',v,c))});return tr}));if(more)more.textContent=open?'Show fewer':`Show all ${rows.length}`}
 if(limit&&rows.length>limit){more=el('button','','more');more.onclick=()=>{open=!open;draw()};parent.append(more)}draw()}
function histogram(s){const R=D.tables.match_length.rows,W=460,H=210,m=Math.max(...R.map(r=>r[1])),bw=(W-10)/R.length,y=v=>H-28-v/m*(H-60),x=D.target/5*bw+5;
 s.append(el('div',`<svg viewBox="0 0 ${W} ${H}" role="img" aria-label="Matches by length">`+R.map((r,i)=>{const h=H-28-y(r[1]),w=Math.min(24,bw-2),l=5+i*bw+(bw-w)/2,q=Math.min(4,h);
 return `<g data-tip="${r[0]} minutes: ${r[1]} matches (${r[2]})"><rect x="${5+i*bw}" y="20" width="${bw}" height="${H-48}" fill="transparent"/>`+(h>0?`<path d="M${l} ${H-28}V${y(r[1])+q}q0 -${q} ${q} -${q}h${w-2*q}q${q} 0 ${q} ${q}V${H-28}Z" fill="var(--series)"/>`:'')+`</g><text x="${5+i*bw}" y="${H-10}" text-anchor="middle">${i*5}</text>`}).join('')
 +`<path d="M5 ${H-28}H${W-5}" stroke="var(--grid)"/>`+(x<W?`<path d="M${x} 18V${H-28}" stroke="var(--ink2)" stroke-width="1.5" stroke-dasharray="6 4"/><text x="${x}" y="12" text-anchor="middle">Target ${D.target}</text>`:'')+'</svg>'))}
function progress(s){const R=D.history,W=460,H=210,m=Math.max(35,...R.map(r=>r.minutes+3)),x=i=>34+(R.length<2?0:i*(W-80)/(R.length-1)),y=v=>H-28-v/m*(H-44);
 s.append(el('div',`<svg viewBox="0 0 ${W} ${H}" role="img" aria-label="Typical match length after each round">`+[0,10,20,30].map(v=>`<path d="M34 ${y(v)}H${W-10}" stroke="var(--grid)"/><text x="26" y="${y(v)+4}" text-anchor="end">${v}</text>`).join('')
 +`<path d="M34 ${y(D.target)}H${W-10}" stroke="var(--ink2)" stroke-width="1.5" stroke-dasharray="6 4"/><text x="${W-10}" y="${y(D.target)-6}" text-anchor="end">Target ${D.target} min</text>`
 +`<path d="M${R.map((r,i)=>x(i)+' '+y(r.minutes)).join('L')}" fill="none" stroke="var(--series)" stroke-width="2" stroke-linejoin="round" stroke-linecap="round"/>`
 +R.map((r,i)=>`<g data-tip="Round ${r.round}: ${r.minutes.toFixed(1)} min\\nArmageddon: ${p(r.armageddon)}\\nCastle health: ${r.castle_health}\nTypical solo kill: ${['sword','bow'].map(w=>w+' '+(r.kill_seconds[w]==null?'-':Math.round(r.kill_seconds[w])+'s')).join(', ')}"><circle cx="${x(i)}" cy="${y(r.minutes)}" r="14" fill="transparent"/><circle cx="${x(i)}" cy="${y(r.minutes)}" r="4.5" fill="var(--series)" stroke="var(--surface)" stroke-width="2"/></g>`+(i===R.length-1?`<text class="v" x="${x(i)+9}" y="${y(r.minutes)+4}">${r.minutes.toFixed(1)}</text>`:'')+(R.length<13||i%5===0||i===R.length-1?`<text x="${x(i)}" y="${H-10}" text-anchor="middle">${r.round}</text>`:'')).join('')+'</svg>'))}
if(D.check){const s=section('Did balancing help?','The same matchups played with the original numbers and with the new ones.');table(s,{header:['Version','Matches','Typical minutes','Middle half','Within 5 min of target','Armageddon or time limit'],rows:D.check})}
const two=el('div',undefined,'two');app.append(two);
if(D.history.length)progress(section('Match length by round','Typical length in minutes for players of the target skill, after each round of 50.',two));
histogram(section('How long matches last','All matches so far, in 5-minute steps. Minutes along the bottom.',two));
if(D.history.length){const rows=D.history.slice().reverse().flatMap(r=>r.changes.map(c=>[r.round,...c]));const s=section('What the balancer changed','These changes were made on the test servers. Your game only changes if you run the apply command, and restore undoes that.');rows.length?table(s,{header:['Round','What','From','To','Why'],rows},12):s.append(el('p','Nothing yet.','note'))}
const hint='The dot is the win rate and the pale band is where the true value probably lies. If the band crosses the middle line, it may just be luck. Click a column to sort.';
if(D.numbers){const s=section('The numbers now','Compared with the numbers this run started from.');table(s,{header:['What','Started at','Now'],rows:D.numbers},12)}
if(D.tables.strategies.rows.length)table(section('Best strategies',hint+' Ordered by the low end of the band, so a few lucky wins do not reach the top.'),'strategies',10);
else section('Best strategies','This test gave every player random towers and mobs, so there are no fixed strategies to rank. The reports of the learning and coaching runs have them.');
if(D.tables.coach&&D.tables.coach.rows.length)table(section('Coach and students','The coach is a local model. It designs a strategy for each student, and the student, a fast bot, plays it. Students are ordered from best to worst.'),'coach');
const skew=' "Win rate when assigned at random" is the fair comparison, because chance decided who got it. Otherwise winners look better simply because they can afford more.';
table(section('Towers',hint+skew+' Bots choose their own towers, so popular and cheap ones are used far more. A name with a colon is an upgrade path, counted once a tower reaches it.'),'towers');if(D.kills)table(section('Seconds for one player to kill a mob alone','With the numbers now, hitting without a break. T1 is the first tier and T5 the last.'),D.kills,17);
table(section('Mobs',hint+skew+' T1 to T5 are tiers.'),'mobs',18);
[['spells','Spells'],['upgrades','Player upgrades'],['sides','Sides'],['maps','Maps']].forEach(([k,t])=>table(section(t),k));
</script></body></html>
"""
