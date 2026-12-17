/* Offline map maker. Uses country outlines (worlddata.js) and a built-in list of cities, so it needs no internet and no AI key.
   It builds one self-contained HTML page (pan, zoom, search, distance line, 3 colour styles) that Nova shows as a card. */
(function(){
/* name | Bengali name | lat | lon | size (1 big .. 3 small) */
const CITY_TXT=`Dhaka|ঢাকা|23.81|90.41|1
Chattogram|চট্টগ্রাম|22.36|91.78|1
Chittagong||22.36|91.78|9
Khulna|খুলনা|22.82|89.55|2
Rajshahi|রাজশাহী|24.37|88.60|2
Sylhet|সিলেট|24.90|91.87|2
Barishal|বরিশাল|22.70|90.37|2
Rangpur|রংপুর|25.74|89.25|2
Mymensingh|ময়মনসিংহ|24.75|90.41|2
Cox's Bazar|কক্সবাজার|21.43|91.98|2
Cumilla|কুমিল্লা|23.46|91.18|3
Comilla||23.46|91.18|9
Gazipur|গাজীপুর|23.99|90.42|3
Narayanganj|নারায়ণগঞ্জ|23.62|90.50|3
Bogura|বগুড়া|24.85|89.37|3
Jashore|যশোর|23.17|89.21|3
Jessore||23.17|89.21|9
Dinajpur|দিনাজপুর|25.63|88.64|3
Tangail|টাঙ্গাইল|24.25|89.92|3
Pabna|পাবনা|24.00|89.25|3
Noakhali|নোয়াখালী|22.87|91.10|3
Feni|ফেনী|23.02|91.40|3
Bandarban|বান্দরবান|22.20|92.22|3
Rangamati|রাঙামাটি|22.65|92.17|3
Kuakata|কুয়াকাটা|21.82|90.12|3
Saint Martin's Island|সেন্ট মার্টিন|20.63|92.32|3
Sundarbans|সুন্দরবন|22.15|89.60|3
Sreemangal|শ্রীমঙ্গল|24.31|91.73|3
Faridpur|ফরিদপুর|23.60|89.84|3
Kushtia|কুষ্টিয়া|23.90|89.12|3
Delhi|দিল্লি|28.61|77.21|1
Kolkata|কলকাতা|22.57|88.36|1
Mumbai|মুম্বাই|19.08|72.88|1
Chennai|চেন্নাই|13.08|80.27|2
Bengaluru|বেঙ্গালুরু|12.97|77.59|2
Hyderabad|হায়দরাবাদ|17.39|78.49|2
Ahmedabad|আহমেদাবাদ|23.02|72.57|2
Guwahati|গুয়াহাটি|26.14|91.74|3
Agartala|আগরতলা|23.83|91.28|3
Darjeeling|দার্জিলিং|27.04|88.26|3
Karachi|করাচি|24.86|67.01|1
Lahore|লাহোর|31.55|74.34|2
Islamabad|ইসলামাবাদ|33.68|73.05|1
Kabul|কাবুল|34.53|69.17|2
Kathmandu|কাঠমান্ডু|27.72|85.32|1
Thimphu|থিম্পু|27.47|89.64|2
Colombo|কলম্বো|6.93|79.85|2
Male|মালে|4.18|73.51|2
Yangon|ইয়াঙ্গুন|16.87|96.20|2
Naypyidaw|নেপিডো|19.76|96.08|3
Bangkok|ব্যাংকক|13.76|100.50|1
Kuala Lumpur|কুয়ালালামপুর|3.14|101.69|1
Singapore|সিঙ্গাপুর|1.35|103.82|1
Jakarta|জাকার্তা|-6.21|106.85|1
Manila|ম্যানিলা|14.60|120.98|2
Hanoi|হ্যানয়|21.03|105.85|2
Ho Chi Minh City|হো চি মিন সিটি|10.82|106.63|2
Beijing|বেইজিং|39.90|116.41|1
Shanghai|সাংহাই|31.23|121.47|1
Hong Kong|হংকং|22.32|114.17|2
Tokyo|টোকিও|35.68|139.69|1
Seoul|সিউল|37.57|126.98|1
Taipei|তাইপেই|25.03|121.57|2
Dubai|দুবাই|25.20|55.27|1
Abu Dhabi|আবুধাবি|24.45|54.38|2
Doha|দোহা|25.29|51.53|2
Riyadh|রিয়াদ|24.71|46.68|1
Jeddah|জেদ্দা|21.54|39.17|2
Mecca|মক্কা|21.39|39.86|2
Medina|মদিনা|24.47|39.61|2
Kuwait City|কুয়েত সিটি|29.38|47.99|2
Muscat|মাস্কাট|23.59|58.41|2
Baghdad|বাগদাদ|33.31|44.37|2
Tehran|তেহরান|35.69|51.39|1
Jerusalem|জেরুজালেম|31.77|35.21|2
Istanbul|ইস্তানবুল|41.01|28.98|1
Ankara|আঙ্কারা|39.93|32.86|2
Cairo|কায়রো|30.04|31.24|1
Lagos|লাগোস|6.52|3.38|1
Nairobi|নাইরোবি|-1.29|36.82|2
Addis Ababa|আদ্দিস আবাবা|9.03|38.74|2
Johannesburg|জোহানেসবার্গ|-26.20|28.05|2
Cape Town|কেপ টাউন|-33.92|18.42|2
Casablanca|কাসাব্লাঙ্কা|33.57|-7.59|2
Algiers|আলজিয়ার্স|36.75|3.06|2
Kinshasa|কিনশাসা|-4.44|15.27|2
London|লন্ডন|51.51|-0.13|1
Paris|প্যারিস|48.86|2.35|1
Berlin|বার্লিন|52.52|13.40|1
Madrid|মাদ্রিদ|40.42|-3.70|1
Rome|রোম|41.90|12.50|1
Moscow|মস্কো|55.76|37.62|1
Kyiv|কিয়েভ|50.45|30.52|2
Amsterdam|আমস্টারডাম|52.37|4.90|2
Stockholm|স্টকহোম|59.33|18.07|2
Athens|এথেন্স|37.98|23.73|2
Vienna|ভিয়েনা|48.21|16.37|2
Zurich|জুরিখ|47.37|8.54|3
Dublin|ডাবলিন|53.35|-6.26|2
Lisbon|লিসবন|38.72|-9.14|2
Warsaw|ওয়ারশ|52.23|21.01|2
New York|নিউ ইয়র্ক|40.71|-74.01|1
Washington|ওয়াশিংটন|38.91|-77.04|1
Los Angeles|লস অ্যাঞ্জেলেস|34.05|-118.24|1
Chicago|শিকাগো|41.88|-87.63|2
San Francisco|সান ফ্রান্সিসকো|37.77|-122.42|2
Houston|হিউস্টন|29.76|-95.37|3
Miami|মায়ামি|25.76|-80.19|3
Toronto|টরন্টো|43.65|-79.38|2
Vancouver|ভ্যাঙ্কুভার|49.28|-123.12|3
Ottawa|অটোয়া|45.42|-75.70|3
Mexico City|মেক্সিকো সিটি|19.43|-99.13|1
Havana|হাভানা|23.11|-82.37|3
Bogota|বোগোটা|4.71|-74.07|2
Lima|লিমা|-12.05|-77.04|2
Sao Paulo|সাও পাওলো|-23.55|-46.63|1
Rio de Janeiro|রিও ডি জেনেইরো|-22.91|-43.17|2
Brasilia|ব্রাসিলিয়া|-15.79|-47.88|3
Buenos Aires|বুয়েনস আইরেস|-34.60|-58.38|1
Santiago|সান্তিয়াগো|-33.45|-70.67|2
Sydney|সিডনি|-33.87|151.21|1
Melbourne|মেলবোর্ন|-37.81|144.96|2
Canberra|ক্যানবেরা|-35.28|149.13|3
Auckland|অকল্যান্ড|-36.85|174.76|2
Wellington|ওয়েলিংটন|-41.29|174.78|3`;
const CITIES=[];CITY_TXT.split('\n').forEach(l=>{const p=l.split('|');if(p.length>=5)CITIES.push({n:p[0],b:p[1],lat:+p[2],lon:+p[3],t:+p[4]})});
const BN_COUNTRY={'বাংলাদেশ':'Bangladesh','ভারত':'India','ইন্ডিয়া':'India','পাকিস্তান':'Pakistan','নেপাল':'Nepal','ভুটান':'Bhutan','শ্রীলঙ্কা':'Sri Lanka','মিয়ানমার':'Myanmar','বার্মা':'Myanmar','চীন':'China','জাপান':'Japan','আমেরিকা':'United States of America','যুক্তরাষ্ট্র':'United States of America','ইউএসএ':'United States of America','যুক্তরাজ্য':'United Kingdom','ব্রিটেন':'United Kingdom','ইংল্যান্ড':'United Kingdom','সৌদি আরব':'Saudi Arabia','সৌদি':'Saudi Arabia','রাশিয়া':'Russia','ফ্রান্স':'France','জার্মানি':'Germany','ইতালি':'Italy','স্পেন':'Spain','তুরস্ক':'Turkey','মিশর':'Egypt','অস্ট্রেলিয়া':'Australia','কানাডা':'Canada','ব্রাজিল':'Brazil','ইরান':'Iran','ইরাক':'Iraq','আফগানিস্তান':'Afghanistan','ইন্দোনেশিয়া':'Indonesia','মালয়েশিয়া':'Malaysia','থাইল্যান্ড':'Thailand','ভিয়েতনাম':'Vietnam','দক্ষিণ কোরিয়া':'South Korea','কোরিয়া':'South Korea','সংযুক্ত আরব আমিরাত':'United Arab Emirates','আমিরাত':'United Arab Emirates','কাতার':'Qatar','কুয়েত':'Kuwait','ওমান':'Oman','ইসরায়েল':'Israel','ফিলিস্তিন':'Palestine','মেক্সিকো':'Mexico','আর্জেন্টিনা':'Argentina','দক্ষিণ আফ্রিকা':'South Africa','নাইজেরিয়া':'Nigeria','কেনিয়া':'Kenya','ইথিওপিয়া':'Ethiopia','ফিলিপাইন':'Philippines','সিঙ্গাপুর':'Singapore','মালদ্বীপ':'Maldives','সুইডেন':'Sweden','নেদারল্যান্ড':'Netherlands','গ্রিস':'Greece','ইউক্রেন':'Ukraine','পোল্যান্ড':'Poland','মরক্কো':'Morocco','আলজেরিয়া':'Algeria','সিরিয়া':'Syria','জর্ডান':'Jordan','লেবানন':'Lebanon','ইয়েমেন':'Yemen','কম্বোডিয়া':'Cambodia','লাওস':'Laos','মঙ্গোলিয়া':'Mongolia','কাজাখস্তান':'Kazakhstan','উজবেকিস্তান':'Uzbekistan'};
let centers=null;
function centroids(){
  if(centers)return centers;centers={};
  (window.NOVA_WORLD||[]).forEach(c=>{let best=null,ba=-1;c.p.forEach(r=>{let x0=1e9,x1=-1e9,y0=1e9,y1=-1e9;r.forEach(q=>{x0=Math.min(x0,q[0]);x1=Math.max(x1,q[0]);y0=Math.min(y0,q[1]);y1=Math.max(y1,q[1])});const a=(x1-x0)*(y1-y0);if(a>ba){ba=a;best={lon:(x0+x1)/40,lat:(y0+y1)/40,w:(x1-x0)/20,h:(y1-y0)/20}}});centers[c.n]=best});
  return centers;
}
/* Finds a place by English or Bengali name: a city first, then a country. */
function find(name){
  const s0=String(name||'').trim();
  const forms=[s0,s0.replace(/(ের|এর|-এর|কে|তে|র|ে)$/,'')];
  for(const f of forms){const r=find1(f);if(r)return r}
  return null;
}
function find1(name){
  let s=String(name||'').toLowerCase().replace(/[.,!?।]+$/,'').replace(/^(the|in|at|to|from)\s+/,'').trim();
  if(!s)return null;
  let hit=CITIES.find(c=>c.n.toLowerCase()===s||c.b===s);
  if(!hit&&s.length>2)hit=CITIES.find(c=>c.n.toLowerCase().startsWith(s)||(c.b&&c.b.startsWith(s)));
  if(hit)return{name:hit.n==='Chittagong'?'Chattogram':hit.n,lat:hit.lat,lon:hit.lon,zoom:hit.t===3?7:hit.t===2?6:5.5,city:true};
  let cn=BN_COUNTRY[s]||BN_COUNTRY[s.replace(/\s+/g,'')];
  const ce=centroids();let key=null;
  if(cn&&ce[cn])key=cn;
  if(!key)key=Object.keys(ce).find(k=>k.toLowerCase()===s)||Object.keys(ce).find(k=>k.toLowerCase().indexOf(s)===0&&s.length>3);
  if(key){const c=ce[key],span=Math.max(c.w,c.h*1.2,2);return{name:key,lat:c.lat,lon:c.lon,zoom:Math.max(1.6,Math.min(7,Math.log2(150/span))),city:false}}
  return null;
}
const R=6371;
function dist(a,b){const r=Math.PI/180,dl=(b.lat-a.lat)*r,dn=(b.lon-a.lon)*r,h=Math.sin(dl/2)**2+Math.cos(a.lat*r)*Math.cos(b.lat*r)*Math.sin(dn/2)**2;return Math.round(2*R*Math.asin(Math.sqrt(h)))}

/* The page itself. It is turned into text and runs inside the preview, so it must not use anything from outside. */
function page(WORLD,CITIES,OPT){
  const cv=document.getElementById('c'),g=cv.getContext('2d'),info=document.getElementById('info');
  let W,H,dpr=1,lon0=OPT.lon,lat0=OPT.lat,z=OPT.zoom,theme=0,marks=OPT.marks||[],route=OPT.route||null,t0=0;
  const T=[{sea:'#06122b',land:'#16335f',edge:'#5aa8ff',txt:'#cfe6ff',city:'#ffd166',glow:true},{sea:'#cfe8f7',land:'#f4efe3',edge:'#9a8f78',txt:'#3a3326',city:'#c0392b',glow:false},{sea:'#0b3d4a',land:'#2f7d4f',edge:'#9be3b3',txt:'#eafff1',city:'#ffe08a',glow:false}];
  const my=l=>Math.log(Math.tan(Math.PI/4+Math.max(-83,Math.min(83,l))*Math.PI/360))*180/Math.PI;
  const sc=()=>256*Math.pow(2,z)/360;
  const X=lo=>(lo-lon0)*sc()+W/2,Y=la=>(my(lat0)-my(la))*sc()+H/2;
  function fit(){dpr=devicePixelRatio||1;W=innerWidth;H=innerHeight;cv.width=W*dpr;cv.height=H*dpr;g.setTransform(dpr,0,0,dpr,0,0);draw()}
  function ring(r,off){g.beginPath();for(let i=0;i<r.length;i++){const x=X(r[i][0]/20+off),y=Y(r[i][1]/20);i?g.lineTo(x,y):g.moveTo(x,y)}g.closePath()}
  function draw(){
    const th=T[theme];g.fillStyle=th.sea;g.fillRect(0,0,W,H);
    g.strokeStyle=th.edge+'22';g.lineWidth=1;const st=z<2?30:z<4?10:z<6?5:1;
    for(let lo=-180;lo<=180;lo+=st){const x=X(lo);g.beginPath();g.moveTo(x,0);g.lineTo(x,H);g.stroke()}
    for(let la=-80;la<=80;la+=st){const y=Y(la);g.beginPath();g.moveTo(0,y);g.lineTo(W,y);g.stroke()}
    const offs=[-360,0,360];
    g.lineJoin='round';
    offs.forEach(off=>{WORLD.forEach(c=>{c.p.forEach(r=>{ring(r,off);g.fillStyle=OPT.hl&&c.n===OPT.hl?th.edge+'55':th.land;if(th.glow){g.shadowColor=th.edge;g.shadowBlur=OPT.hl&&c.n===OPT.hl?18:6}g.fill();g.shadowBlur=0;g.strokeStyle=th.edge;g.lineWidth=OPT.hl&&c.n===OPT.hl?2:.8;g.stroke()})})});
    g.textAlign='center';g.textBaseline='middle';
    if(z>=2.6){g.fillStyle=th.txt+'aa';g.font='600 '+Math.min(15,9+z)+'px system-ui';WORLD.forEach(c=>{if(!c.cx)return;offs.forEach(off=>{const x=X(c.cx+off),y=Y(c.cy);if(x>-60&&x<W+60&&y>-20&&y<H+20)g.fillText(c.n,x,y)})})}
    const lim=z<2?1:z<4?2:3;
    CITIES.forEach(c=>{if(c.t>lim||c.t===9)return;offs.forEach(off=>{const x=X(c.lon+off),y=Y(c.lat);if(x<-30||x>W+30||y<-20||y>H+20)return;g.fillStyle=th.city;g.beginPath();g.arc(x,y,c.t===1?3.5:2.5,0,7);g.fill();if(z>=(c.t===1?1.8:c.t===2?3.8:5.5)){g.fillStyle=th.txt;g.font=(c.t===1?'600 ':'')+'12px system-ui';g.fillText(c.n,x,y-11)}})});
    if(route){const a=route[0],b=route[1],pts=arc(a,b,80);g.strokeStyle='#ff4d6d';g.lineWidth=3;g.setLineDash([9,7]);g.lineDashOffset=-t0/40;g.shadowColor='#ff4d6d';g.shadowBlur=10;g.beginPath();pts.forEach((p,i)=>{const x=X(p[1]+Math.round((lon0-p[1])/360)*360),y=Y(p[0]);i?g.lineTo(x,y):g.moveTo(x,y)});g.stroke();g.setLineDash([]);g.shadowBlur=0;const k=Math.floor((t0/40)%80),p=pts[k];g.fillStyle='#fff';g.beginPath();g.arc(X(p[1]+Math.round((lon0-p[1])/360)*360),Y(p[0]),5,0,7);g.fill()}
    marks.forEach(m=>{const x=X(m.lon+Math.round((lon0-m.lon)/360)*360),y=Y(m.lat);g.fillStyle='#ff4d6d';g.shadowColor='#ff4d6d';g.shadowBlur=14;g.beginPath();g.arc(x,y,7,0,7);g.fill();g.shadowBlur=0;g.fillStyle='#fff';g.beginPath();g.arc(x,y,2.6,0,7);g.fill();g.font='700 14px system-ui';g.fillStyle=th.txt;g.strokeStyle=th.sea;g.lineWidth=4;g.strokeText(m.name,x,y-18);g.fillText(m.name,x,y-18)});
    const km=40075*Math.cos(lat0*Math.PI/180)/(360*sc()),pick=[1,2,5,10,20,50,100,200,500,1000,2000,5000,10000].find(v=>v/km>70)||10000;g.fillStyle=th.txt;g.fillRect(14,H-26,pick/km,3);g.font='12px system-ui';g.textAlign='left';g.fillText(pick+' km',14,H-36);g.textAlign='center';
  }
  function arc(a,b,n){const r=Math.PI/180,A=[Math.cos(a.lat*r)*Math.cos(a.lon*r),Math.cos(a.lat*r)*Math.sin(a.lon*r),Math.sin(a.lat*r)],B=[Math.cos(b.lat*r)*Math.cos(b.lon*r),Math.cos(b.lat*r)*Math.sin(b.lon*r),Math.sin(b.lat*r)],d=Math.acos(Math.max(-1,Math.min(1,A[0]*B[0]+A[1]*B[1]+A[2]*B[2])))||1e-6,o=[];for(let i=0;i<=n;i++){const f=i/n,s1=Math.sin((1-f)*d)/Math.sin(d),s2=Math.sin(f*d)/Math.sin(d),x=s1*A[0]+s2*B[0],y=s1*A[1]+s2*B[1],zz=s1*A[2]+s2*B[2];o.push([Math.atan2(zz,Math.hypot(x,y))/r,Math.atan2(y,x)/r])}return o}
  WORLD.forEach(c=>{let best=null,ba=-1;c.p.forEach(r=>{let x0=1e9,x1=-1e9,y0=1e9,y1=-1e9;r.forEach(q=>{x0=Math.min(x0,q[0]);x1=Math.max(x1,q[0]);y0=Math.min(y0,q[1]);y1=Math.max(y1,q[1])});const a=(x1-x0)*(y1-y0);if(a>ba){ba=a;best=[(x0+x1)/40,(y0+y1)/40]}});if(best&&ba>4000){c.cx=best[0];c.cy=best[1]}});
  /* touch and mouse: drag to move, two fingers or wheel to zoom, double tap to zoom in */
  const ptr=new Map();let pd=0,lastTap=0;
  cv.addEventListener('pointerdown',e=>{cv.setPointerCapture(e.pointerId);ptr.set(e.pointerId,[e.clientX,e.clientY]);if(ptr.size===2){const v=[...ptr.values()];pd=Math.hypot(v[0][0]-v[1][0],v[0][1]-v[1][1])}const n=Date.now();if(n-lastTap<300&&ptr.size===1){z=Math.min(10,z+1);draw()}lastTap=n});
  cv.addEventListener('pointermove',e=>{if(!ptr.has(e.pointerId))return;const o=ptr.get(e.pointerId);if(ptr.size===1){const s=sc();lon0-=(e.clientX-o[0])/s;lat0=Math.max(-80,Math.min(80,lat0+(e.clientY-o[1])/s*Math.cos(lat0*Math.PI/180)));ptr.set(e.pointerId,[e.clientX,e.clientY])}else{ptr.set(e.pointerId,[e.clientX,e.clientY]);const v=[...ptr.values()],d=Math.hypot(v[0][0]-v[1][0],v[0][1]-v[1][1]);if(pd)z=Math.max(.8,Math.min(10,z+Math.log2(d/pd)));pd=d}draw()});
  const up=e=>{ptr.delete(e.pointerId);pd=0};cv.addEventListener('pointerup',up);cv.addEventListener('pointercancel',up);
  cv.addEventListener('wheel',e=>{e.preventDefault();z=Math.max(.8,Math.min(10,z-e.deltaY/300));draw()},{passive:false});
  document.getElementById('zi').onclick=()=>{z=Math.min(10,z+.8);draw()};document.getElementById('zo').onclick=()=>{z=Math.max(.8,z-.8);draw()};
  document.getElementById('th').onclick=()=>{theme=(theme+1)%3;document.body.dataset.t=theme;draw()};
  document.getElementById('q').onkeydown=e=>{if(e.key!=='Enter')return;const s=e.target.value.trim().toLowerCase();if(!s)return;let hit=CITIES.find(c=>c.n.toLowerCase()===s||c.b===s)||CITIES.find(c=>c.n.toLowerCase().startsWith(s)||(c.b&&c.b.startsWith(s)));if(hit){lon0=hit.lon;lat0=hit.lat;z=hit.t===3?7:6;marks=[{name:hit.n,lat:hit.lat,lon:hit.lon}];info.textContent=hit.n}else{const bn=OPT.bn&&OPT.bn[e.target.value.trim()],c=WORLD.find(w=>bn?w.n===bn:w.n.toLowerCase().indexOf(s)===0);if(c&&c.cx!=null){lon0=c.cx;lat0=c.cy;z=3.2;OPT.hl=c.n;info.textContent=c.n}else info.textContent='Not in the offline list'}draw()};
  info.textContent=OPT.title||'';
  addEventListener('resize',fit);fit();
  (function loop(t){t0=t;if(route)draw();requestAnimationFrame(loop)})(0);
}
const CSS='*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}html,body{margin:0;height:100%;overflow:hidden;font-family:system-ui,sans-serif;background:#06122b;color:#fff}canvas{position:fixed;inset:0;width:100%;height:100%;touch-action:none}#top{position:fixed;top:10px;left:10px;right:10px;display:flex;gap:8px;z-index:2}#q{flex:1;border:0;border-radius:999px;padding:12px 18px;font-size:16px;background:#fffffff0;color:#111;box-shadow:0 4px 18px #0006}.b{border:0;width:44px;height:44px;border-radius:50%;background:#fffffff0;color:#111;font-size:20px;box-shadow:0 4px 18px #0006}#side{position:fixed;right:10px;top:72px;display:flex;flex-direction:column;gap:8px;z-index:2}#info{position:fixed;left:10px;right:10px;bottom:34px;text-align:center;font-weight:700;text-shadow:0 1px 8px #000,0 0 3px #000;pointer-events:none;z-index:2}#note{position:fixed;left:0;right:0;bottom:6px;text-align:center;font-size:11px;opacity:.7;text-shadow:0 1px 4px #000;pointer-events:none;z-index:2}';
/* opts: {lat,lon,zoom,title,hl,marks:[{name,lat,lon}],route:[a,b]} */
function build(opts){
  const world=window.NOVA_WORLD||[];
  return '<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1,user-scalable=no"><title>Offline map</title><style>'+CSS+'</style></head><body data-t="0"><canvas id="c"></canvas><div id="top"><input id="q" placeholder="Search a country or city" autocomplete="off"><button class="b" id="th" title="Style">🎨</button></div><div id="side"><button class="b" id="zi">+</button><button class="b" id="zo">−</button></div><div id="info"></div><div id="note">Offline map: countries and cities. For streets, use Google Maps offline areas.</div><script>('+page.toString()+')('+JSON.stringify(world)+','+JSON.stringify(CITIES.filter(c=>c.t!==9))+','+JSON.stringify(Object.assign({bn:BN_COUNTRY},opts)).replace(/</g,'\\u003c')+');</'+'script></body></html>';
}
/* Turns a request into a map card text, or null when the request is not about a map or the place is unknown. */
window.novaMapFor=function(q){
  const s=String(q||'').trim();let m,a,b;
  const route=(x,y)=>{const A=find(x),B=find(y);if(!A||!B)return null;const km=dist(A,B);return{name:A.name+' → '+B.name,km,html:build({lat:(A.lat+B.lat)/2,lon:(Math.abs(A.lon-B.lon)>180?(A.lon+B.lon+360)/2:(A.lon+B.lon)/2),zoom:Math.max(1,Math.min(6,Math.log2(300/Math.max(Math.abs(A.lon-B.lon),Math.abs(A.lat-B.lat)*1.4,4)))),title:A.name+' → '+B.name+' · '+km.toLocaleString('en-US')+' km in a straight line',marks:[A,B].map(p=>({name:p.name,lat:p.lat,lon:p.lon})),route:[A,B]})}};
  let r=null;
  if((m=s.match(/^(?:what is the |what's the |show |tell me |)(?:distance|route|way|path)\s+(?:from\s+|between\s+)?(.+?)\s+(?:to|and)\s+(.+?)[?.!]*$/i)))r=route(m[1],m[2]);
  else if((m=s.match(/^(.+?)\s*থেকে\s*(.+?)\s*(?:পর্যন্ত\s*)?(?:কত দূর(?:ত্ব)?|দূরত্ব|রুট|পথ|রাস্তা)[?।.!]*$/)))r=route(m[1],m[2]);
  if(r)return{text:'[happy] '+r.name+': about '+r.km.toLocaleString('en-US')+' km in a straight line (flight distance). The map works with no internet.\n```html\n'+r.html+'\n```'};
  let place=null;
  if((m=s.match(/^(?:please\s+)?(?:show\s+(?:me\s+)?)?(?:the\s+)?(?:map of|map for|locate|find)\s+(.+?)(?:\s+on\s+(?:the\s+)?map)?[?.!]*$/i))||(m=s.match(/^(?:show|find|locate)\s+(.+?)\s+on\s+(?:the\s+)?map[?.!]*$/i))||(m=s.match(/^(.+?)\s*(?:এর|র)?\s*ম্যাপ(?:\s*(?:দেখাও|বানাও|খোলো|করো|ডিজাইন করো))?[।.!]*$/))||(m=s.match(/^(.+?)\s*(?:কে)?\s*ম্যাপে\s*(?:দেখাও|খোঁজো|খুঁজো|দেখো)[।.!]*$/)))place=find(m[1]);
  if(place){const html=build({lat:place.lat,lon:place.lon,zoom:place.zoom,title:place.name,hl:place.city?null:place.name,marks:place.city?[{name:place.name,lat:place.lat,lon:place.lon}]:[]});return{text:'[happy] Here is the map of '+place.name+'. It works with no internet. Drag to move, pinch to zoom, search for any country or city.\n```html\n'+html+'\n```'}}
  if(/^(?:please\s+)?(?:(?:make|design|create|show|draw|build)\s+(?:me\s+)?(?:a\s+|the\s+)?(?:world\s+)?map|world map|(?:একটা\s*)?(?:বিশ্ব|ওয়ার্ল্ড)?\s*ম্যাপ\s*(?:বানাও|ডিজাইন করো|দেখাও)|ম্যাপ ডিজাইন)/i.test(s))return{text:'[happy] Here is a world map you can use with no internet. Drag, pinch to zoom, search a country or city, and tap the palette for 3 styles.\n```html\n'+build({lat:25,lon:60,zoom:1.4,title:'World'})+'\n```'};
  return null;
};
window.novaMapFind=find;
})();
