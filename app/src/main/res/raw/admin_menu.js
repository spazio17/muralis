// Each section is a <details>, so the page works without scripting.
(function(){
var button=document.getElementById('commands-button'),menu=document.getElementById('commands-menu');
if(!button||!menu){return;}
function menuItems(){return Array.prototype.slice.call(menu.querySelectorAll('button'));}
function close(back){if(!menu.classList.contains('open')){return;}menu.classList.remove('open');button.setAttribute('aria-expanded','false');if(back){button.focus();}}
menuItems().forEach(function(b){b.setAttribute('role','menuitem');});
button.addEventListener('click',function(event){event.stopPropagation();
if(menu.classList.contains('open')){close(true);return;}
menu.classList.add('open');button.setAttribute('aria-expanded','true');menuItems()[0].focus();});
menu.addEventListener('submit',function(){close(true);});
menu.addEventListener('keydown',function(event){var list=menuItems(),at=list.indexOf(document.activeElement);
if(event.key==='ArrowDown'){event.preventDefault();list[(at+1)%list.length].focus();}
else if(event.key==='ArrowUp'){event.preventDefault();list[(at+list.length-1)%list.length].focus();}
else if(event.key==='Escape'){event.preventDefault();close(true);}
else if(event.key==='Tab'){close(false);}});
document.addEventListener('click',function(event){if(!menu.contains(event.target)){close(false);}});
})();
Array.prototype.forEach.call(document.querySelectorAll('[data-stop-following]'),function(button){
button.addEventListener('click',function(){button.disabled=true;
fetch('/api/setting',{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:'section=behaviour&fleet_follows=0'})
.then(function(){location.reload();},function(){button.disabled=false;});});});
(function(){
var boxes=Array.prototype.slice.call(document.querySelectorAll('details.box'));
if(!boxes.length){return;}
var items=Array.prototype.slice.call(document.querySelectorAll('.sections .item'));
var wideQuery=window.matchMedia('(min-width:840px)');
function wide(){return wideQuery.matches;}
function mark(id){items.forEach(function(a){a.classList.toggle('on',a.dataset.box===id);});}
// Toggle events arrive late and out of step with the assignments that caused them, so only a
// comparison with this tells "the script closed this" from "the reader closed this".
var current='';
function open(id){
current=id;
boxes.forEach(function(d){var on=d.id===id;if(d.open!==on){d.open=on;}});
mark(id);}
boxes.forEach(function(d){d.addEventListener('toggle',function(){
if(d.open){if(d.id!==current){open(d.id);}return;}
if(d.id!==current){return;}
if(wide()){d.open=true;}else{current='';mark('');}});});
items.forEach(function(a){a.addEventListener('click',function(event){
event.preventDefault();open(a.dataset.box);});});
var already=boxes.filter(function(d){return d.open;})[0];
if(already){open(already.id);}
else{var asked=/[?&]open=([a-z]+)/.exec(location.search);
var named=location.hash.replace(/^#/,'')||(asked?'box-'+asked[1]:'');
var target=boxes.filter(function(d){return d.id===named;})[0];
if(target){open(target.id);}else if(wide()){open(boxes[0].id);}}
function onWidth(){if(wide()&&!boxes.some(function(d){return d.open;})){open(boxes[0].id);}}
if(wideQuery.addEventListener){wideQuery.addEventListener('change',onWidth);}
else if(wideQuery.addListener){wideQuery.addListener(onWidth);}
})();
