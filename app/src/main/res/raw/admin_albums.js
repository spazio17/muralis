// One delegated listener, since the box's contents are replaced on every change.
(function(){
var box=document.getElementById('album-table');
if(!box){return;}
var banner=document.getElementById('album-banner');

function say(message){
if(!banner){return;}
if(!message){banner.classList.add('gone');return;}
banner.firstChild.textContent=message;
banner.classList.remove('gone');
}
if(banner){banner.querySelector('.dismiss').addEventListener('click',function(){say('');});}

var unreachable='The panel did not answer; maybe rebooting or off the network.';

function reload(){
return fetch('/api/albums/table',{credentials:'same-origin'})
.then(function(r){return r.text();})
.then(function(html){box.innerHTML=html;})
.catch(function(){say(unreachable);});
}

box.addEventListener('change',function(event){
var radio=event.target;
if(!radio||radio.type!=='radio'||radio.name!=='active'){return;}
var form=radio.closest?radio.closest('form.use'):null;
if(form){form.dispatchEvent(new Event('submit',{bubbles:true,cancelable:true}));}});

box.addEventListener('submit',function(event){
var form=event.target;
if(form.tagName!=='FORM'||(form.getAttribute('method')||'get').toLowerCase()!=='post'){return;}
event.preventDefault();
// URL-encoded, not FormData: the server parses multipart for the upload alone.
var data=new URLSearchParams(new FormData(form));
fetch(form.action+'?fragment=1',{method:'POST',credentials:'same-origin',
headers:{'Content-Type':'application/x-www-form-urlencoded'},body:data.toString()})
.then(function(r){return r.text();})
.then(function(text){var ok=false,message='';
try{var parsed=JSON.parse(text);ok=parsed.ok!==false;message=parsed.message||'';}
catch(ignored){message=text;}
say(ok?'':(message||'The panel refused the change.'));
return reload();})
.catch(function(){say(unreachable);});
});
})();
