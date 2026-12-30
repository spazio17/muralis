(function(){
var wide=window.matchMedia('(min-width:840px)');
var ld=document.querySelector('.ld');
if(!ld){return;}
var title=document.querySelector('header.appbar h1');
// A refused save answers under /api/automations/save, so the address does not say which page this
// is.
var automations=ld.dataset.kind==='automations';
var base=ld.dataset.base||(automations?'/automations?id=':'/sensors?id=');
var listAddress=ld.dataset.list||(automations?'/automation':'/sensors');
function select(id){
Array.prototype.forEach.call(ld.querySelectorAll('.detail>.pane'),function(pane){pane.hidden=pane.dataset.id!==id;});
Array.prototype.forEach.call(ld.querySelectorAll('.nav li[data-id]'),function(li){var on=li.dataset.id===id;li.classList.toggle('on',on);
if(on){li.setAttribute('aria-current','true');}else{li.removeAttribute('aria-current');}});
if(history.replaceState){history.replaceState(null,'',id?base+encodeURIComponent(id):listAddress);}
if(title&&ld.dataset.title){title.textContent=ld.dataset.title;}
}
function hasPane(id){return Array.prototype.some.call(ld.querySelectorAll('.detail>.pane'),function(pane){return pane.dataset.id===id;});}
function open(id){if(hasPane(id)){select(id);}else{location.href=base+encodeURIComponent(id);}}
ld.addEventListener('click',function(e){
if(!wide.matches){return;}
if(e.target.closest('input,button,label,select')){return;}
var add=e.target.closest('.nav a[href="/automation"]');
if(add){if(hasPane('')){e.preventDefault();select('');}return;}
var pane=e.target.closest('a[data-pane]');
if(pane){e.preventDefault();select(pane.dataset.pane);return;}
var li=e.target.closest('.nav li[data-id]');
if(li){e.preventDefault();open(li.dataset.id);}
});
// The row's words are the button, not the row, which holds a switch of its own: a screen reader
// cannot name a control inside a control.
function reachable(){var on=wide.matches;
Array.prototype.forEach.call(ld.querySelectorAll('.nav li[data-id]'),function(li){
if(li.querySelector('a')){return;}
var words=li.querySelector('.text')||li;
if(on){words.setAttribute('tabindex','0');words.setAttribute('role','button');}else{words.removeAttribute('tabindex');words.removeAttribute('role');}});}
ld.addEventListener('keydown',function(e){
if(!wide.matches||(e.key!=='Enter'&&e.key!==' ')){return;}
var li=e.target.closest?e.target.closest('.nav li[data-id]'):null;
if(li&&e.target.getAttribute('role')==='button'){e.preventDefault();open(li.dataset.id);}});
reachable();if(wide.addEventListener){wide.addEventListener('change',reachable);}
if(wide.matches&&title&&ld.dataset.title&&ld.dataset.page==='detail'){title.textContent=ld.dataset.title;}
})();
