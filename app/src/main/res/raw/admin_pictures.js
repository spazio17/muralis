// Delegated listeners on <main>, since the panels' contents are replaced on every change.
(function(){
var folders=document.getElementById('folder-list'),content=document.getElementById('folder-content');
if(!folders||!content){return;}
var main=document.querySelector('main')||document;
var banner=document.getElementById('picture-banner'),
    upload=document.getElementById('picture-upload'),
    picked=document.getElementById('album-items'),
    at=null,hideTimer=0;
// Never stored on the panel: two people browsing must not move each other's view. null is "none
// opened yet"; "" is the top of the volume.
var startAt=/[?&]at=([^&]*)/.exec(window.location.search);
if(startAt){at=decodeURIComponent(startAt[1].replace(/\+/g,' '));}
// Without it the panel would edit whichever album is playing.
var album='';
var startId=/[?&]id=([^&]*)/.exec(window.location.search);
if(startId){album=decodeURIComponent(startId[1].replace(/\+/g,' '));}
var n=10;
var startN=/[?&]n=(\d+)/.exec(window.location.search);
if(startN){n=parseInt(startN[1],10);}

function say(message,ok){
if(!banner){return;}
if(ok===true||!message){banner.classList.add('gone');if(hideTimer){clearTimeout(hideTimer);}return;}
banner.firstChild.textContent=message;
banner.classList.toggle('bad',ok===false);
banner.classList.remove('gone');
if(hideTimer){clearTimeout(hideTimer);}
if(ok!==false){hideTimer=setTimeout(function(){banner.classList.add('gone');},5000);}
}
if(banner){banner.querySelector('.dismiss').addEventListener('click',function(){
banner.classList.add('gone');
if(hideTimer){clearTimeout(hideTimer);}});}

function reload(){
var q='?album='+encodeURIComponent(album)
       +(at===null?'':'&at='+encodeURIComponent(at))+'&n='+n;
var shown=(album?'/album?id='+encodeURIComponent(album):'/gallery?tab=pictures')
       +(at===null?'':'&at='+encodeURIComponent(at))+'&n='+n;
function text(r){return r.text();}
return Promise.all([
fetch('/api/pictures/folders'+q,{credentials:'same-origin'}).then(text),
fetch('/api/pictures/content'+q,{credentials:'same-origin'}).then(text),
picked?fetch('/api/albums/items?album='+encodeURIComponent(album),
{credentials:'same-origin'}).then(text):null])
.then(function(parts){folders.innerHTML=parts[0];content.innerHTML=parts[1];
if(picked&&parts[2]!==null){picked.innerHTML=parts[2];}
markSome();paintTree();paintHeld();paintBar();
try{history.replaceState(null,'',shown);}
catch(ignored){}})
.catch(function(){say('The panel did not answer; maybe rebooting or off the network.',false);});
}

function reloadContent(){
var q='?album='+encodeURIComponent(album)+(at===null?'':'&at='+encodeURIComponent(at))+'&n='+n;
return fetch('/api/pictures/content'+q,{credentials:'same-origin'}).then(function(r){return r.text();})
.then(function(html){content.innerHTML=html;markSome();paintBar();})
.catch(function(){say('The panel did not answer; maybe rebooting or off the network.',false);});
}

var branches=null;
function parentOf(path){var t=path.replace(/\/$/,''),i=t.lastIndexOf('/');return i<0?'':t.slice(0,i+1);}
function paintTree(){
var rows=Array.prototype.slice.call(folders.querySelectorAll('li.row'));
if(branches===null){branches={};rows.forEach(function(li){
if(li.dataset.kids&&li.classList.contains('open')){branches[li.dataset.at]='1';}});}
var parents=0,openParents=0;
rows.forEach(function(li){
var path=li.dataset.at,kids=!!li.dataset.kids;
if(kids){parents++;if(branches[path]){openParents++;}}
li.classList.toggle('open',kids&&!!branches[path]);
var caret=li.querySelector('.caret[role=button]');
if(caret){caret.setAttribute('aria-label',(branches[path]?'Close ':'Open ')+li.querySelector('.name').textContent);}
var shown=true;
if(!li.dataset.top){var up=path;while(up!==''){up=parentOf(up);if(!branches[up]){shown=false;break;}}}
li.classList.toggle('hidden',!shown);});
var toggle=document.getElementById('tree-toggle');
if(toggle){var all=openParents>=parents;
toggle.innerHTML=all?'<svg viewBox="0 0 24 24"><path d="M7 4l5 5 5-5M7 20l5-5 5 5"/></svg>'
:'<svg viewBox="0 0 24 24"><path d="M7 9l5-5 5 5M7 15l5 5 5-5"/></svg>';
var words=all?'Close every folder':'Open every folder';
toggle.title=words;toggle.setAttribute('aria-label',words);toggle.dataset.all=all?'1':'';}
}
main.addEventListener('click',function(event){
var caret=event.target.closest?event.target.closest('#folder-list .caret[role=button]'):null;
if(caret){var li=caret.parentNode,path=li.dataset.at;
if(branches[path]){delete branches[path];}else{branches[path]='1';}
paintTree();return;}
var toggle=event.target.closest?event.target.closest('#tree-toggle'):null;
if(toggle){var rows=folders.querySelectorAll('li.row[data-kids]');
if(toggle.dataset.all){branches={};}
else{Array.prototype.forEach.call(rows,function(li){branches[li.dataset.at]='1';});}
branches['']='1';
paintTree();}
});
main.addEventListener('keydown',function(event){
if(event.key!=='Enter'&&event.key!==' '){return;}
var caret=event.target.closest?event.target.closest('#folder-list .caret[role=button]'):null;
if(caret){event.preventDefault();caret.click();}
});

function openFolder(target){
var row=null,rows=folders.querySelectorAll('li.row');
for(var i=0;i<rows.length;i++){if(rows[i].dataset.at===target){row=rows[i];break;}}
if(branches&&target===at&&row&&row.dataset.kids){
if(branches[target]){delete branches[target];}else{branches[target]='1';}
paintTree();return;}
at=target;
if(branches&&target!=='uploads'){var walk=target;branches[walk]='1';
while(walk!==''){walk=parentOf(walk);branches[walk]='1';}}
reload();}

var rename=document.querySelector('details.rename');
if(rename){rename.addEventListener('toggle',function(){
if(rename.open){var field=rename.querySelector('input[name=name]');field.focus();field.select();}});
main.addEventListener('click',function(event){
if(event.target.closest&&event.target.closest('details.rename .cancel')){rename.open=false;}});}
function renamed(form,ok,message){
var problem=form.querySelector('.hint');
if(ok){document.getElementById('album-name').textContent=form.elements.name.value.trim();
problem.classList.add('gone');rename.open=false;return;}
problem.textContent=message||'The panel refused the name.';problem.classList.remove('gone');
}

main.addEventListener('click',function(event){
var link=event.target.closest?event.target.closest('a.folder,a.pager,a.size'):null;
if(!link){return;}
event.preventDefault();
if(link.classList.contains('dis')){return;}
if(link.classList.contains('size')){
n=parseInt(link.dataset.n,10);
if(at!==null&&at.indexOf('|')>=0){at=at.slice(at.indexOf('|')+1);}
reload();return;}
openFolder(link.dataset.at||'');
});

// On <main>, because the name box and the held-pictures list are outside the browser. One change at
// a time: a name stored as its box lets go and the button pressed with that same click reach the
// panel in that order.
var posting=Promise.resolve();
function post(form){
// URL-encoded, not FormData: the server parses multipart for the upload alone, and these fields
// would arrive empty.
var data=new URLSearchParams(new FormData(form));
if(at===null){data.delete('at');}else{data.set('at',at);}
data.set('album',album);
function send(){return fetch(form.action+'?fragment=1',{method:'POST',credentials:'same-origin',
// Kept alive, so a name whose box lets go because the page is being left still arrives.
keepalive:true,headers:{'Content-Type':'application/x-www-form-urlencoded'},body:data.toString()})
.then(function(r){return r.text();})
.then(function(text){var ok=true,message=text;
try{var parsed=JSON.parse(text);ok=parsed.ok!==false;message=parsed.message||'';}
catch(ignored){ok=false;}
return {ok:ok,message:message,form:form};});}
var sent=posting.then(send,send);
posting=sent.catch(function(){});
return sent;}

main.addEventListener('change',function(event){
var box=event.target;
if(!box||box.type!=='checkbox'){return;}
if(box.id==='select-all'){
var want=box.checked,forms=Array.prototype.slice.call(content.querySelectorAll('form.pick'));
var due=forms.filter(function(f){var b=f.querySelector('input[type=checkbox]');return b&&b.checked!==want;});
due.forEach(function(f){var b=f.querySelector('input[type=checkbox]');b.checked=want;b.disabled=true;});
Promise.all(due.map(post)).then(function(results){
var refused=results.filter(function(r){return !r.ok;})[0];
say(refused?refused.message:'',!refused);return reload();})
.catch(function(){say('The panel did not answer; maybe rebooting or off the network.',false);});
return;}
if(box.id==='gallery-all'||box.classList.contains('gsel')){
if(box.id==='gallery-all'){Array.prototype.forEach.call(content.querySelectorAll('input.gsel'),
function(b){b.checked=box.checked;});}
paintBar();return;}
var form=box.closest?box.closest('form.pick'):null;
if(!form){return;}
box.disabled=true;
post(form).then(function(r){say(r.message,r.ok);return reload();})
.catch(function(){say('The panel did not answer; maybe rebooting or off the network.',false);});
});
// Only a script can set the indeterminate state.
function markSome(){var all=document.getElementById('select-all');
if(all){all.indeterminate=!!all.dataset.some;}}
markSome();paintTree();

function selected(){return Array.prototype.filter.call(content.querySelectorAll('input.gsel'),
function(b){return b.checked;}).map(function(b){return b.dataset.uri;});}
function paintBar(){var bar=document.getElementById('gallery-bar');if(!bar){return;}
var picks=selected();bar.hidden=picks.length===0;
document.getElementById('gallery-count').textContent=picks.length+' selected';}
function act(path,extra){var data=new URLSearchParams(extra||{});data.set('uris',selected().join('\n'));
fetch(path+'?fragment=1',{method:'POST',credentials:'same-origin',
headers:{'Content-Type':'application/x-www-form-urlencoded'},body:data.toString()})
.then(function(r){return r.text();})
.then(function(text){var ok=true,message=text;
try{var parsed=JSON.parse(text);ok=parsed.ok!==false;message=parsed.message||'';}catch(ignored){ok=false;}
say(message,ok);return reload();})
.catch(function(){say('The panel did not answer; maybe rebooting or off the network.',false);});}
main.addEventListener('click',function(event){
var add=event.target.closest?event.target.closest('#gallery-add'):null;
if(add){act('/api/gallery/add',{album:document.getElementById('gallery-album').value});return;}
var del=event.target.closest?event.target.closest('#gallery-delete'):null;
if(del){var count=selected().length;
if(window.confirm('Delete '+count+(count===1?' picture':' pictures')+'?\n\nUploads are deleted and leave every album; one in use leaves Ambient\'s album. This panel\'s own pictures are kept.')){
act('/api/gallery/delete');}}});
paintBar();

function heldItems(list){return Array.prototype.slice.call(list.children);}
function paintHeld(){
var list=document.getElementById('held-list');
if(!list){return;}
var items=heldItems(list),movable=items.length>1;
list.classList.toggle('movable',movable);
items.forEach(function(li,k){
var grab=li.querySelector('.grab'),named=li.querySelector('.name');
if(!grab){return;}
var img=grab.querySelector('img');if(img){img.draggable=false;}
if(movable){grab.setAttribute('role','button');grab.tabIndex=0;grab.title='Drag to move';
grab.setAttribute('aria-label','Move '+(named?named.textContent:'this picture')
+', '+(k+1)+' of '+items.length+'. The arrow keys move the picture one place.');}
else{['role','tabindex','title','aria-label'].forEach(function(a){grab.removeAttribute(a);});}});
}
paintHeld();
function saveOrder(list){
var data=new URLSearchParams();
data.set('id',album);data.set('album',album);
data.set('order',heldItems(list).map(function(li){return li.dataset.uri;}).join('\n'));
return fetch('/api/albums/order?fragment=1',{method:'POST',credentials:'same-origin',
headers:{'Content-Type':'application/x-www-form-urlencoded'},body:data.toString()})
.then(function(r){return r.text();})
.then(function(text){var ok=true,message='';
try{var parsed=JSON.parse(text);ok=parsed.ok!==false;message=parsed.message||'';}
catch(ignored){ok=false;message='The panel did not take the new order.';}
if(!ok){say(message,false);return reload();}
say('',true);paintHeld();})
.catch(function(){say('The panel did not answer; maybe rebooting or off the network.',false);
return reload();});
}
function moveHeld(list,from,to){
var items=heldItems(list),li=items[from];
if(!li||to<0||to>=items.length||to===from){return;}
list.insertBefore(li,to>from?items[to].nextSibling:items[to]);
saveOrder(list);
return li;
}
var drag=null;
function placeDrag(){
var d=drag,dy=d.lastY+window.scrollY-d.startY,h=d.heights[d.from];
d.li.style.transform='translateY('+dy+'px)';
var centre=d.tops[d.from]+h/2+dy,to=d.from,i;
for(i=d.from+1;i<d.items.length;i++){if(centre>d.tops[i]+d.heights[i]/2){to=i;}}
for(i=d.from-1;i>=0;i--){if(centre<d.tops[i]+d.heights[i]/2){to=i;}}
d.to=to;
d.items.forEach(function(li,k){if(li===d.li){return;}
var shift=k>d.from&&k<=to?-h:k<d.from&&k>=to?h:0;
li.style.transform=shift?'translateY('+shift+'px)':'';});
}
function scrollDrag(){
var d=drag;
if(!d||d.frame){return;}
var edge=56,y=d.lastY,room=window.innerHeight,step=0;
if(y<edge){step=-Math.ceil((edge-y)/3);}else if(y>room-edge){step=Math.ceil((y-room+edge)/3);}
if(!step){return;}
d.frame=requestAnimationFrame(function(){d.frame=0;if(drag!==d){return;}
window.scrollBy(0,step);placeDrag();scrollDrag();});
}
main.addEventListener('pointerdown',function(event){
var grab=event.target.closest?event.target.closest('ul.held.movable .grab'):null;
if(!grab||event.button>0){return;}
event.preventDefault();
var li=grab.closest('li'),list=li.parentNode,items=heldItems(list);
drag={li:li,list:list,items:items,from:items.indexOf(li),to:items.indexOf(li),
pointer:event.pointerId,startY:event.clientY+window.scrollY,lastY:event.clientY,moved:false,frame:0,
tops:items.map(function(x){return x.getBoundingClientRect().top+window.scrollY;}),
heights:items.map(function(x){return x.getBoundingClientRect().height;})};
try{grab.setPointerCapture(event.pointerId);}catch(ignored){}
});
main.addEventListener('pointermove',function(event){
var d=drag;
if(!d||event.pointerId!==d.pointer){return;}
d.lastY=event.clientY;
if(!d.moved){
// A few pixels of travel before it counts, so a click on a thumbnail is not a drag.
if(Math.abs(event.clientY+window.scrollY-d.startY)<4){return;}
d.moved=true;d.li.classList.add('dragging');
d.items.forEach(function(li){if(li!==d.li){li.classList.add('shifting');}});}
placeDrag();scrollDrag();
});
function endDrag(event,cancelled){
var d=drag;
if(!d||event.pointerId!==d.pointer){return;}
drag=null;
if(d.frame){cancelAnimationFrame(d.frame);}
d.items.forEach(function(li){li.classList.remove('dragging','shifting');li.style.transform='';});
if(!cancelled&&d.moved&&d.to!==d.from){moveHeld(d.list,d.from,d.to);}
}
main.addEventListener('pointerup',function(event){endDrag(event,false);});
main.addEventListener('pointercancel',function(event){endDrag(event,true);});
main.addEventListener('dragstart',function(event){
if(event.target.closest&&event.target.closest('ul.held .grab')){event.preventDefault();}});
main.addEventListener('keydown',function(event){
if(event.key!=='ArrowUp'&&event.key!=='ArrowDown'){return;}
var grab=event.target.closest?event.target.closest('ul.held.movable .grab'):null;
if(!grab){return;}
event.preventDefault();
var li=grab.closest('li'),list=li.parentNode,from=heldItems(list).indexOf(li);
if(moveHeld(list,from,from+(event.key==='ArrowUp'?-1:1))){grab.focus();paintHeld();}
});

main.addEventListener('submit',function(event){
var form=event.target;
if(form.tagName!=='FORM'||form.id==='picture-upload'||form.hasAttribute('data-native')){return;}
if((form.getAttribute('method')||'get').toLowerCase()!=='post'){return;}
event.preventDefault();
if(/\/api\/pictures\/delete$/.test(form.action)){
var tile=form.closest('li,.tile'),named=tile&&tile.querySelector('.name,.h'),name=named?'"'+named.textContent.trim()+'"':'this picture';
if(!window.confirm('Delete '+name+'?\n\n'+(named?name:'The picture')+' will be deleted and leaves every album.')){return;}}
post(form).then(function(r){
if(form.closest&&form.closest('details.rename')){renamed(form,r.ok,r.message);return;}
say(r.message,r.ok);
if(form.classList.contains('view')){return reloadContent();}
return reload();})
.catch(function(){say('The panel did not answer; maybe rebooting or off the network.',false);});
});

var chooser=document.getElementById('picture-file'),chosen=document.getElementById('picture-chosen');
function sayChosen(){if(!chooser||!chosen){return;}
var n=chooser.files?chooser.files.length:0;
chosen.textContent=n===0?'No file chosen':n===1?chooser.files[0].name:n+' files chosen';}
if(chooser){chooser.addEventListener('change',sayChosen);}

if(upload){upload.addEventListener('submit',function(event){
event.preventDefault();
var files=upload.querySelector('input[type=file]');
if(files&&files.files&&files.files.length===0){say('Choose a picture first.',false);return;}
say('Uploading...','busy');
fetch('/api/pictures?fragment=1&album='+encodeURIComponent(album),
{method:'POST',credentials:'same-origin',body:new FormData(upload)})
.then(function(r){return r.text();})
.then(function(text){var ok=true,message=text;
try{var parsed=JSON.parse(text);ok=parsed.ok!==false;message=parsed.message||'';}
catch(ignored){ok=false;}
say(message,ok);
if(files){files.value='';sayChosen();}
return reload();})
.catch(function(){say('The upload did not finish. Please try again.',false);});});}
})();
