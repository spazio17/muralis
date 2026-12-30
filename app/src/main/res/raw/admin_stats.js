(function(){
var target=document.getElementById('stats');
function show(text){if(target){target.textContent=text;}}
function mb(kb){return kb==null?'--':Math.round(kb/1024)+'M';}
function num(v,d){return v==null?'--':v.toFixed(d||0);}
function usedPercent(u,t){return u==null||!t?'--':Math.round(100*u/t)+'%';}
function dur(ms){if(ms==null||ms<0){return '--';}
var s=Math.floor(ms/1000),d=Math.floor(s/86400),h=Math.floor(s%86400/3600),m=Math.floor(s%3600/60);
return d>0?(d+'d'+h+'h'):(h>0?(h+'h'+m+'m'):(m+'m'));}
// A poll that left before a press here carries the state from before it, so only a poll sent after
// the press repaints the box.
var fleetJoinShown=false,fleetName='',fleetJoinAt=0,pollSentAt=0;
function fleetJoinPaint(j){
var member=document.getElementById('fleet-member');
if(!j||!member){return;}
fleetName=j.fleet||'';
if(member.textContent!==j.member_line){member.textContent=j.member_line;}
var join=document.getElementById('fleet-join-open'),leave=document.getElementById('fleet-leave');
join.hidden=j.member;join.disabled=!j.can_join;
if(leave){leave.hidden=!j.member;}
var box=document.getElementById('fleet-join');box.hidden=!fleetJoinShown;
if(!fleetJoinShown){return;}
var code=document.getElementById('fleet-join-code'),qr=document.getElementById('fleet-join-qr');
if(code.textContent!==j.code){code.textContent=j.code;}code.hidden=!j.code;
var detail=document.getElementById('fleet-join-detail');detail.textContent=j.code?j.detail:'';detail.hidden=!j.code;
var line=document.getElementById('fleet-join-line');if(line.textContent!==j.line){line.textContent=j.line;}
var src=j.qr&&j.code?'/api/fleet/code.svg?c='+encodeURIComponent(j.code+' '+j.detail):'';
if(qr.getAttribute('data-src')!==src){qr.setAttribute('data-src',src);if(src){qr.src=src;}else{qr.removeAttribute('src');}}
qr.hidden=!src;
var fullJoin=document.querySelector('[data-qr-full="fleet-join-qr"]');if(fullJoin){fullJoin.hidden=!src;}
var left=document.getElementById('fleet-join-left');if(left.textContent!==(j.left||'')){left.textContent=j.left||'';}left.hidden=!j.left;
document.getElementById('fleet-join-new').hidden=j.member||!!j.code||j.locked||!j.can_join;
var close=document.getElementById('fleet-join-close');
if(j.member&&fleetJoinClosing<0){fleetJoinClosing=5;fleetJoinTick(close);}
if(!j.member&&fleetJoinClosing>=0){fleetJoinClosing=-1;close.textContent='Close';}}
var fleetJoinClosing=-1;
function fleetJoinTick(close){
if(fleetJoinClosing<0||!fleetJoinShown){fleetJoinClosing=-1;close.textContent='Close';return;}
if(fleetJoinClosing===0){fleetJoinClosing=-1;close.textContent='Close';fleetJoinShown=false;fleetJoinPost('/api/fleet/code/close');return;}
close.textContent='Close ('+fleetJoinClosing+')';fleetJoinClosing--;setTimeout(function(){fleetJoinTick(close);},1000);}
function fleetJoinPost(path){
var error=document.getElementById('fleet-error');error.hidden=true;fleetJoinAt=Date.now();
return fetch(path,{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/x-www-form-urlencoded','Accept':'application/json'},body:''})
.then(function(r){
if(r.status===401||r.status===403){throw new Error('Not done: this browser was not authorised. Reload the page to sign in again.');}
if(r.status===429){throw new Error('Not done: the panel is refusing this machine after too many failed sign-ins. Wait a minute, then reload.');}
if(!r.ok){throw new Error('Not done: the panel answered '+r.status+'.');}
return r.json();})
.then(fleetJoinPaint)
.catch(function(e){error.textContent=e&&e.message&&e.message.indexOf('Not done')===0?e.message:'The panel did not answer; maybe rebooting or off the network.';error.hidden=false;});}
if(document.getElementById('fleet-join-open')){
document.getElementById('fleet-join-open').addEventListener('click',function(){fleetJoinShown=true;fleetJoinPost('/api/fleet/code');});
document.getElementById('fleet-join-new').addEventListener('click',function(){fleetJoinPost('/api/fleet/code');});
document.getElementById('fleet-join-close').addEventListener('click',function(){fleetJoinShown=false;fleetJoinPost('/api/fleet/code/close');});
if(document.getElementById('fleet-leave'))document.getElementById('fleet-leave').addEventListener('click',function(){
if(!window.confirm('Leave the fleet '+fleetName+'?\n\nThis panel stops trusting the fleet\'s panels and keeps the current settings. Joining again takes a new code, and the panel then belongs to no group.')){return;}
fleetJoinPost('/api/fleet/leave');});}
function render(data){
var sys=data.system||{},run=data.runtime||{},bat=data.battery||{},net=data.network||{},mem=data.memory||{},cfg=data.config||{};
if(window.muralisDashboardShows){window.muralisDashboardShows(cfg.dashboard_shows);}
// Keep the rows and their order in step with SystemStats.formatOverlayHtml.
var lines=[];
lines.push('CPU  '+num(sys.cpu_busy_percent)+'%'+(sys.cpu_max_frequency_khz!=null?'   '+(sys.cpu_max_frequency_khz/1000000).toFixed(2)+'GHz':'')+(sys.load_average?'   load '+num(sys.load_average[0],2):''));
lines.push('RAM  '+mb(sys.mem_used_kb)+'/'+mb(sys.mem_total_kb)+'   '+usedPercent(sys.mem_used_kb,sys.mem_total_kb)+(mem.low?'   LOW MEMORY':''));
lines.push('ZRAM '+mb(sys.swap_used_kb)+'/'+mb(sys.swap_total_kb));
lines.push('TEMP '+num(sys.cpu_temperature_c,1)+'C cpu   '+num(sys.gpu_temperature_c,1)+'C gpu');
var pw=data.power||{};
lines.push(bat.present===false?'MAINS'+(pw.volts!=null?' '+pw.volts.toFixed(1)+'V':'')+(pw.watts!=null?' '+pw.watts.toFixed(1)+'W':''):'BAT  '+(bat.percent==null?'--':Math.round(bat.percent)+'%')+(bat.charge_state?' '+bat.charge_state:''));
lines.push('IP   '+(net.ip_address||'--')+'   '+(net.wifi_rssi_dbm!=null?net.wifi_rssi_dbm+'dBm':'--'));
lines.push('WEB  '+(run.renderer_deaths!=null?run.renderer_deaths:'--')+' deaths'+'   '+(run.last_renderer_death_ago_ms!=null&&run.last_renderer_death_ago_ms>=0?dur(run.last_renderer_death_ago_ms)+' ago':'never')+'   '+(run.recycles||0)+' recycles');
lines.push('UP   '+dur(data.app_uptime_ms));
if(run.last_page_error){lines.push('ERR  '+run.last_page_error);}
var auto=document.getElementById('auto-brightness');
if(auto&&!auto.dataset.pending&&cfg.auto_brightness!=null){auto.checked=cfg.auto_brightness;}
var requestedAt=0;
function localWins(el,value){var local=window.muralisLocal&&el.dataset.setting?window.muralisLocal[el.dataset.setting]:null;
if(!local){return false;}
var same=el.type==='checkbox'?((value===true||value==='1'||value==='true')===(local.value==='1')):String(value)===String(local.value);
if(same){delete window.muralisLocal[el.dataset.setting];return false;}
return local.at>requestedAt||Date.now()-local.at<20000;}
function followRadios(name,value){var el=value==null?null:document.querySelector('input[name="'+name+'"][value="'+value+'"]');
if(!el||el.checked||el.disabled||localWins(el,value)){return;}
var group=el.closest?el.closest('.radios'):null;if(group&&group.dataset.pending){return;}
el.checked=true;}
function follow(id,value){var el=document.getElementById(id);
if(!el||el.disabled||el.dataset.pending||value==null||localWins(el,value)){return;}
var typing=el.tagName==='INPUT'&&el.type!=='checkbox'&&document.activeElement===el;
if(typing){return;}
var text=el.tagName==='INPUT'&&el.type!=='checkbox'&&el.type!=='radio';
if(text&&el.classList.contains('check-bad')){
if(el.dataset.heldOver===undefined){el.dataset.heldOver=String(value);return;}
if(el.dataset.heldOver===String(value)){return;}}
delete el.dataset.heldOver;
if(el.type==='checkbox'){el.checked=value;}else if(el.value!==String(value)){el.value=String(value);}
el.classList.remove('check-bad');el.title='';
var refused=el.closest&&el.closest('.field')?el.closest('.field').querySelector('.support.refused'):null;
if(refused){refused.parentNode.removeChild(refused);}}
var disp=data.display||{};
follow('stats-overlay',cfg.stats_overlay);
follow('volume-buttons-disabled',cfg.volume_buttons_disabled);
follow('esphome',cfg.esphome);
var eh=document.getElementById('esphome-state');
if(eh&&cfg.esphome_state!=null&&eh.textContent!==cfg.esphome_state+'.'){eh.textContent=cfg.esphome_state+'.';}
follow('f-device_id',cfg.device_id);
var sub=document.querySelector('header.appbar .sub');
if(sub&&cfg.device_id&&document.getElementById('f-device_id')&&sub.textContent!==cfg.device_id){sub.textContent=cfg.device_id;}
var sensors=data.sensors||{};
Object.keys(sensors).forEach(function(id){var one=sensors[id]||{};
follow('sensor-'+id,one.enabled);follow('sensor-'+id+'-page',one.enabled);
var home=document.querySelector('#sensors-home li[data-id="'+id+'"]');
if(home&&!one.active){home.remove();}
['sensor-'+id+'-value','sensor-'+id+'-page-value'].forEach(function(vid){var out=document.getElementById(vid);
if(out){out.textContent=one.reading||'';}});
if(id==='camera_motion'&&one.attributes){follow('opt-camera_motion',one.attributes.detecting);follow('opt-camera_mqtt',one.attributes.pictures);}
});
var beaconLines=data.beacon_lines||{};
Array.prototype.forEach.call(document.querySelectorAll('[data-beacon]'),function(el){
var line=beaconLines[el.getAttribute('data-beacon')];if(line!=null&&el.textContent!==line){el.textContent=line;}});
var autos=data.automations||[];
autos.forEach(function(rule){follow('automation-'+rule.id,rule.enabled);
var home=document.querySelector('#automations-home li[data-id="'+rule.id+'"]');
if(home&&!rule.enabled){home.remove();}});
var sums=data.summaries||{};
Array.prototype.forEach.call(document.querySelectorAll('[data-sum]'),function(el){
var line=sums[el.getAttribute('data-sum')];if(line!=null&&el.textContent!==line){el.textContent=line;}});
follow('orientation',cfg.orientation);
follow('display-off-method',cfg.display_off_method);
var light=data.light||{};
follow('status-light',light.on);
follow('status-light-color',light.color);
var fst=document.getElementById('fleet-state');
if(fst&&cfg.fleet_state!=null){if(fst.textContent!==cfg.fleet_state){fst.textContent=cfg.fleet_state;}fst.classList.toggle('bad',!cfg.fleet_listening);}
if(pollSentAt>fleetJoinAt){fleetJoinPaint(cfg.fleet_join);}
var dn=document.getElementById('display-off-note');
if(dn&&disp.off_method_reason!=null){dn.textContent=disp.off_method_warning?disp.off_method_reason:'';dn.hidden=!disp.off_method_warning;}
var ss=data.ambient||{};
followRadios('opt-ambient_mode',ss.mode);
follow('ambient-album',ss.album==null?'':ss.album);
var sp=document.getElementById('ambient-page');
if(sp&&ss.mode!=null){sp.dataset.mode=ss.mode;}
if(window.muralisScreensaverFields){window.muralisScreensaverFields();}
follow('ambient-idle',ss.start_after_seconds);
follow('ambient-off',ss.off_seconds);
follow('ambient-url',ss.url);
follow('ambient-dim',ss.dim_percent);
follow('ambient-on-wake',ss.on_wake);
follow('ambient-picture-s',ss.picture_seconds);
follow('ambient-transition',ss.transition);
follow('ambient-shuffle',ss.shuffle);
follow('ambient-one',ss.one_per_start);
follow('ambient-credit',ss.credit);
follow('ambient-corner',ss.credit_corner);
if(window.muralisScreensaverFields){window.muralisScreensaverFields();}
var sn=document.getElementById('ambient-note');
if(sn&&ss.summary!=null){sn.textContent=ss.summary;sn.classList.toggle('bad',ss.problem!=null);}
var so=document.getElementById('ambient-pictures-note');
if(so&&ss.pictures_state!=null){var pic=ss.picture&&ss.picture.title?' Showing: '+ss.picture.title+(ss.picture.credit?' ('+ss.picture.credit+')':'')+'.':'';
so.textContent=ss.pictures_state+pic;so.classList.toggle('bad',ss.pictures_problem!=null);}
// A dark panel reports zero, below this slider's 1% floor.
var sl=document.getElementById('brightness');
if(sl&&!sl.dataset.pending&&disp.brightness_percent!=null&&disp.source!=='display_off'){
sl.value=disp.brightness_percent;
var lbl=document.getElementById('brightness-value');
if(lbl){lbl.textContent=disp.brightness_percent+'%';}}
var md=document.getElementById('brightness-mode');
if(md&&disp.source){md.textContent='('+(disp.source==='display_off'?'display off':disp.source==='ambient'?'ambient':(disp.auto?'automatic':'manual'))+')';}
if(sl&&disp.auto!=null){sl.disabled=!!disp.auto;}
show(lines.join('\n'));
var battery=document.getElementById('chip-battery');
if(battery){var pct=bat.present===false?null:bat.percent,mains=bat.present===false;
battery.textContent=mains?'mains':(pct==null?'--':Math.round(pct)+'%')+(bat.charge_state?' '+bat.charge_state:'');
var fillEl=document.getElementById('chip-battery-fill'),top=5.9,bottom=20.1,frac=pct==null?0:Math.max(0,Math.min(100,pct))/100;
fillEl.setAttribute('height',((bottom-top)*frac).toFixed(2));
fillEl.setAttribute('y',(bottom-(bottom-top)*frac).toFixed(2));
var low=pct!=null&&pct<15&&!bat.plugged,tone=low?'var(--bad)':'var(--text)';
document.getElementById('chip-battery-icon').style.color=tone;
battery.style.color=tone;
battery.parentNode.title=mains?'no battery, mains powered':'battery'+(bat.charge_state?', '+bat.charge_state:'');
var addr=document.getElementById('chip-address');
addr.textContent=net.ip_address||'--';
addr.parentNode.title='address of this panel on the network';
var ram=document.getElementById('chip-ram');
ram.textContent=(sys.mem_used_kb&&sys.mem_total_kb?Math.round(100*sys.mem_used_kb/sys.mem_total_kb)+'%':'--');
ram.parentNode.title='memory in use';
var cpu=document.getElementById('chip-cpu');
cpu.textContent=num(sys.cpu_busy_percent)+'%';
cpu.parentNode.title='processor load';}}
// Every poll without usable credentials is an authentication failure to AuthThrottle, and a fixed
// retry would lock this machine out for longer and longer.
var fails=0,shown=false,stopped=false;
function stop(text){stopped=true;show(text);}
// The per-host connection cap refuses polls as a normal event, so the figures stay.
function note(text){if(!target){return;}
var el=document.getElementById('stats-stale');
if(!el){el=document.createElement('p');el.id='stats-stale';el.className='hint';
target.parentNode.insertBefore(el,target.nextSibling);}
el.textContent=text;}
function clearNote(){var el=document.getElementById('stats-stale');
if(el){el.parentNode.removeChild(el);}}
function again(){if(stopped){return;}
clearTimeout(pollTimer);pollTimer=setTimeout(poll,fails?Math.min(60000,5000*Math.pow(2,Math.min(fails,4))):5000);}
function ok(){fails=0;shown=true;clearNote();again();}
function bad(text){fails++;
if(shown){note(text+'; showing the last reading');}else{show(text);}
again();}
var pollTimer=null;
window.muralisPollSoon=function(){if(stopped){return;}clearTimeout(pollTimer);pollTimer=setTimeout(poll,300);};
function editingIn(root){var a=document.activeElement;
if(root.querySelector('form[data-draft]')){return true;}
if(a&&root.contains(a)&&(a.tagName==='TEXTAREA'||a.tagName==='SELECT'||(a.tagName==='INPUT'&&a.type!=='checkbox'&&a.type!=='radio'))){return true;}
return Array.prototype.some.call(root.querySelectorAll('input,select,textarea'),function(el){
if(el.hasAttribute('data-setting')||el.type==='hidden'||el.offsetParent===null){return false;}
if(el.type==='checkbox'||el.type==='radio'){return el.checked!==el.defaultChecked;}
if(el.tagName==='SELECT'){return Array.prototype.some.call(el.options,function(o){return o.selected!==o.defaultSelected;});}
return el.value!==el.defaultValue;});}
var swapping=false;
function refreshLists(lists){if(!lists||swapping){return;}
var stale=Array.prototype.filter.call(document.querySelectorAll('[data-lists-kind]'),function(el){
var want=lists[el.getAttribute('data-lists-kind')];return want&&want!==el.getAttribute('data-lists')&&!editingIn(el);});
if(!stale.length){return;}
swapping=true;
fetch(location.href,{credentials:'same-origin'}).then(function(r){return r.ok?r.text():null;}).then(function(html){
if(html===null){return;}
var doc=new DOMParser().parseFromString(html,'text/html');
stale.forEach(function(el){var fresh=doc.getElementById(el.id);if(!fresh||editingIn(el)){return;}
el.innerHTML=fresh.innerHTML;el.setAttribute('data-lists',fresh.getAttribute('data-lists')||'');});
if(window.muralisBindEditors){window.muralisBindEditors(document);}
document.dispatchEvent(new Event('muralis-lists'));})
.catch(function(){}).then(function(){swapping=false;});}
function poll(){requestedAt=Date.now();pollSentAt=requestedAt;fetch('/api/stats',{credentials:'same-origin'})
.then(function(r){
if(r.status===401||r.status===403){stop('stats unavailable: this browser was not authorised. Reload the page to sign in again.');return null;}
if(r.status===429){stop('stats unavailable: the panel is refusing this machine after too many failed sign-ins. Wait a minute, then reload.');return null;}
if(!r.ok){throw new Error('HTTP '+r.status);}
return r.json();})
.then(function(data){if(data===null){return;}
// The data arrived, so a bug in render() is not the panel being unreachable.
try{render(data);refreshLists(data.lists);}catch(e){shown=false;fails=0;clearNote();
show('stats received but could not be displayed: '+e.message);
if(window.console){console.error('Muralis: stats render failed',e);}
again();return;}
ok();})
.catch(function(error){if(stopped){return;}
bad('stats unavailable: '+((error&&error.message)||'no response'));});}
poll();
})();
(function(){
var target=document.getElementById('log'),bar=document.getElementById('logbar');
if(!target||!bar){return;}
var stopped=false,fails=0,level='V',own=true,query='',paused=false,since='',lines=[],pollTimer=null;
// By the line's text, not by time: the served time is HH:MM:SS, so a Clear before midnight would
// hide every line after it.
function firstShown(){if(!since){return 0;}
for(var i=lines.length-1;i>=0;i--){if(lines[i].text===since){return i+1;}}return 0;}
var pause=document.getElementById('log-pause'),box=document.getElementById('log-q'),count=document.getElementById('log-count');
function url(){return '/api/log?level='+level+(own?'&own=1':'');}
function paint(){
var atEnd=target.scrollHeight-target.scrollTop-target.clientHeight<24,q=query.toLowerCase();
var frag=document.createDocumentFragment(),n=0;
lines.slice(firstShown()).forEach(function(l){
if(q&&l.text.toLowerCase().indexOf(q)<0){return;}
var s=document.createElement('span');s.className='lv-'+l.level;
var head=document.createElement('b');head.textContent=l.text.slice(0,l.colon);
s.appendChild(head);s.appendChild(document.createTextNode(l.text.slice(l.colon)+'\n'));
frag.appendChild(s);n++;});
target.textContent='';target.appendChild(frag);
count.textContent=n+' of '+lines.length;
if(atEnd){target.scrollTop=target.scrollHeight;}}
function parse(text){return text.split('\n').filter(Boolean).map(function(t){
var colon=t.indexOf(': ',11);
return {level:t.charAt(10)==='/'&&'VDIWEF'.indexOf(t.charAt(9))>=0?t.charAt(9):'I',colon:colon<0?t.length:colon+1,text:t};});}
function again(){if(stopped){return;}
clearTimeout(pollTimer);pollTimer=setTimeout(poll,fails?Math.min(60000,5000*Math.pow(2,Math.min(fails,4))):5000);}
function poll(){fetch(url(),{credentials:'same-origin'})
.then(function(r){
if(r.status===401||r.status===403||r.status===429){stopped=true;return null;}
if(!r.ok){throw new Error('HTTP '+r.status);}
return r.text();})
.then(function(text){if(text===null){return;}
fails=0;
if(!paused){lines=parse(text);paint();}
again();})
.catch(function(){fails++;again();});}
// The line Clear was pressed on may not be in the new tail at all.
bar.querySelectorAll('.lvl').forEach(function(b){b.addEventListener('click',function(){
level=b.dataset.level;own=b.dataset.own==='1';since='';
bar.querySelectorAll('.lvl').forEach(function(o){o.setAttribute('aria-pressed',String(o===b));});
poll();});});
box.addEventListener('input',function(){query=box.value;paint();});
pause.addEventListener('click',function(){paused=!paused;
pause.title=paused?'Follow':'Pause';pause.setAttribute('aria-label',pause.title);
pause.classList.toggle('on',paused);if(!paused){poll();}});
document.getElementById('log-copy').addEventListener('click',function(){
var text=target.textContent;
if(navigator.clipboard&&navigator.clipboard.writeText){navigator.clipboard.writeText(text);return;}
var range=document.createRange();range.selectNodeContents(target);var sel=getSelection();sel.removeAllRanges();sel.addRange(range);document.execCommand('copy');sel.removeAllRanges();});
// The object URL is let go a moment after the click, since Firefox can drop a download whose URL is
// revoked in the same tick.
document.getElementById('log-download').addEventListener('click',function(){
fetch(url(),{credentials:'same-origin'}).then(function(r){if(!r.ok){throw new Error('HTTP '+r.status);}return r.text();}).then(function(text){
var a=document.createElement('a');a.href=URL.createObjectURL(new Blob([text],{type:'text/plain'}));
a.download='muralis-log-'+new Date().toISOString().slice(0,19).split(':').join('-')+'.txt';
document.body.appendChild(a);a.click();document.body.removeChild(a);setTimeout(function(){URL.revokeObjectURL(a.href);},1000);})
.catch(function(e){logNote('Not downloaded: '+(e&&e.message?e.message:'no answer from the panel'));});});
function logNote(text){var el=document.getElementById('log-note');
if(!el){el=document.createElement('p');el.id='log-note';el.className='hint bad';target.parentNode.insertBefore(el,target.nextSibling);}
el.textContent=text;setTimeout(function(){if(el.parentNode){el.parentNode.removeChild(el);}},5000);}
document.getElementById('log-clear').addEventListener('click',function(){
since=lines.length?lines[lines.length-1].text:since;paint();});
poll();
})();
(function(){
var start=document.getElementById('fleet-invite-open');if(!start){return;}
var box=document.getElementById('fleet-invite-box'),qr=document.getElementById('fleet-invite-qr');
var error=document.getElementById('fleet-invite-error'),timer=0;
var full=document.querySelector('[data-qr-full="fleet-invite-qr"]');
function inviteSet(id,text){var el=document.getElementById(id);if(el.textContent!==text){el.textContent=text;}el.hidden=!text;}
function invitePaint(j,shown){
var opened=!!j.open;
if(shown||opened){box.hidden=false;}
if(opened&&!qr.getAttribute('src')){qr.src='/api/fleet/invite.svg?t='+Date.now();}
if(!opened){qr.removeAttribute('src');}
qr.hidden=!opened;if(full){full.hidden=!opened;}
inviteSet('fleet-invite-left',j.left||'');inviteSet('fleet-invite-line',opened?'':(j.result||''));
document.getElementById('fleet-invite-cancel').hidden=!opened;
// A second press would replace the one being scanned.
start.hidden=opened;
if(!opened){clearInterval(timer);timer=0;}}
function inviteCall(method,path,shown){
error.hidden=true;
return fetch(path,{method:method,credentials:'same-origin',headers:{'Content-Type':'application/x-www-form-urlencoded','Accept':'application/json'},body:method==='POST'?'':undefined})
.then(function(r){
if(r.status===401||r.status===403){throw new Error('Not done: this browser was not authorised. Reload the page to sign in again.');}
return r.json().then(function(j){if(!r.ok){throw new Error(j.detail||('Not done: the panel answered '+r.status+'.'));}return j;});})
.then(function(j){invitePaint(j,shown);if(j.open&&!timer){timer=setInterval(function(){inviteCall('GET','/api/fleet/invite',false);},2000);}})
.catch(function(e){error.textContent=e&&e.message?e.message:'The panel did not answer; maybe rebooting or off the network.';error.hidden=false;});}
function inviteOpen(){qr.removeAttribute('src');inviteCall('POST','/api/fleet/invite',true);}
start.addEventListener('click',inviteOpen);
document.getElementById('fleet-invite-cancel').addEventListener('click',function(){inviteCall('POST','/api/fleet/invite/cancel',false).then(function(){box.hidden=true;});});
inviteCall('GET','/api/fleet/invite',false);
})();
