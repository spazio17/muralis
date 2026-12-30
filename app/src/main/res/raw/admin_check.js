// On blur, not on input, since these checks touch the network. POST, not GET: the check makes the
// panel connect to an address the caller chose, so it sits behind the same cross-site gate as the
// commands.
(function(){
var checks=[
{name:'http_port',kind:'http_port'},
{name:'fleet_port',kind:'fleet_port'},
{name:'dashboard_url',kind:'dashboard_url'},
{name:'mqtt_host',kind:'mqtt_host'}];
// Per field, so a slow probe on a dead host cannot repaint a value corrected since.
var generation={};
function verdict(el,ok,detail,reason){
el.classList.remove('check-ok','check-bad');
el.classList.add(ok?'check-ok':'check-bad');
el.title=(detail||'')+(reason?' ('+reason+')':'');}
function clear(el){
el.classList.remove('check-ok','check-bad');
el.title='';}
function run(el,kind){
var mine=(generation[kind]||0)+1;
generation[kind]=mine;
if(el.value.trim()===''){clear(el);return;}
var body='kind='+encodeURIComponent(kind)+'&value='+encodeURIComponent(el.value);
if(kind==='mqtt_host'){
var portEl=document.querySelector('input[name="mqtt_port"]');
if(portEl){body+='&port='+encodeURIComponent(portEl.value);}}
fetch('/api/check',{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:body})
.then(function(r){return r.json();})
.then(function(result){if(generation[kind]===mine){verdict(el,result.ok===true,result.detail,result.reason);}})
// No answer is not a red field: the device may be rebinding or rebooting.
.catch(function(){if(generation[kind]===mine){clear(el);}});}
checks.forEach(function(check){
var el=document.querySelector('input[name="'+check.name+'"]');
if(el){el.addEventListener('blur',function(){run(el,check.kind);});}});
var mqttPort=document.querySelector('input[name="mqtt_port"]');
var mqttHost=document.querySelector('input[name="mqtt_host"]');
if(mqttPort&&mqttHost){mqttPort.addEventListener('blur',function(){run(mqttHost,'mqtt_host');});}
})();
