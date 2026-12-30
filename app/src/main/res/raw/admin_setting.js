// data-pending keeps the stats poll from snapping a control back between the click and the panel
// storing the change. The change event, not input: a time field fires input on every digit, so a
// half-typed "0" would be posted as 00:00.
(function(){
function apply(el){
var value=el.type==='checkbox'?(el.checked?'1':'0'):el.value;
// A radio belongs to a group, and the poll follows the group, so the flag goes on the group.
var pendingOn=el.type==='radio'&&el.closest?(el.closest('.radios')||el):el;
pendingOn.dataset.pending='1';
// "behaviour" is only the section name POST /api/setting accepts.
var body='section=behaviour&'+encodeURIComponent(el.dataset.setting)+'='+encodeURIComponent(value);
fetch('/api/setting',{method:'POST',credentials:'same-origin',headers:{'Content-Type':'application/x-www-form-urlencoded'},body:body})
.then(function(r){return r.text();})
.then(function(text){var rejected=false,detail=text;
try{var parsed=JSON.parse(text);rejected=parsed.status==='rejected';detail=parsed.detail||text;}catch(ignored){}
el.classList.toggle('check-bad',rejected);delete el.dataset.heldOver;
el.title=rejected?detail:'';
if(el.tagName==='INPUT'&&el.type!=='checkbox'&&el.type!=='radio'&&el.closest){var field=el.closest('.field');
if(field){var why=field.querySelector('.support.refused');
if(rejected){if(!why){why=document.createElement('p');why.className='support bad refused';field.appendChild(why);}why.textContent=/^Not saved:/.test(detail)?detail:'Not saved: '+detail;}
else if(why){why.parentNode.removeChild(why);}}}
if(rejected&&el.classList.contains('sw')&&el.closest){var row=el.closest('li');
if(row){var old=row.nextElementSibling;if(old&&old.classList.contains('refusal')){old.parentNode.removeChild(old);}
var why=document.createElement('li');why.className='refusal';why.textContent='Not done: '+detail;
row.parentNode.insertBefore(why,row.nextSibling);setTimeout(function(){if(why.parentNode){why.parentNode.removeChild(why);}},5000);}}
if(!rejected){
// The poll leaves this setting alone until the panel's document has caught up, however slow the
// path to it is.
window.muralisLocal=window.muralisLocal||{};
window.muralisLocal[el.dataset.setting]={value:value,at:Date.now()};
// A reload of a page that answered an upload would offer to post the files again, and an address
// that differs by the hash alone loads nothing.
if(el.dataset.setting==='http_certificate'){setTimeout(function(){window.location.replace('/?open=webadmin');},300);}
Array.prototype.forEach.call(document.querySelectorAll('[data-setting="'+el.dataset.setting+'"]'),function(other){
if(other===el){return;}
if(other.type==='checkbox'){other.checked=el.checked;}else if(other.type!=='radio'){other.value=el.value;}});
if(window.muralisPollSoon){window.muralisPollSoon();}}
if(window.console){console.log('Muralis: '+el.dataset.setting+': '+text);}})
.catch(function(){if(window.console){console.warn('Muralis: '+el.dataset.setting+': no response. The device may be rebooting or off the network');}})
.then(function(){setTimeout(function(){delete pendingOn.dataset.pending;},1500);});}
// On the document, not on each control: admin_stats.js swaps a list in place, and the switches it
// brings must apply too.
document.addEventListener('change',function(e){var el=e.target;
if(el&&el.dataset&&el.dataset.setting){apply(el);}
if(el&&el.dataset&&el.dataset.go){window.location.href=el.dataset.go;}});
// Enter would post the form with the old baseline right after the change stored, and answer
// "changed elsewhere".
Array.prototype.forEach.call(document.querySelectorAll('form'),function(form){
if(!form.querySelector('.actions.nojs')){return;}
form.addEventListener('submit',function(e){e.preventDefault();var a=document.activeElement;if(a&&a.blur){a.blur();}});});
function modeValue(){var radios=document.querySelector('input[name="opt-ambient_mode"]');
if(radios){var el=document.querySelector('input[name="opt-ambient_mode"]:checked');return el?el.value:'off';}
var page=document.getElementById('ambient-page');
return page?page.dataset.mode:null;}
function optionsTitle(mode){var page=document.getElementById('ambient-page');
var titles=page&&page.dataset.titles?JSON.parse(page.dataset.titles):{};
return titles[mode]||'';}
function screensaverFields(){var mode=modeValue();
if(mode===null){return;}
var url=document.getElementById('ambient-url-field'),dim=document.getElementById('ambient-dim-field'),wake=document.getElementById('ambient-wake-field');
var pictures=document.getElementById('ambient-pictures');
var library=document.getElementById('ambient-library');
var options=document.getElementById('ambient-options'),
    title=document.getElementById('ambient-options-title'),
    more=document.getElementById('ambient-more');
if(options){options.classList.toggle('gone',mode==='off');}
if(title){title.textContent=optionsTitle(mode);}
if(more){more.classList.toggle('gone',mode==='off');}
if(url){url.classList.toggle('gone',mode!=='url');}
if(dim){dim.classList.toggle('gone',mode!=='dim');}
if(pictures){pictures.classList.toggle('gone',mode!=='pictures');}
if(wake){wake.classList.toggle('gone',!(mode==='url'||mode==='dim'||mode==='pictures'));}
if(library){library.classList.toggle('gone',mode!=='pictures');
var page=document.getElementById('ambient-page');if(page){page.classList.toggle('one',library.classList.contains('gone'));}}}
window.muralisScreensaverFields=screensaverFields;
Array.prototype.forEach.call(document.querySelectorAll('input[name="opt-ambient_mode"]'),function(radio){
radio.addEventListener('change',screensaverFields);});
screensaverFields();
})();
document.addEventListener('change',function(event){var input=event.target;
if(!input||input.type!=='file'||!input.dataset||!input.dataset.chosen){return;}
var chosen=document.getElementById(input.dataset.chosen);
if(chosen){chosen.textContent=input.files&&input.files.length?input.files[0].name:'No file chosen';}});
(function(){
var box=document.getElementById('dashboard-answers');
if(!box){return;}
var form=box.closest('form'),now=document.getElementById('dashboard-now'),
    unsaved=document.getElementById('dashboard-unsaved');
var stored=(form.querySelector('input[name=shows_baseline]')||{}).value;
var start={};
function picked(name){var el=form.querySelector('input[name='+name+']:checked');return el?el.value:'';}
function typedUrl(){var el=form.querySelector('input[name=dashboard_url]');return el?el.value.trim():'';}
var wanted=/[?&]draft=([a-z]+)/.exec(location.search);
if(wanted){var el=form.querySelector('input[name=dashboard_shows][value="'+wanted[1]+'"]');if(el){el.checked=true;}}
start={shows:stored,url:''};
var urlBox=form.querySelector('input[name=dashboard_url]');start.url=urlBox?urlBox.defaultValue.trim():'';
function dirty(){return picked('dashboard_shows')!==start.shows
||typedUrl()!==start.url;}
function paint(){var shows=picked('dashboard_shows');
Array.prototype.forEach.call(form.querySelectorAll('[data-answer]'),function(part){part.hidden=part.dataset.answer!==shows;});
if(now){now.hidden=shows===stored;}
var pending=dirty();if(unsaved){unsaved.hidden=!pending;}
var save=document.getElementById('dashboard-save');if(save){save.hidden=!pending;}}
form.addEventListener('change',paint);form.addEventListener('input',paint);
var saving=false;form.addEventListener('submit',function(e){saving=!(e.submitter&&e.submitter.id==='open-once');});
window.addEventListener('beforeunload',function(e){if(!saving&&dirty()){e.preventDefault();e.returnValue='';}});
window.muralisDashboardShows=function(shows){if(!shows||shows===stored){return;}
stored=shows;start.shows=shows;
// So Save does not refuse what the line already says.
var base=form.querySelector('input[name=shows_baseline]');if(base){base.value=shows;}
var word=form.querySelector('input[name=dashboard_shows][value="'+shows+'"]');
if(now&&word){now.textContent='Shows now: '+word.parentNode.textContent;}paint();};
paint();
})();
