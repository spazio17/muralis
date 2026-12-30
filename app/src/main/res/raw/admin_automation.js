// Without scripting every drawn box is shown and the server reads the right one.
(function(){
function each(root,selector,fn){Array.prototype.forEach.call(root.querySelectorAll(selector),fn);}
function box(el){return el?el.parentNode:null;}
function show(el,on){var b=box(el);if(b){b.classList.toggle('gone',!on);}}
function label(el,text){var b=box(el);if(!b){return;}var l=b.querySelector('label');if(l){l.textContent=text;}}
// The ticked radio becomes the default too, so the stats poll does not take the tick for an edit.
function pick(row,chosen){var checked=null;
each(row,'.events',function(group){var on=group.getAttribute('data-sensor')===chosen;
group.classList.toggle('on',on);
if(on){var c=group.querySelector('input:checked');
if(!c){var first=group.querySelector('input');if(first){first.checked=true;first.defaultChecked=true;c=first;}}
checked=c;}});
return checked;}
function painter(row){var p=row.getAttribute('data-p');
function f(name){return row.querySelector('[name="'+p+'_'+name+'"]');}
if(row.classList.contains('when')){return whenPainter(row,f);}
if(row.classList.contains('step')){return null;}
return conditionPainter(row,f);}
function whenPainter(row,f){
var sensor=f('sensor'),level=f('level'),at=f('at'),minutes=f('minutes'),tag=f('tag');
var camera=f('camera_tag'),cooldown=f('cooldown'),text=f('match_text');
var lastEvent;
return function(){
var checked=pick(row,sensor?sensor.value:'');
var hasLevel=!!checked&&checked.hasAttribute('data-level');
var unit=hasLevel?checked.getAttribute('data-level'):'';
show(level,hasLevel&&unit!=='time');
show(at,unit==='time');
if(hasLevel&&unit!=='time'){label(level,unit?'Level ('+unit+')':'Level');}
show(minutes,!!(checked&&checked.getAttribute('data-holds')));
var tagged=!!(checked&&checked.getAttribute('data-tag')),cam=!!(checked&&checked.getAttribute('data-camera'));
// The event the editor opened with keeps its stored wait.
var cools=!!(checked&&checked.getAttribute('data-cools'));
show(tag,tagged&&!cam);show(camera,cam);show(cooldown,cools);
if(cooldown&&cools&&lastEvent!==undefined&&checked!==lastEvent){cooldown.value=checked.getAttribute('data-cooldown');}
lastEvent=checked;
show(text,!!(checked&&checked.getAttribute('data-text')));};}
function conditionPainter(row,f){
var sensor=f('sensor'),level=f('level'),text=f('text');
return function(){
var checked=pick(row,sensor?sensor.value:'');
var hasLevel=!!checked&&checked.hasAttribute('data-level');
var unit=hasLevel?checked.getAttribute('data-level'):'';
show(level,hasLevel);
if(hasLevel){label(level,unit?'Level ('+unit+')':'Level');}
show(text,!!(checked&&checked.getAttribute('data-text')));};}
function bind(root){
each(root,'form.automation',function(form){
if(form.dataset.bound){return;}
form.dataset.bound='1';
var paints=[];
each(form,'[data-p]',function(row){var paint=painter(row);if(paint){row.muralisPaint=paint;paints.push(paint);}});
form.addEventListener('change',function(e){var row=e.target.closest('[data-p]');if(!row){return;}
var choose=e.target.matches('select[name$="_sensor"],select[name$="_action"]')?row.querySelector('button.choose'):null;
if(choose){choose.click();}else if(row.muralisPaint){row.muralisPaint();}});
paints.forEach(function(paint){paint();});
// The answer is read through a template, which parses as this page does. form.id would be the
// hidden input named id.
form.addEventListener('submit',function(e){var b=e.submitter;
if(!b||b.name!=='op'||b.dataset.posted||!window.fetch){return;}
e.preventDefault();
if(form.dataset.busy){return;}form.dataset.busy='1';
var body=new FormData(form);body.append('op',b.value);
var target=b.getAttribute('formaction')||form.action,hash=target.split('#')[1];
fetch(target.split('#')[0],{method:'POST',body:new URLSearchParams(body),credentials:'same-origin'})
.then(function(r){return r.text();}).then(function(html){
var answer=document.createElement('template');answer.innerHTML=html;
var fresh=answer.content.getElementById(form.getAttribute('id'));
if(!fresh){post();return;}
var parent=form.parentNode,swapped=document.importNode(fresh,true);form.replaceWith(swapped);bind(parent);
var landed=hash&&document.getElementById(hash);if(landed){landed.scrollIntoView({block:'nearest'});}
var same=swapped.querySelector('button[name=op][value="'+b.value+'"]:not([disabled])');if(same){same.focus({preventScroll:true});}})
.catch(post);
// Pressed again, unintercepted, so the server still gets the op and nothing is saved by mistake.
function post(){b.dataset.posted='1';b.click();}});
});}
window.muralisBindEditors=bind;
bind(document);
var changed=false,leaving=false;
function editor(){return document.querySelector('.detail>.pane:not([hidden]) form.automation')||document.querySelector('form.automation');}
function dirty(){var open=editor();return !leaving&&!!open&&(changed||!!open.dataset.draft);}
document.addEventListener('input',function(e){if(e.target.closest('form.automation')){changed=true;}});
document.addEventListener('change',function(e){if(e.target.closest('form.automation')){changed=true;}});
document.addEventListener('submit',function(e){if(!e.defaultPrevented&&e.target.matches('form.automation')){leaving=true;}});
document.addEventListener('click',function(e){
if(!dirty()||e.target.closest('input,button,label,select')){return;}
var id=editor().querySelector('input[name=id]').value,row=e.target.closest('.nav li[data-id]');
var away=(row&&row.dataset.id!==id)||(id&&e.target.closest('.nav a[href="/automation"]'))||e.target.closest('form.automation a[href="/automations"]');
if(!away){return;}
if(window.confirm('Discard your changes?')){leaving=true;}else{e.preventDefault();e.stopImmediatePropagation();}},true);
window.addEventListener('beforeunload',function(e){if(dirty()){e.preventDefault();e.returnValue='';}});
// A refused save answers under /api/automations/save, and a reload there would post the form again.
if(location.pathname.indexOf('/api/')===0&&history.replaceState&&document.querySelector('form.automation')){
// One selector with both would take the first form in page order, a hidden pane's.
var shown=document.querySelector('.detail>.pane:not([hidden]) form.automation')||document.querySelector('form.automation'),
    hidden=shown?shown.querySelector('input[name=id]'):null;
history.replaceState(null,'',(hidden&&hidden.value?'/automation?id='+encodeURIComponent(hidden.value):'/automation')+location.hash);}
})();
