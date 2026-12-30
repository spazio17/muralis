(function(){
function show(text,ok){if(!ok&&window.console){console.warn('Muralis: '+text);}else if(window.console){console.log('Muralis: '+text);}}
function tell(source,message){
if(!source){return;}
if(source.tagName!=='FORM'){source.classList.toggle('check-bad',!!message);source.title=message||'';return;}
var host=(source.closest&&(source.closest('.actions')||source.closest('header')))||source;
var banner=host.nextElementSibling;
if(!message){if(banner&&banner.classList.contains('banner')){banner.remove();}return;}
if(!banner||!banner.classList.contains('banner')){
banner=document.createElement('p');banner.className='banner bad';banner.setAttribute('role','alert');
banner.innerHTML='<span></span><button type="button" class="dismiss" aria-label="Close">&times;</button>';
banner.querySelector('.dismiss').addEventListener('click',function(){banner.remove();});
host.parentNode.insertBefore(banner,host.nextSibling);}
banner.firstChild.textContent=message;}
function encode(form){var parts=[];
Array.prototype.forEach.call(form.elements,function(el){
if(el.name){parts.push(encodeURIComponent(el.name)+'='+encodeURIComponent(el.value));}});
return parts.join('&');}
function send(query,label,source){
show(label+': sending...',true);
return fetch('/api/command',{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/x-www-form-urlencoded','Accept':'application/json'},body:query})
.then(function(r){return r.text();})
.then(function(text){var detail=text,ok=true,reason='';
try{var parsed=JSON.parse(text);
detail=parsed.status+(parsed.detail?': '+parsed.detail:'');
ok=parsed.status!=='rejected';reason=parsed.detail||'';}catch(ignored){}
show(label+': '+detail,ok);
tell(source,ok?'':'Not done: '+(reason||'the panel refused the request')+'.');})
.catch(function(){show(label+': no response. The device may be rebooting, shutting down, or off the network',false);
tell(source,'The panel did not answer; maybe rebooting or off the network.');});}
Array.prototype.forEach.call(document.querySelectorAll('form.cmd'),function(form){
form.addEventListener('submit',function(event){
event.preventDefault();
send(encode(form),form.elements.cmnd.value,form);});});
// It would otherwise submit the whole box to its own formaction.
var once=document.getElementById('open-once');
if(once){once.addEventListener('click',function(event){
event.preventDefault();
var box=once.form&&once.form.elements.dashboard_url;
send('cmnd=dashboard.open_once&url='+encodeURIComponent(box?box.value:''),'dashboard.open_once',once.form);});}
var auto=document.getElementById('auto-brightness');
if(auto){auto.addEventListener('change',function(){
// Marked as user-driven, or a stats poll landing before the panel applied the change would snap the
// box back.
auto.dataset.pending='1';
send('cmnd=display.auto_brightness&enabled='+(auto.checked?'1':'0'),'display.auto_brightness',auto)
.then(function(){setTimeout(function(){delete auto.dataset.pending;},1500);});});}
var orientation=document.getElementById('orientation');
if(orientation){orientation.addEventListener('change',function(){
orientation.dataset.pending='1';
send('cmnd=display.orientation&value='+encodeURIComponent(orientation.value),'display.orientation',orientation)
.then(function(){setTimeout(function(){delete orientation.dataset.pending;},1500);});});}
var slider=document.getElementById('brightness');
if(slider){var label=document.getElementById('brightness-value'),timer=null;
slider.addEventListener('input',function(){
label.textContent=slider.value+'%';
// Without this the five-second poll would yank the thumb back mid-drag.
slider.dataset.pending='1';
clearTimeout(timer);
timer=setTimeout(function(){
send('cmnd=display.brightness&percent='+slider.value,'display.brightness',slider)
.then(function(){setTimeout(function(){delete slider.dataset.pending;},1500);});},250);});}
})();
document.addEventListener('click',function(e){var b=e.target&&e.target.closest?e.target.closest('[data-confirm]'):null;
if(b&&!window.confirm(b.getAttribute('data-confirm'))){e.preventDefault();e.stopImmediatePropagation();}},true);
