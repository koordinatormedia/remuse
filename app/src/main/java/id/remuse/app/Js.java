package id.remuse.app;

/** Skrip injeksi WebView — ditulis sendiri untuk Remuse. */
public final class Js {
    private Js() {}

    public static final String BLOB_HOOK =
        "(function(){if(window.__remuseBlobHook)return;window.__remuseBlobHook=true;" +
        "window.__remuseBlobs={};var orig=URL.createObjectURL.bind(URL);" +
        "URL.createObjectURL=function(o){var u=orig(o);try{if(o instanceof Blob)window.__remuseBlobs[u]=o;}catch(e){}return u;};})()";

    public static String blobDownload(String id, String url, String filename) {
        return "(function(){var id=" + quote(id) + ";function fail(m){try{RemuseBlob.onError(id,m);}catch(e){}}" +
        "function stream(blob){var total=blob.size;if(!RemuseBlob.onBegin(id,total," + quote(filename) + "))return;" +
        "var pos=0;function next(){if(pos>=total){RemuseBlob.onFinish(id);return;}" +
        "var slice=blob.slice(pos,Math.min(pos+262144,total));var r=new FileReader();" +
        "r.onloadend=function(){var s=r.result||'';var i=s.indexOf(',');" +
        "if(!RemuseBlob.onChunk(id,i>=0?s.substring(i+1):s))return;pos+=slice.size;next();};" +
        "r.onerror=function(){fail('reader error');};r.readAsDataURL(slice);}next();}" +
        "var held=(window.__remuseBlobs||{})[" + quote(url) + "];if(held){stream(held);return;}" +
        "var x=new XMLHttpRequest();x.open('GET'," + quote(url) + ",true);x.responseType='blob';" +
        "x.onload=function(){if(x.status===200||x.status===0)stream(x.response);else fail('xhr '+x.status);};" +
        "x.onerror=function(){fail('xhr error');};x.send();})()";
    }

    /** Panjang teks + jumlah elemen body, untuk deteksi halaman putih kosong.
     *  Hasil lewat ValueCallback (tanpa bridge), aman di host auth juga. */
    public static final String BLANK_PROBE =
        "(function(){try{var t=document.body?(document.body.innerText||'').trim():'';" +
        "var n=document.body?document.body.querySelectorAll('*').length:0;" +
        "return t.length+':'+n;}catch(e){return '-1:-1';}})()";

    public static final String AVATAR_PROBE =
        "(function(){var out={avatar:null,score:0,name:''};try{var imgs=document.querySelectorAll('img');" +
        "for(var i=0;i<imgs.length;i++){var im=imgs[i];var src=im.currentSrc||im.src||'';if(!src||src.indexOf('data:')===0)continue;" +
        "var r=im.getBoundingClientRect();if(r.width<16||r.height<16||r.width>110||r.height>110)continue;" +
        "var ratio=r.width/r.height;if(ratio<0.7||ratio>1.43)continue;" +
        "var hint=(src+' '+(im.alt||'')+' '+(typeof im.className==='string'?im.className:'')).toLowerCase();" +
        "if(hint.indexOf('logo')>=0||hint.indexOf('mascot')>=0||hint.indexOf('jolly')>=0)continue;" +
        "var sc=0;if(r.top<160&&r.left>window.innerWidth*0.5)sc+=10;" +
        "if(hint.indexOf('avatar')>=0)sc+=5;if(hint.indexOf('profile')>=0)sc+=4;" +
        "if(im.closest&&im.closest('button,a,header,nav'))sc+=2;" +
        "if(sc>out.score){out.score=sc;out.avatar=src;" +
        "var host=im.closest?im.closest('button,a,[role=\"button\"]'):null;" +
        "out.name=((host&&host.getAttribute&&host.getAttribute('aria-label'))||im.alt||'').trim();}}}catch(e){}" +
        "try{RemuseBridge.onAvatar(JSON.stringify(out));}catch(e){}})()";

    /**
     * Probe tertaut v1.9.6 — hasil lewat ValueCallback evaluateJavascript
     * (tanpa bridge), jadi tetap jalan walau bridge baru dicabut/dipasang
     * ulang selama rantai OAuth (interface yang ditambah sesudah halaman
     * dimuat tidak terlihat JS sampai reload — salah satu akar slot yang
     * sudah masuk tetap terbaca belum tertaut). Mengembalikan string
     * "composer;msgs;chrome;loginPath;password;signin" (0/1), diputus
     * Features.linkState di sisi Java agar logikanya teruji harness.
     */
    public static final String LINK_PROBE =
        "(function(){try{function vis(el){if(!el)return false;var r=el.getBoundingClientRect();" +
        "if(r.width<24||r.height<12)return false;var st=getComputedStyle(el);" +
        "return st.display!=='none'&&st.visibility!=='hidden'&&r.bottom>0&&r.top<window.innerHeight;}" +
        "var comp=0;var tas=document.querySelectorAll('textarea,[contenteditable=\"true\"]');" +
        "for(var i=0;i<tas.length;i++){if(!vis(tas[i]))continue;var r=tas[i].getBoundingClientRect();" +
        "var ph=((tas[i].getAttribute('placeholder')||'')+' '+(tas[i].getAttribute('aria-label')||'')).toLowerCase();" +
        "if(r.width>80&&(r.top>window.innerHeight*0.45||ph.indexOf('message')>=0||ph.indexOf('pesan')>=0)){comp=1;break;}}" +
        "var msgs=0;var ms=document.querySelectorAll('[data-testid*=\"message\" i],[data-role=\"user\"],[data-role=\"assistant\"],[role=\"article\"],article');" +
        "for(var j=0;j<ms.length;j++){if(vis(ms[j])&&(ms[j].innerText||'').trim().length>8)msgs++;}" +
        "var bottom=0,appLinks=0;var taps=document.querySelectorAll('a[href],button,[role=\"button\"]');" +
        "for(var k=0;k<taps.length;k++){if(!vis(taps[k]))continue;var tr=taps[k].getBoundingClientRect();" +
        "if(tr.top>window.innerHeight*0.82&&tr.width<110)bottom++;" +
        "var href=taps[k].getAttribute('href')||'';" +
        "if(/\\/(chat|chats|conversation|conversations|settings|profile)(\\/|$|\\?)/.test(href))appLinks++;}" +
        "var chrome=(bottom>=4||appLinks>=2)?1:0;" +
        "var path=(location.pathname||'').toLowerCase();" +
        "var loginPath=(path.indexOf('login')>=0||path.indexOf('signin')>=0||path.indexOf('/auth')>=0)?1:0;" +
        "var pw=document.querySelector('input[type=\"password\"]')?1:0;" +
        "var signin=0;var btns=document.querySelectorAll('a,button');" +
        "for(var m=0;m<btns.length;m++){if(!vis(btns[m]))continue;" +
        "var t=(btns[m].textContent||'').replace(/\\s+/g,' ').trim().toLowerCase();" +
        "if(t==='masuk'||t==='login'||t==='log in'||t==='sign in'||t==='daftar'||t==='sign up'){signin=1;break;}}" +
        "return comp+';'+(msgs>0?1:0)+';'+chrome+';'+loginPath+';'+pw+';'+signin;" +
        "}catch(e){return '0;0;0;0;0;0';}})()";

    /** Signature daftar chat + status kerja, untuk notifikasi & monitor. */
    public static final String WATCH_PROBE =
        "(function(){var out={sig:'',login:false,unknown:false,working:false,conv:''};try{" +
        "var path=(location.pathname||'').toLowerCase();" +
        "if(path.indexOf('login')>=0||path.indexOf('signin')>=0||path.indexOf('/auth')>=0||document.querySelector('input[type=\"password\"]'))" +
        "{RemuseBridge.onWatch(JSON.stringify(out));return;}" +
        // v1.9.6: login hanya dari bukti chat (komposer + chrome bawah /
        // isi pesan), bukan sekadar "bukan halaman login" — landing tamu
        // dan halaman SPA yang masih memuat jadi unknown, tidak menandai
        // tertaut palsu dan tidak menandai kedaluwarsa palsu.
        "var comp=false,tas=document.querySelectorAll('textarea,[contenteditable=\"true\"]');" +
        "for(var ci=0;ci<tas.length;ci++){var cr=tas[ci].getBoundingClientRect();" +
        "if(cr.width>80&&cr.height>=20&&cr.top>window.innerHeight*0.45){comp=true;break;}}" +
        "var bottom=0,taps=document.querySelectorAll('a[href],button,[role=\"button\"]');" +
        "for(var ti=0;ti<taps.length;ti++){var tr=taps[ti].getBoundingClientRect();" +
        "if(tr.width>=24&&tr.width<110&&tr.top>window.innerHeight*0.82)bottom++;}" +
        "var hasMsg=!!document.querySelector('[data-testid*=\"message\" i],[data-role=\"user\"],[data-role=\"assistant\"],[role=\"article\"],article');" +
        "if(!((comp&&(bottom>=4||hasMsg))||(hasMsg&&bottom>=4)))" +
        "{out.unknown=true;RemuseBridge.onWatch(JSON.stringify(out));return;}out.login=true;" +
        "function clean(s,n){return (s||'').replace(/\\s+/g,' ').trim().substring(0,n);}" +
        "var parts=[],seen={},first='';var links=document.querySelectorAll('a[href]');" +
        "for(var i=0;i<links.length&&parts.length<6;i++){var href=links[i].getAttribute('href')||'';" +
        "var m=href.match(/\\/(chat|c|conversation|conversations)\\/([A-Za-z0-9\\-_]+)/);if(!m||seen[m[2]])continue;" +
        "var txt=clean(links[i].innerText||links[i].textContent,120);if(!txt)continue;" +
        "seen[m[2]]=1;parts.push(m[2]+'='+txt.replace(/[0-9]/g,''));if(!first)first=txt;}" +
        "var btns=document.querySelectorAll('button,[role=\"button\"]');" +
        "for(var j=0;j<btns.length;j++){var lab=((btns[j].getAttribute('aria-label')||'')+' '+(btns[j].textContent||'')).toLowerCase();" +
        "if(lab.indexOf('stop')>=0||lab.indexOf('berhenti')>=0){out.working=true;break;}}" +
        "var unread='';var cand=document.querySelectorAll('[aria-label],[title]');" +
        "for(var k=0;k<cand.length;k++){var l=((cand[k].getAttribute('aria-label')||'')+' '+(cand[k].getAttribute('title')||'')).toLowerCase();" +
        "if(l.indexOf('unread')>=0||l.indexOf('belum dibaca')>=0){unread=clean(cand[k].getAttribute('aria-label'),40);break;}}" +
        "out.sig='T:'+(document.title||'')+'|U:'+unread+'|C:'+parts.join(';;');out.conv=clean(first,90);" +
        "}catch(e){}try{RemuseBridge.onWatch(JSON.stringify(out));}catch(e){}})()";

    /**
     * Prelude dengan token job: setiap event membawa job+gen agar event
     * basi ditolak Java. v1.9.8: report() MENGEMBALIKAN JSON sebagai
     * nilai skrip, jadi hasil sampai lewat ValueCallback
     * evaluateJavascript walau bridge RemuseJob tidak terlihat JS
     * (interface ditambah sesudah halaman termuat / transisi SPA —
     * lubang hitam yang membuat Talk macet menunggu). Bridge tetap
     * dicoba sebagai jalur kedua; Java mendedup event identik.
     */
    private static String bcPrelude(String token) {
        return "var BC_TOKEN=" + quote(token == null ? "" : token) + ";" + BC_PRELUDE_BODY;
    }
    private static final String BC_PRELUDE_BODY =
        "var BC={vis:function(el){if(!el)return false;var r=el.getBoundingClientRect();if(r.width<40||r.height<10)return false;" +
        "var st=getComputedStyle(el);return st.display!=='none'&&st.visibility!=='hidden';}," +
        "composer:function(){var sels=['textarea[data-testid*=\"composer\" i]','textarea[placeholder*=\"pesan\" i]'," +
        "'textarea[placeholder*=\"message\" i]','textarea[placeholder*=\"tulis\" i]','textarea[placeholder*=\"ask\" i]'," +
        "'textarea[placeholder*=\"ketik\" i]','[contenteditable=\"true\"][placeholder*=\"pesan\" i]'," +
        "'[contenteditable=\"true\"][data-placeholder*=\"pesan\" i]','[contenteditable=\"true\"][data-placeholder*=\"message\" i]'," +
        "'[contenteditable=\"true\"][role=\"textbox\"]','[contenteditable=\"true\"][aria-label*=\"message\" i]'," +
        "'[contenteditable=\"true\"][aria-label*=\"pesan\" i]'];" +
        "for(var i=0;i<sels.length;i++){var els=document.querySelectorAll(sels[i]);" +
        "for(var j=0;j<els.length;j++)if(BC.vis(els[j]))return els[j];}" +
        "var tas=document.querySelectorAll('textarea,[contenteditable=\"true\"]'),best=null,bestY=-1;" +
        "for(var k=0;k<tas.length;k++){if(!BC.vis(tas[k]))continue;var y=tas[k].getBoundingClientRect().top;" +
        "if(y>bestY){bestY=y;best=tas[k];}}return best;}," +
        "isLogin:function(){var p=(location.pathname||'').toLowerCase();" +
        "if(p.indexOf('login')>=0||p.indexOf('signin')>=0||p.indexOf('/auth')>=0)return true;" +
        "if(document.querySelector('input[type=\"password\"]'))return true;" +
        "var nodes=document.querySelectorAll('a,button');" +
        "for(var i=0;i<nodes.length;i++){var t=(nodes[i].textContent||'').trim().toLowerCase();" +
        "if(t==='masuk'||t==='login'||t==='log in'||t==='sign in')return true;}return false;}," +
        "text:function(el){if(!el)return '';return el.value!==undefined&&el.value!==null?el.value:(el.textContent||'');}," +
        "norm:function(x){return (x||'').replace(/\\s+/g,' ').trim();}," +
        "msgs:function(){var sels=['[data-testid*=\"user\" i]','[data-role=\"user\"]','[data-testid*=\"assistant\" i]','[data-role=\"assistant\"]','article','[role=\"article\"]','main [class*=\"message\" i]'];" +
        "for(var i=0;i<sels.length;i++){var els=document.querySelectorAll(sels[i]);var out=[];" +
        "for(var j=0;j<els.length;j++){var t=BC.norm(els[j].innerText||els[j].textContent||'');if(t)out.push(t);}" +
        "if(out.length)return out;}return [];}," +
        "snapshot:function(){var m=BC.msgs();var comp=BC.composer();" +
        "var tail=document.body?BC.norm(document.body.innerText||'').slice(-3000):'';" +
        "window.__remuseBefore={count:m.length,last:m.length?m[m.length-1]:'',tail:tail," +
        "composer:comp?BC.norm(BC.text(comp)):'',token:BC_TOKEN};return window.__remuseBefore;}," +
        "report:function(o){o.job=BC_TOKEN;o.gen=BC_TOKEN;var s=JSON.stringify(o);" +
        "try{RemuseJob.onEvent(s);}catch(e){}return s;}};" ;

    public static final String BC_DETECT = bcDetect("");
    public static String bcDetect(String token) {
        return bcPrelude(token) +
        "(function(){var o={step:'detect',state:'unknown',url:location.href};try{var c=BC.composer();" +
        "if(c&&!c.disabled&&!c.readOnly)o.state='composer';else if(BC.isLogin())o.state='login';" +
        "}catch(e){o.err=''+e;}return BC.report(o);})()";
    }

    public static String bcInsert(String text) { return bcInsert(text, ""); }
    public static String bcInsert(String text, String token) {
        return bcPrelude(token) +
        "(function(){var o={step:'insert',ok:false};try{var el=BC.composer();if(!el){o.reason='nocomposer';return BC.report(o);}" +
        "var text=" + quote(text) + ";var existing=BC.norm(BC.text(el));" +
        "if(existing&&existing!==BC.norm(text)&&existing.indexOf(BC.norm(text))<0)" +
        "{o.reason='draft';o.existing=existing.length;return BC.report(o);}" +
        "if(existing===BC.norm(text)){o.ok=true;o.via='already';return BC.report(o);}" +
        "el.focus();" +
        "if(el.tagName==='TEXTAREA'||el.tagName==='INPUT'){" +
        "var proto=el.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;" +
        "var desc=Object.getOwnPropertyDescriptor(proto,'value');" +
        "if(desc&&desc.set)desc.set.call(el,text);else el.value=text;" +
        "try{el.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertText',data:text}));}" +
        "catch(e){el.dispatchEvent(new Event('input',{bubbles:true}));}" +
        "el.dispatchEvent(new Event('change',{bubbles:true}));}" +
        "else{var done=false;try{var sel=getSelection();var range=document.createRange();" +
        "range.selectNodeContents(el);sel.removeAllRanges();sel.addRange(range);" +
        "done=document.execCommand('insertText',false,text);}catch(e){}" +
        "if(!done){el.textContent=text;el.dispatchEvent(new Event('input',{bubbles:true}));}}" +
        "o.ok=BC.norm(BC.text(el)).indexOf(BC.norm(text))>=0;if(!o.ok)o.reason='notapplied';" +
        "}catch(e){o.reason='error';o.err=''+e;}return BC.report(o);})()";
    }

    /**
     * v1.1.3 Bagikan dari aplikasi lain: teks masuk kolom chat TANPA
     * dikirim. Berbeda dari bcInsert (job, menolak menimpa draft),
     * teks bagikan DITAMBAHKAN sesudah draft yang ada dengan pemisah
     * baris baru — draft pengguna tidak hilang, pengguna memeriksa
     * lalu mengirim sendiri lewat tombol kirim.
     */
    public static String shareInsert(String text, String token) {
        return bcPrelude(token) +
        "(function(){var o={step:'share-insert',ok:false};try{var el=BC.composer();" +
        "if(!el||el.disabled||el.readOnly){o.reason='nocomposer';return BC.report(o);}" +
        "var text=" + quote(text) + ";var existing=BC.text(el);" +
        "if(existing&&BC.norm(text)&&BC.norm(existing).indexOf(BC.norm(text))>=0)" +
        "{o.ok=true;o.via='already';el.focus();return BC.report(o);}" +
        "var combined=existing?existing.replace(/\\s+$/,'')+'\\n'+text:text;" +
        "el.focus();" +
        "if(el.tagName==='TEXTAREA'||el.tagName==='INPUT'){" +
        "var proto=el.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;" +
        "var desc=Object.getOwnPropertyDescriptor(proto,'value');" +
        "if(desc&&desc.set)desc.set.call(el,combined);else el.value=combined;" +
        "try{el.setSelectionRange(combined.length,combined.length);}catch(e){}" +
        "try{el.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertText',data:text}));}" +
        "catch(e){el.dispatchEvent(new Event('input',{bubbles:true}));}" +
        "el.dispatchEvent(new Event('change',{bubbles:true}));}" +
        "else{var done=false;try{var sel=getSelection();var range=document.createRange();" +
        "range.selectNodeContents(el);sel.removeAllRanges();sel.addRange(range);" +
        "done=document.execCommand('insertText',false,combined);}catch(e){}" +
        "if(!done){el.textContent=combined;el.dispatchEvent(new Event('input',{bubbles:true}));}}" +
        "o.ok=BC.norm(BC.text(el)).indexOf(BC.norm(text))>=0;if(!o.ok)o.reason='notapplied';" +
        "}catch(e){o.reason='error';o.err=''+e;}return BC.report(o);})()";
    }

    /**
     * v1.1.3 Enter = baris baru di kolom chat muse.ai (saklar
     * Pengaturan, default hidup). Listener keydown capture di
     * document: hanya Enter polos sungguhan dari keyboard
     * (e.isTrusted; Enter sintetis fallback kirim job bcSend tidak
     * boleh ikut dicegat), tanpa Shift/Ctrl/Meta/Alt, bukan
     * komposisi IME, yang targetnya kolom chat; dicegat sebelum
     * handler halaman sempat mengirim, lalu baris baru disisipkan di
     * posisi kursor. Kirim tetap tombol kirim. Dipasang sekali per
     * dokumen; suntik ulang hanya memperbarui bendera hidup/mati,
     * jadi navigasi SPA (dokumen sama, komposer baru) tetap tertutup
     * karena komposer dicari ulang tiap ketukan.
     */
    public static String enterNewline(boolean on) {
        return bcPrelude("") +
        "(function(){window.__remuseEnterNewlineOn=" + on + ";" +
        "if(window.__remuseEnterNewlineHook)return;window.__remuseEnterNewlineHook=true;" +
        "document.addEventListener('keydown',function(e){" +
        "if(!window.__remuseEnterNewlineOn||!e.isTrusted)return;" +
        "if(!(e.key==='Enter'||e.keyCode===13))return;" +
        "if(e.shiftKey||e.ctrlKey||e.metaKey||e.altKey||e.isComposing)return;" +
        "var el=null;try{el=BC.composer();}catch(x){}if(!el)return;" +
        "if(e.target!==el&&!(el.contains&&el.contains(e.target)))return;" +
        "e.preventDefault();e.stopPropagation();" +
        "if(e.stopImmediatePropagation)e.stopImmediatePropagation();" +
        "try{if(el.tagName==='TEXTAREA'||el.tagName==='INPUT'){" +
        "var start=el.selectionStart==null?el.value.length:el.selectionStart;" +
        "var end=el.selectionEnd==null?start:el.selectionEnd;" +
        "var next=el.value.substring(0,start)+'\\n'+el.value.substring(end);" +
        "var proto=el.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;" +
        "var desc=Object.getOwnPropertyDescriptor(proto,'value');" +
        "if(desc&&desc.set)desc.set.call(el,next);else el.value=next;" +
        "try{el.setSelectionRange(start+1,start+1);}catch(x){}" +
        "try{el.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertLineBreak',data:null}));}" +
        "catch(x){el.dispatchEvent(new Event('input',{bubbles:true}));}}" +
        "else{var done=false;try{done=document.execCommand('insertLineBreak');}catch(x){}" +
        "if(!done)try{document.execCommand('insertText',false,'\\n');}catch(x){}}" +
        "}catch(x){}},true);})()";
    }

    public static String bcSend(String needle, boolean allowClick, boolean clickedBefore) { return bcSend(needle, allowClick, clickedBefore, ""); }
    public static String bcSend(String needle, boolean allowClick, boolean clickedBefore, String token) {
        return bcPrelude(token) +
        "(function(){var o={step:'send',ok:false,clicked:false,via:null};try{" +
        "var allowClick=" + allowClick + ";var needle=" + quote(needle) + ";var clickedBefore=" + clickedBefore + ";" +
        "var comp=BC.composer();" +
        "if(clickedBefore&&(!comp||BC.norm(BC.text(comp)).indexOf(BC.norm(needle))<0)){o.ok=true;o.via='already';return BC.report(o);}" +
        "function lab(b){return ((b.getAttribute('aria-label')||'')+' '+(b.getAttribute('title')||'')+' '+" +
        "(b.getAttribute('data-testid')||'')+' '+(b.textContent||'')).toLowerCase();}" +
        "var scopes=[];if(comp){var f=comp.closest('form');if(f)scopes.push(f);" +
        "var c=comp.parentElement;for(var i=0;i<5&&c;i++){scopes.push(c);c=c.parentElement;}}scopes.push(document);" +
        "var btn=null,disabledSeen=false;for(var s=0;s<scopes.length&&!btn;s++){var btns=scopes[s].querySelectorAll('button,[role=\"button\"],input[type=\"submit\"]');" +
        "for(var j=0;j<btns.length;j++){var l=lab(btns[j]);" +
        "var labelled=l.indexOf('send')>=0||l.indexOf('kirim')>=0||btns[j].getAttribute('type')==='submit';" +
        "if(!labelled)continue;if(BC.vis(btns[j])&&!btns[j].disabled&&btns[j].getAttribute('aria-disabled')!=='true'){btn=btns[j];break;}" +
        "if(s<scopes.length-1&&BC.vis(btns[j]))disabledSeen=true;}}" +
        "if(btn&&allowClick){BC.snapshot();btn.click();o.ok=true;o.clicked=true;o.via='button';return BC.report(o);}" +
        "if(btn){o.reason='stillready';return BC.report(o);}" +
        "if(disabledSeen){o.reason='notready';return BC.report(o);}" +
        "if(comp&&allowClick){BC.snapshot();comp.focus();" +
        "['keydown','keypress','keyup'].forEach(function(t){comp.dispatchEvent(new KeyboardEvent(t," +
        "{key:'Enter',code:'Enter',keyCode:13,which:13,bubbles:true,cancelable:true}));});" +
        "o.ok=true;o.clicked=true;o.via='enter';}" +
        "else o.reason=comp?'stillready':'nocomposer';" +
        "}catch(e){o.reason='error';o.err=''+e;}return BC.report(o);})()";
    }

    public static String bcVerify(String needle, boolean clickedBefore) {
        return bcVerify(needle, clickedBefore, "");
    }
    public static String bcVerify(String needle, boolean clickedBefore, String token) {
        return bcPrelude(token) +
        "(function(){var o={step:'verify',found:false,composerClear:false,composerTextGone:false,changed:false,isLogin:false,url:location.href};try{" +
        "var needle=" + quote(needle) + ";var comp=BC.composer();" +
        "var ct=comp?BC.norm(BC.text(comp)):'';var n=BC.norm(needle).toLowerCase();" +
        "o.composerClear=!!comp&&ct==='';" +
        "o.composerTextGone=!!comp&&(n===''||ct.toLowerCase().indexOf(n)<0);" +
        "o.isLogin=BC.isLogin();" +
        "var before=window.__remuseBefore;var msgs=BC.msgs();" +
        "var last=msgs.length?msgs[msgs.length-1]:'';" +
        "if(before&&before.token===BC_TOKEN){" +
        "var tail=document.body?BC.norm(document.body.innerText||'').slice(-3000):'';" +
        "o.changed=msgs.length>before.count||(last&&last!==before.last)||tail!==before.tail;}" +
        // v1.9.7: verifikasi utama = pesan terlihat di teks halaman di
        // luar komposer (selector pesan muse.ai tidak selalu ada).
        // Needle pendek wajib batas kata/baris agar kata UI tidak
        // memalsukan terkirim; komposer kosong sesudah klik tetap
        // bukti pendukung di sisi Java.
        "if(n&&document.body){var parts=[];" +
        "var walker=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT);var node;" +
        "while(node=walker.nextNode()){if(comp&&node.parentNode&&(node.parentNode===comp||comp.contains(node)))continue;" +
        "if(node.nodeValue)parts.push(node.nodeValue);}" +
        "var hay=' '+BC.norm(parts.join(' ')).toLowerCase()+' ';" +
        "var probes=n.length>=8?[n,n.substring(0,80)]:[' '+n+' ',' '+n+'\\n'];" +
        "for(var i=0;i<probes.length;i++)if(probes[i]&&hay.indexOf(probes[i])>=0){o.found=true;break;}}" +
        "}catch(e){o.err=''+e;}return BC.report(o);})()";
    }

    /**
     * Baca balasan asisten terakhir (Muse Talk / Broadcast wantReply).
     * v1.9.7: tiga pola berurutan — (1) selector asisten terstruktur,
     * (2) teks sesudah kemunculan terakhir pesan pengguna di halaman
     * (diff gema; muse.ai terkini tidak selalu memberi article/
     * data-role), (3) kosong. Fallback lama "seluruh body" dicabut:
     * ia selalu memuat pesan pengguna sehingga putusan Java lama
     * menolaknya selamanya dan Talk macet menunggu. Baseline
     * (needle kosong) hanya dari pola terstruktur.
     */
    public static final String LAST_REPLY = lastReply("");
    public static String lastReply(String token) { return lastReply(token, ""); }
    public static String lastReply(String token, String needle) {
        return bcPrelude(token) +
        "(function(){var o={step:'reply',text:'',working:false,composerReady:false,source:'',vis:(document.visibilityState||''),url:location.href};try{" +
        "var needle=" + quote(needle == null ? "" : needle) + ";" +
        // v1.10.3: working hanya tombol stop yang BENAR-BENAR terlihat;
        // label stop tersembunyi/menetap di DOM membuat working=true
        // selamanya dan balasan utuh menunggu pengaman stabil lama.
        "var btns=document.querySelectorAll('button,[role=\"button\"]');" +
        "for(var j=0;j<btns.length;j++){var lab=((btns[j].getAttribute('aria-label')||'')+' '+" +
        "(btns[j].getAttribute('data-testid')||'')+' '+(btns[j].textContent||'')).toLowerCase();" +
        "if((lab.indexOf('stop')>=0||lab.indexOf('berhenti')>=0)&&BC.vis(btns[j])){o.working=true;break;}}" +
        "var comp=BC.composer();" +
        // Komposer aktif+kosong = halaman siap pesan berikut (sinyal
        // selesai nyata walau label responding/stop menetap).
        "if(comp){var cv=('value' in comp?comp.value:(comp.innerText||comp.textContent||''))||'';" +
        "o.composerReady=!comp.disabled&&comp.getAttribute('aria-disabled')!=='true'" +
        "&&comp.getAttribute('contenteditable')!=='false'&&!cv.trim();}" +
        "var sels=['[data-testid*=\"assistant\" i]','[data-role=\"assistant\"]','[class*=\"assistant\" i]'," +
        "'[data-testid*=\"response\" i]','article','[role=\"article\"]','main [class*=\"message\" i]'];" +
        // v1.10.6: elemen reaksi emoji di pesan pengguna bukan balasan;
        // utamakan isi berhuruf, emoji saja hanya cadangan terakhir.
        "function emojiOnly(t){var s=(t||'').replace(/[\\s\\uFE0F\\u200D]/g,'');" +
        "return !!s&&s.length<=16&&!/[\\p{L}\\p{N}]/u.test(s);}" +
        // v1.12.1: teks script/style/noscript/template bukan balasan
        // (bukti lapangan dump TURBOPACK/__next_f tertangkap Talk).
        // Fallback textContent hanya milik probe usage, bukan di sini:
        // teks elemen dibangun dari text node di luar elemen tersembunyi.
        "function hiddenEl(el){var e=el;while(e){var tag=(e.tagName||'').toLowerCase();" +
        "if(tag==='script'||tag==='style'||tag==='noscript'||tag==='template'||tag==='head')return true;" +
        "e=e.parentElement;}return false;}" +
        "function elText(el){if(hiddenEl(el))return '';var it=el.innerText||'';if(it.trim())return it.trim();" +
        "var out=[];var w=document.createTreeWalker(el,NodeFilter.SHOW_TEXT);var nd;" +
        "while(nd=w.nextNode()){if(hiddenEl(nd.parentNode)||reactionEl(nd.parentNode))continue;" +
        "var nv=(nd.nodeValue||'').trim();if(nv)out.push(nv);}return out.join('\\n');}" +
        "function reactionEl(el){var e=el;for(var d=0;e&&d<4;d++,e=e.parentElement){" +
        "var m=(((e.getAttribute&&e.getAttribute('aria-label'))||'')+' '+((e.getAttribute&&e.getAttribute('data-testid'))||'')+' '+((e.className&&e.className.baseVal!==undefined?e.className.baseVal:e.className)||'')).toLowerCase();" +
        "if(m.indexOf('reaction')>=0||m.indexOf('react')>=0)return true;}return false;}" +
        "var best='',emojiBest='';for(var s=0;s<sels.length&&!best;s++){var els=document.querySelectorAll(sels[s]);" +
        "for(var i=els.length-1;i>=0;i--){if(comp&&els[i].contains(comp))continue;" +
        "if(reactionEl(els[i])||hiddenEl(els[i]))continue;" +
        "var t=elText(els[i]);" +
        "if(t&&t.length<20000){if(emojiOnly(t)){if(!emojiBest)emojiBest=t;continue;}" +
        "best=t;o.source=sels[s];break;}}}" +
        "if(!best&&emojiBest){best=emojiBest;o.source='emoji';}" +
        "var n=BC.norm(needle);" +
        "if(n&&document.body){" +
        // v1.10.4: innerText bergantung render — di WebView slot latar
        // ia bisa kosong/basi walau DOM sudah memuat balasan (bukti
        // lapangan textLen=0 234 dtk, verify text-node tetap found).
        // Bila gema tak ketemu di innerText, bangun baris dari text
        // node (textContent per simpul, bebas layout).
        "var lines=(document.body.innerText||'').split('\\n');" +
        "var at=-1;for(var li=lines.length-1;li>=0;li--){" +
        "if(BC.norm(lines[li]).toLowerCase()===n.toLowerCase()){at=li;break;}}" +
        "if(at<0)for(var lj=lines.length-1;lj>=0;lj--){" +
        "if(BC.norm(lines[lj]).toLowerCase().indexOf(n.toLowerCase())>=0){at=lj;break;}}" +
        "if(at<0){var tn=[];var walker=document.createTreeWalker(document.body,NodeFilter.SHOW_TEXT);var node;" +
        "while(node=walker.nextNode()){if(node.parentNode&&(reactionEl(node.parentNode)||hiddenEl(node.parentNode)))continue;" +
        "var nv=(node.nodeValue||'').trim();if(nv)tn.push(nv);}" +
        "for(var lk2=tn.length-1;lk2>=0;lk2--){" +
        "if(BC.norm(tn[lk2]).toLowerCase()===n.toLowerCase()||BC.norm(tn[lk2]).toLowerCase().indexOf(n.toLowerCase())>=0){at=lk2;lines=tn;o.source='diff-textnode';break;}}}" +
        "if(at>=0){var chrome={'message':1,'pesan':1,'message...':1,'tulis pesan':1," +
        "'ask anything':1,'send a message':1};" +
        "var out=[];for(var lk=at+1;lk<lines.length;lk++){" +
        "var line=lines[lk].trim();if(!line)continue;" +
        "if(/turbopack|__next_f|requestAnimationFrame\\(function|static\\/immutable\\/chunks/i.test(line))break;" +
        "if(chrome[line.toLowerCase()])break;" +
        "out.push(line);}" +
        // Baris reaksi emoji di awal diff dibuang bila jawaban utama
        // berhuruf menyusul; opsi di akhir balasan tetap ikut.
        "while(out.length>1&&emojiOnly(out[0])&&/[\\p{L}\\p{N}]/u.test(out.slice(1).join(' ')))out.shift();" +
        "var diff=out.join('\\n').trim();" +
        // Diff sesudah gema lebih dipercaya daripada wadah terstruktur
        // yang memuat gema+balasan sekaligus; pakai yang lebih bersih.
        "if(diff&&(!emojiOnly(diff)||!best||emojiOnly(best)))" +
        "{best=diff;if(o.source!=='diff-textnode')o.source='diff';}}}" +
        "o.text=best.substring(0,6000);}catch(e){o.err=''+e;}" +
        "return BC.report(o);})()";
    }

    /**
     * Observer kuota v1.1.6 — pola RH Tech muse-multi diikuti persis
     * (rencana KUOTA-ANALISIS-MENDALAM.md): dibaca di halaman akun
     * yang sedang hidup, bukan job antre ke slot dingin. Injeksi di
     * onPageFinished halaman muse.ai; sync awal 1,4 dtk; tab hangat
     * dibuka lagi sync langsung (onResume); sesudah request chat
     * sync 2,2 dtk. Action id dari script halaman aktif
     * (cache:'force-cache', regex 40-42 hex) lalu fallback tunggal
     * 406cd... tidak di-cache persisten. POST pathname aktif lalu
     * '/', body selalu [{includeAgreement:false}]. Parse RSC
     * termasuk usageRowValueLabel/topupRowValueLabel/statusSubtitle.
     * Tangkap pasif fetch aplikasi sendiri + MutationObserver DOM.
     * Satu-satunya adaptasi: label DOM Bahasa Indonesia di samping
     * Inggris (UI pengguna berbahasa Indonesia), dinyatakan di
     * komentar extractDomUsage. Hasil lewat
     * RemuseBridge.onUsageParsed/onUsageSyncFailed; kegagalan selalu
     * dilaporkan dengan alasan persis (http/no-subscription/network
     * + endpoint + dom) agar detail tidak membeku seperti job lama.
     */
    public static final String USAGE_OBSERVER_JS =
        "(function() {\n" +
        "  if (!/(^|\\.)muse\\.ai$/i.test(location.hostname || '')) return;\n" +
        "\n" +
        "  var FALLBACK_SUB_ACTION_ID = '406cd44441421b58cea8309747129141947de9f499';\n" +
        "  function trace(step) { window.__remuseQuotaStep = step; }\n" +
        "  function textWithTimeout(res, ms) { return Promise.race([res.text(), new Promise(function(_, rej) { setTimeout(function() { var e = new Error('timeout'); e.__remuseTimeout = true; rej(e); }, ms); })]); }\n" +
        "\n" +
        "  function parseSubscriptionObject(sub) {\n" +
        "    if (!sub || typeof sub !== 'object') return null;\n" +
        "    var usage = sub.usage || {};\n" +
        "    var weeklyPct = typeof usage.percentUsed === 'number' ? Math.round(usage.percentUsed) : null;\n" +
        "    if (weeklyPct === null && typeof sub.usageRowValueLabel === 'string') {\n" +
        "      var wm = sub.usageRowValueLabel.match(/(\\d{1,3})\\s*%/);\n" +
        "      if (wm) weeklyPct = parseInt(wm[1], 10);\n" +
        "    }\n" +
        "\n" +
        "    var resetText = '';\n" +
        "    if (typeof sub.statusSubtitle === 'string' && sub.statusSubtitle.trim()) {\n" +
        "      resetText = sub.statusSubtitle\n" +
        "        .replace(/^weekly\\s+limit\\s+resets?(?:\\s+on)?\\s+/i, '')\n" +
        "        .replace(/^batas\\s+mingguan\\s+(?:diatur\\s+ulang|reset)(?:\\s+pada)?\\s+/i, '')\n" +
        "        .replace(/^resets?(?:\\s+on)?\\s+/i, '')\n" +
        "        .replace(/^diatur\\s+ulang(?:\\s+pada)?\\s+/i, '')\n" +
        "        .trim();\n" +
        "    } else if (typeof usage.resetsAt === 'number' && usage.resetsAt > 0) {\n" +
        "      try {\n" +
        "        var d = new Date(usage.resetsAt * 1000);\n" +
        "        resetText = d.toLocaleDateString('en-US', { month: 'short', day: 'numeric' });\n" +
        "      } catch (e) {}\n" +
        "    }\n" +
        "\n" +
        "    var planName = '';\n" +
        "    if (typeof sub.usageRowLabel === 'string' && sub.usageRowLabel.trim()) {\n" +
        "      planName = sub.usageRowLabel.trim();\n" +
        "    } else if (sub.tier && typeof sub.tier.name === 'string') {\n" +
        "      planName = sub.tier.name.trim();\n" +
        "    }\n" +
        "\n" +
        "    var addPct = null;\n" +
        "    var addLeft = '';\n" +
        "    if (typeof sub.topupRowValueLabel === 'string' && sub.topupRowValueLabel.trim()) {\n" +
        "      var am = sub.topupRowValueLabel.match(/(\\d{1,3})\\s*%\\s*(?:used|digunakan|terpakai)(?:\\s*\\(([^)]+)\\))?/i);\n" +
        "      if (am) {\n" +
        "        addPct = parseInt(am[1], 10);\n" +
        "        if (am[2]) addLeft = am[2].trim();\n" +
        "      } else {\n" +
        "        addLeft = sub.topupRowValueLabel.trim();\n" +
        "      }\n" +
        "    }\n" +
        "    if (addPct === null && typeof sub.topupTotal === 'number' && sub.topupTotal > 0 && typeof sub.topupBalance === 'number') {\n" +
        "      addPct = Math.max(0, Math.min(100, Math.round((1 - (sub.topupBalance / sub.topupTotal)) * 100)));\n" +
        "    }\n" +
        "    if (!addLeft && typeof sub.topupBalance === 'number' && sub.topupBalance > 0) {\n" +
        "      addLeft = String(Math.round(sub.topupBalance));\n" +
        "    }\n" +
        "    var addPermanent = !!(\n" +
        "      (typeof sub.topupTotal === 'number' && sub.topupTotal > 0) ||\n" +
        "      (typeof sub.topupBalance === 'number' && sub.topupBalance > 0) ||\n" +
        "      (typeof sub.topupRowLabel === 'string' && sub.topupRowLabel.trim())\n" +
        "    );\n" +
        "\n" +
        "    if (weeklyPct === null && addPct === null) return null;\n" +
        "    return {\n" +
        "      planName: planName,\n" +
        "      weeklyUsedPercent: weeklyPct,\n" +
        "      weeklyResetText: resetText,\n" +
        "      additionalUsedPercent: addPct,\n" +
        "      additionalLeftText: addLeft,\n" +
        "      additionalPermanent: addPermanent\n" +
        "    };\n" +
        "  }\n" +
        "\n" +
        "  function parseRscText(text) {\n" +
        "    if (!text || text.indexOf('\"subscription\"') === -1) return null;\n" +
        "    var lines = text.split(/\\r?\\n/);\n" +
        "    for (var i = 0; i < lines.length; i++) {\n" +
        "      var line = lines[i].trim();\n" +
        "      var colonIdx = line.indexOf(':');\n" +
        "      var jsonPart = colonIdx > 0 && colonIdx <= 4 ? line.slice(colonIdx + 1) : line;\n" +
        "      if (jsonPart.charAt(0) !== '{') continue;\n" +
        "      try {\n" +
        "        var parsed = JSON.parse(jsonPart);\n" +
        "        if (parsed && parsed.subscription) {\n" +
        "          return parseSubscriptionObject(parsed.subscription);\n" +
        "        }\n" +
        "      } catch (e) {}\n" +
        "    }\n" +
        "    return null;\n" +
        "  }\n" +
        "\n" +
        "  // Adaptasi satu-satunya dari pola referensi: label DOM Bahasa\n" +
        "  // Indonesia (\"Penggunaan\", \"% digunakan\", \"Token tambahan\",\n" +
        "  // \"Batas mingguan diatur ulang pada ...\", \"tidak pernah\n" +
        "  // kedaluwarsa\") di samping label Inggris referensi, karena UI\n" +
        "  // muse.ai pengguna berbahasa Indonesia.\n" +
        "  function extractDomUsage() {\n" +
        "    var body = document.body;\n" +
        "    if (!body) return null;\n" +
        "    var rawText = body.innerText || '';\n" +
        "    if (!rawText || (rawText.indexOf('% used') === -1 && rawText.indexOf('% digunakan') === -1\n" +
        "        && rawText.indexOf('Weekly limit') === -1 && rawText.indexOf('Batas mingguan') === -1)) {\n" +
        "      return null;\n" +
        "    }\n" +
        "\n" +
        "    var lines = rawText.split(/\\r?\\n/).map(function(s) { return s.trim(); }).filter(Boolean);\n" +
        "    var usageIdx = -1;\n" +
        "    for (var i = 0; i < lines.length; i++) {\n" +
        "      if (/^(usage|penggunaan|pemakaian)$/i.test(lines[i])) {\n" +
        "        usageIdx = i;\n" +
        "        break;\n" +
        "      }\n" +
        "    }\n" +
        "\n" +
        "    var slice = usageIdx >= 0 ? lines.slice(usageIdx + 1, usageIdx + 24) : lines;\n" +
        "    var endIdx = slice.length;\n" +
        "    for (var j = 0; j < slice.length; j++) {\n" +
        "      if (/^(language|bahasa|appearance|tampilan|meta account|akun meta|redeem invite code)$/i.test(slice[j])) {\n" +
        "        endIdx = j;\n" +
        "        break;\n" +
        "      }\n" +
        "    }\n" +
        "    var block = slice.slice(0, endIdx);\n" +
        "    var addIdx = -1;\n" +
        "    for (var k = 0; k < block.length; k++) {\n" +
        "      if (/additional\\s+tokens|token\\s+tambahan/i.test(block[k])) {\n" +
        "        addIdx = k;\n" +
        "        break;\n" +
        "      }\n" +
        "    }\n" +
        "\n" +
        "    var weeklyLines = addIdx >= 0 ? block.slice(0, addIdx) : block;\n" +
        "    var addLines = addIdx >= 0 ? block.slice(addIdx) : [];\n" +
        "\n" +
        "    var weeklyText = weeklyLines.join('\\n');\n" +
        "    var addText = addLines.join('\\n');\n" +
        "\n" +
        "    var weeklyPctMatch = weeklyText.match(/(\\d{1,3})\\s*%\\s*(?:used|digunakan|terpakai)/i);\n" +
        "    var weeklyResetMatch = weeklyText.match(/weekly\\s+limit\\s+resets?(?:\\s+on)?\\s+([^\\n]+)/i)\n" +
        "      || weeklyText.match(/batas\\s+mingguan\\s+(?:diatur\\s+ulang|reset)(?:\\s+pada)?\\s+([^\\n]+)/i);\n" +
        "    var planName = '';\n" +
        "    for (var p = 0; p < weeklyLines.length; p++) {\n" +
        "      var line = weeklyLines[p];\n" +
        "      if (/%|\\bweekly\\b|\\bmingguan\\b|\\bupgrade\\b|\\bnever expires\\b|\\btidak pernah kedaluwarsa\\b/i.test(line)) continue;\n" +
        "      if (line.length >= 2 && line.length <= 36) {\n" +
        "        planName = line;\n" +
        "        break;\n" +
        "      }\n" +
        "    }\n" +
        "\n" +
        "    var addPctMatch = addText.match(/(\\d{1,3})\\s*%\\s*(?:used|digunakan|terpakai)(?:\\s*\\(([^)]+)\\))?/i);\n" +
        "    var addLeftMatch = addText.match(/\\(([^)]*(?:left|tokens|sisa|token)[^)]*)\\)/i);\n" +
        "    var addPermanent = /never\\s+expires|tidak\\s+pernah\\s+kedaluwarsa/i.test(addText);\n" +
        "\n" +
        "    var weeklyPct = weeklyPctMatch ? parseInt(weeklyPctMatch[1], 10) : null;\n" +
        "    var addPct = addPctMatch ? parseInt(addPctMatch[1], 10) : null;\n" +
        "    if (weeklyPct === null && addPct === null) return null;\n" +
        "\n" +
        "    return {\n" +
        "      planName: planName,\n" +
        "      weeklyUsedPercent: weeklyPct,\n" +
        "      weeklyResetText: weeklyResetMatch ? weeklyResetMatch[1].trim() : '',\n" +
        "      additionalUsedPercent: addPct,\n" +
        "      additionalLeftText: addPctMatch && addPctMatch[2]\n" +
        "        ? addPctMatch[2].trim()\n" +
        "        : (addLeftMatch ? addLeftMatch[1].trim() : ''),\n" +
        "      additionalPermanent: addPermanent\n" +
        "    };\n" +
        "  }\n" +
        "\n" +
        "  function emitQuota(parsed, isManual, source) {\n" +
        "    if (!parsed) return false;\n" +
        "    var key = JSON.stringify(parsed);\n" +
        "    window.__remuseLastUsagePayload = key;\n" +
        "    try { window.RemuseBridge.onUsageParsed(key, !!isManual, source || 'data'); } catch (e) { return false; }\n" +
        "    return true;\n" +
        "  }\n" +
        "\n" +
        "  function fetchWithTimeout(url, opts, ms) {\n" +
        "    var ctl = null; try { ctl = new AbortController(); } catch (e) {}\n" +
        "    var o = {}; opts = opts || {}; for (var k in opts) o[k] = opts[k];\n" +
        "    if (ctl) o.signal = ctl.signal;\n" +
        "    var timer = ctl ? setTimeout(function() { try { ctl.abort(); } catch (e) {} }, ms) : null;\n" +
        "    var race = new Promise(function(_, rej) { setTimeout(function() { var e = new Error('timeout'); e.__remuseTimeout = true; rej(e); }, ms + 500); });\n" +
        "    return Promise.race([window.__remuseRawFetch(url, o), race]).then(function(r) { if (timer) clearTimeout(timer); return r; }, function(e) { if (timer) clearTimeout(timer); if (e && (e.name === 'AbortError' || e.__remuseTimeout)) { var t = new Error('timeout'); t.__remuseTimeout = true; throw t; } throw e; });\n" +
        "  }\n" +
        "\n" +
        "  async function resolveSubscriptionActionId() {\n" +
        "    if (window.__remuseSubActionId) return window.__remuseSubActionId;\n" +
        "    try {\n" +
        "      var scripts = document.querySelectorAll('script[src*=\"/_next/static/\"]');\n" +
        "      var deadline = Date.now() + 6000; trace('discovery');\n" +
        "      for (var i = 0; i < scripts.length && i < 16; i++) {\n" +
        "        if (Date.now() > deadline) break;\n" +
        "        var src = scripts[i].src;\n" +
        "        if (!src) continue;\n" +
        "        try {\n" +
        "          var res = await fetchWithTimeout(src, { cache: 'force-cache' }, Math.max(500, Math.min(3000, deadline - Date.now())));\n" +
        "          var txt = await textWithTimeout(res, Math.max(500, deadline - Date.now()));\n" +
        "          var mPre = txt.match(/\\.A\\((\\d+)\\)\\.then\\(\\(\\{preloadHatchSettingsData\\b/); if (mPre) window.__remusePreloadModId = parseInt(mPre[1], 10);\n" +
        "          var m = txt.match(/createServerReference\\)\\(\"([0-9a-f]{32,64})\"[^)]*\"fetchSubscriptionAction\"\\)/) || txt.match(/[\"']([0-9a-f]{40,42})[\"'][^;\\n]{0,120}\"fetchSubscriptionAction\"/);\n" +
        "          if (m && m[1]) {\n" +
        "            window.__remuseSubActionId = m[1];\n" +
        "            return m[1];\n" +
        "          }\n" +
        "        } catch (e) {}\n" +
        "      }\n" +
        "    } catch (e) {}\n" +
        "    return FALLBACK_SUB_ACTION_ID;\n" +
        "  }\n" +
        "\n" +
        "  async function tryRuntimeCallServer() { trace('runtime');\n" +
        "    var tpGlobal = globalThis.TURBOPACK;\n" +
        "    if (!tpGlobal || Array.isArray(tpGlobal) || typeof tpGlobal.push !== 'function') return null;\n" +
        "    if (!window.__remuseTp) { tpGlobal.push(['__remuse_init__', 999999992, function(ctx) { window.__remuseTp = ctx; }]); tpGlobal.push(['__remuse_run__', { otherChunks: [], runtimeModuleIds: [999999992] }]); }\n" +
        "    var tp = window.__remuseTp; if (!tp) return null;\n" +
        "    if (window.__remusePreloadModId && !window.__remuseSubActionId && typeof tp.A === 'function') { try { await Promise.race([tp.A(window.__remusePreloadModId), new Promise(function(_, rej) { setTimeout(function() { rej(new Error('timeout')); }, 2000); })]); } catch (e) {} }\n" +
        "    var fn = null; if (tp.c && typeof tp.c.values === 'function') { for (var m of tp.c.values()) { if (m && m.exports && typeof m.exports.callServer === 'function') { fn = m.exports.callServer; break; } } }\n" +
        "    if (!fn) return null;\n" +
        "    var aid = window.__remuseSubActionId || '40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63';\n" +
        "    var res = await Promise.race([fn(aid, [{ includeAgreement: true }]), new Promise(function(_, rej) { setTimeout(function() { var e = new Error('timeout'); e.__remuseTimeout = true; rej(e); }, 4000); })]);\n" +
        "    if (res && res.subscription) return parseSubscriptionObject(res.subscription);\n" +
        "    return parseSubscriptionObject(res);\n" +
        "  }\n" +
        "\n" +
        "  async function fetchQuotaDirect(isManual) {\n" +
        "    if (window.__remuseQuotaFetching) {\n" +
        "      // Sync manual yang datang selagi sync otomatis berjalan tidak\n" +
        "      // boleh dilaporkan gagal: antrekan satu putaran lagi.\n" +
        "      if (isManual) window.__remuseQuotaPendingManual = true;\n" +
        "      return false;\n" +
        "    }\n" +
        "    window.__remuseQuotaFetching = true;\n" +
        "    var lastReason = 'no-subscription';\n" +
        "    try {\n" +
        "      var actionId = await resolveSubscriptionActionId();\n" +
        "      try { var rt = await tryRuntimeCallServer(); if (rt) return emitQuota(rt, isManual, 'data'); } catch (eRt) { lastReason = (eRt && eRt.__remuseTimeout ? 'timeout' : 'runtime') + '@callServer'; }\n" +
        "      trace('post'); var retried409 = false;\n" +
        "      var endpoints = [location.pathname || '/']; if (endpoints[0] !== '/') endpoints.push('/');\n" +
        "      for (var ei = 0; ei < endpoints.length; ei++) {\n" +
        "        try {\n" +
        "          var res = await fetchWithTimeout(endpoints[ei], {\n" +
        "            method: 'POST',\n" +
        "            credentials: 'include',\n" +
        "            headers: {\n" +
        "              'Accept': 'text/x-component',\n" +
        "              'Content-Type': 'text/plain;charset=UTF-8',\n" +
        "              'Next-Action': actionId\n" +
        "            },\n" +
        "            body: JSON.stringify([{ includeAgreement: false }])\n" +
        "          }, 5000);\n" +
        "          if (res && res.status === 409 && !retried409) { retried409 = true; trace('post-409-retry'); res = await fetchWithTimeout(endpoints[ei], { method: 'POST', credentials: 'include', headers: { 'Accept': 'text/x-component', 'Content-Type': 'text/plain;charset=UTF-8', 'Next-Action': actionId }, body: JSON.stringify([{ includeAgreement: true }]) }, 5000); }\n" +
        "          if (res && res.ok) {\n" +
        "            var txt = await textWithTimeout(res, 3000);\n" +
        "            var parsed = parseRscText(txt);\n" +
        "            if (parsed) {\n" +
        "              return emitQuota(parsed, isManual, 'data');\n" +
        "            }\n" +
        "            lastReason = 'no-subscription@' + endpoints[ei];\n" +
        "          } else {\n" +
        "            lastReason = 'http-' + (res ? res.status : 0) + '@' + endpoints[ei];\n" +
        "          }\n" +
        "        } catch (e) {\n" +
        "          lastReason = (e && e.__remuseTimeout ? 'timeout@' : 'network@') + endpoints[ei] + ':' + String(e && e.message || e || 'error').slice(0, 80);\n" +
        "        }\n" +
        "      }\n" +
        "    } catch (e) {\n" +
        "      lastReason = 'error:' + String(e && e.message || e || 'error').slice(0, 80);\n" +
        "    } finally {\n" +
        "      window.__remuseQuotaFetching = false;\n" +
        "      window.__remuseQuotaLastReason = lastReason;\n" +
        "      if (window.__remuseQuotaPendingManual) {\n" +
        "        window.__remuseQuotaPendingManual = false;\n" +
        "        setTimeout(function() { window.__remuseSyncUsageNow(true); }, 300);\n" +
        "      }\n" +
        "    }\n" +
        "    return false;\n" +
        "  }\n" +
        "\n" +
        "  window.__remuseSyncUsageNow = async function(isManual) {\n" +
        "    trace('start');\n" +
        "    // v1.1.9 ping segera: Java tahu JS hidup + bridge terlihat,\n" +
        "    // dan menahan pause WebView selama sync ini berjalan\n" +
        "    // (sync otomatis JS sebelumnya tak terlihat Java, jadi\n" +
        "    // onPause membekukan deadline-nya diam-diam).\n" +
        "    try { window.RemuseBridge.onUsageSyncPing(isManual ? 'manual' : 'auto'); } catch (e) {}\n" +
        "    var work = (async function() {\n" +
        "      var ok = await fetchQuotaDirect(isManual);\n" +
        "      if (!ok && window.__remuseQuotaFetching) return true;\n" +
        "      if (!ok) { trace('dom'); ok = emitQuota(extractDomUsage(), isManual, 'ui'); }\n" +
        "      if (!ok) {\n" +
        "        try { window.RemuseBridge.onUsageSyncFailed((window.__remuseQuotaLastReason || 'no-subscription') + ';dom [step=' + (window.__remuseQuotaStep || '?') + ']', !!isManual); } catch (e) {}\n" +
        "      }\n" +
        "      return ok;\n" +
        "    })();\n" +
        "    // v1.1.9 deadline dibersihkan bila work selesai duluan;\n" +
        "    // sebelumnya timer tetap menembak 18 dtk sesudah sukses\n" +
        "    // dan menimpa hasil bagus dengan kegagalan palsu.\n" +
        "    var settled = false;\n" +
        "    var deadlineTimer = setTimeout(function() {\n" +
        "      if (settled) return; settled = true;\n" +
        "      window.__remuseQuotaFetching = false;\n" +
        "      try { window.RemuseBridge.onUsageSyncFailed('timeout@sync-18s;dom [step=' + (window.__remuseQuotaStep || '?') + ']', !!isManual); } catch (e) {}\n" +
        "    }, 18000);\n" +
        "    work.then(function() { settled = true; clearTimeout(deadlineTimer); },\n" +
        "              function() { settled = true; clearTimeout(deadlineTimer); });\n" +
        "    return work;\n" +
        "  };\n" +
        "\n" +
"  if (!window.__remuseRawFetch) {\n" +
        "    window.__remuseRawFetch = window.fetch.bind(window);\n" +
        "    window.fetch = async function() {\n" +
        "      var args = arguments;\n" +
        "      var url = typeof args[0] === 'string' ? args[0] : (args[0] && args[0].url) || '';\n" +
        "      var res = await window.__remuseRawFetch.apply(window, args);\n" +
        "      try {\n" +
        "        if (url && (url === '/' || url.indexOf('muse.ai/') !== -1) && url.indexOf('/api/falco') === -1) {\n" +
        "          var clone = res.clone();\n" +
        "          clone.text().then(function(txt) {\n" +
        "            var subParsed = parseRscText(txt);\n" +
        "            if (subParsed) {\n" +
        "              emitQuota(subParsed, false, 'data');\n" +
        "            } else if (/\\/api\\/hatch\\/.*(chat|message|run|agent|stream)/i.test(url)) {\n" +
        "              if (window.__remusePostChatTimer) clearTimeout(window.__remusePostChatTimer);\n" +
        "              window.__remusePostChatTimer = setTimeout(function() {\n" +
        "                window.__remuseSyncUsageNow(false);\n" +
        "              }, 2200);\n" +
        "            }\n" +
        "          }).catch(function() {});\n" +
        "        }\n" +
        "      } catch (e) {}\n" +
        "      return res;\n" +
        "    };\n" +
        "  }\n" +
        "\n" +
        "  if (!window.__remuseUsageObserverInstalled) {\n" +
        "    window.__remuseUsageObserverInstalled = true;\n" +
        "    var timer = null;\n" +
        "    var observer = new MutationObserver(function() {\n" +
        "      if (timer) clearTimeout(timer);\n" +
        "      timer = setTimeout(function() {\n" +
        "        var domParsed = extractDomUsage();\n" +
        "        if (domParsed) emitQuota(domParsed, false, 'ui');\n" +
        "      }, 500);\n" +
        "    });\n" +
        "    if (document.body) {\n" +
        "      observer.observe(document.body, { childList: true, subtree: true, characterData: true });\n" +
        "    }\n" +
        "  }\n" +
        "\n" +
        "  // Auto-sync sekali sesaat sesudah halaman dimuat, tanpa membuka\n" +
        "  // panel Umum/Penggunaan.\n" +
        "  if (!window.__remuseInitialSyncScheduled) {\n" +
        "    window.__remuseInitialSyncScheduled = true;\n" +
        "    setTimeout(function() {\n" +
        "      window.__remuseSyncUsageNow(false);\n" +
        "    }, 1400);\n" +
        "  }\n" +
        "})();";

    /** Sync kuota sekarang di halaman hidup ini (pola scanUsageNow
     *  referensi: reinjeksi observer dulu, lalu panggil sync-nya). */
    public static String usageSyncNow(boolean manual) {
        // v1.1.9 nilai balik penanda untuk ValueCallback Java:
        // membedakan JS mati (callback tak pernah datang), fungsi
        // sync tak terpasang (hostname bukan muse.ai / observer
        // gagal), dan bridge tak terlihat JS.
        return USAGE_OBSERVER_JS
                + ";(function(){try{var fn=typeof window.__remuseSyncUsageNow;"
                + "var br=typeof window.RemuseBridge;"
                + "if(fn==='function')window.__remuseSyncUsageNow("
                + (manual ? "true" : "false") + ");"
                + "return 'fn='+fn+' bridge='+br;}"
                + "catch(e){return 'sync-error:'+String(e&&e.message||e);}})();";
    }

    // --- v1.4.0 lampiran gambar: base64 dikirim per potongan, dibangun jadi File,
    //     lalu dipasang ke input[type=file] composer lewat DataTransfer. ---
    public static String attachBegin(String name, String mime) { return attachBegin(name, mime, ""); }
    public static String attachBegin(String name, String mime, String token) {
        return "(function(){window.__remuseAttach={name:" + quote(name) + ",mime:" + quote(mime)
                + ",token:" + quote(token == null ? "" : token) + ",parts:[]};})()";
    }
    public static String attachChunk(String base64) { return attachChunk(base64, ""); }
    public static String attachChunk(String base64, String token) {
        return "(function(){var a=window.__remuseAttach;if(a&&a.token===" + quote(token == null ? "" : token)
                + ")a.parts.push(" + quote(base64) + ");})()";
    }
    public static final String ATTACH_FINISH = attachFinish("");
    public static String attachFinish(String token) { return bcPrelude(token) +
        "(function(){var o={step:'attach',ok:false};try{var a=window.__remuseAttach;" +
        "if(!a||!a.parts.length){o.reason='nodata';return BC.report(o);}" +
        "var bin=atob(a.parts.join(''));var bytes=new Uint8Array(bin.length);" +
        "for(var i=0;i<bin.length;i++)bytes[i]=bin.charCodeAt(i);" +
        "var file=new File([bytes],a.name,{type:a.mime||'image/jpeg'});" +
        "function tryInput(){" +
        "var inputs=document.querySelectorAll('input[type=\"file\"]');var target=null;" +
        "for(var j=0;j<inputs.length;j++){var acc=(inputs[j].accept||'').toLowerCase();" +
        "if(!acc||acc.indexOf('image')>=0||acc.indexOf('*')>=0){target=inputs[j];break;}}" +
        "if(!target&&inputs.length)target=inputs[0];" +
        "if(!target)return 'noinput';" +
        "try{var dt=new DataTransfer();dt.items.add(file);target.files=dt.files;}" +
        "catch(e){return 'assign-failed';}" +
        "target.dispatchEvent(new Event('input',{bubbles:true}));" +
        "target.dispatchEvent(new Event('change',{bubbles:true}));" +
        "return target.files&&target.files.length>0?'ok':'notaccepted';}" +
        "var r=tryInput();" +
        "if(r==='ok'){o.ok=true;return BC.report(o);}" +
        "if(r==='noinput'){" +
        // Coba buka tombol lampirkan/unggah dulu, lalu periksa lagi sesudah jeda.
        "var btns=document.querySelectorAll('button,[role=\"button\"]');var clicked=false;" +
        "for(var k=0;k<btns.length;k++){var lab=((btns[k].getAttribute('aria-label')||'')+' '+" +
        "(btns[k].getAttribute('title')||'')+' '+(btns[k].textContent||'')).toLowerCase();" +
        "if(lab.indexOf('attach')>=0||lab.indexOf('upload')>=0||lab.indexOf('lampirkan')>=0||" +
        "lab.indexOf('unggah')>=0||lab.indexOf('tambah berkas')>=0||lab.indexOf('add file')>=0)" +
        "{if(BC.vis(btns[k])){btns[k].click();clicked=true;break;}}}" +
        "if(clicked){setTimeout(function(){var r2=tryInput();o.ok=r2==='ok';o.reason=r2;BC.report(o);},1200);return;}" +
        "o.reason='noinput';return BC.report(o);}" +
        "o.reason=r;return BC.report(o);" +
        "}catch(e){o.reason='error';o.err=''+e;return BC.report(o);}})()";
    }

    public static final String IP_PROBE = ipProbe("");
    public static String ipProbe(String token) {
        return "(function(){var tok=" + quote(token == null ? "" : token) + ";" +
        "fetch('https://api.ipify.org?format=json').then(function(r){return r.json();})" +
        ".then(function(j){RemuseJob.onEvent(JSON.stringify({step:'ip',job:tok,gen:tok,ip:j.ip||''}));})" +
        ".catch(function(e){RemuseJob.onEvent(JSON.stringify({step:'ip',job:tok,gen:tok,ip:'',err:''+e}));});})()";
    }

    public static String quote(String s) {
        if (s == null) return "''";
        StringBuilder sb = new StringBuilder("'");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '\\': sb.append("\\\\"); break;
                case '\'': sb.append("\\'"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '<': sb.append("\\u003c"); break;
                default:
                    if (ch < 0x20) sb.append(String.format("\\u%04x", (int) ch));
                    else sb.append(ch);
            }
        }
        return sb.append("'").toString();
    }
}
