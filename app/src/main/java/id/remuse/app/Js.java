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
     * Satu langkah probe usage (v1.12.0, pelajaran clean-room bedah
     * Musenatix v1.1.2): panel/dialog diprioritaskan, kandidat dinilai
     * skor sinyal, innerText kosong/<50 jatuh ke textContent, token
     * ekstra dicari dengan scroll panel+halaman ke bawah lalu baca
     * ulang tick berikutnya, navigasi dwibahasa Settings/Pengaturan -
     * General/Umum - Usage/Penggunaan dengan cooldown anti-klik-dobel
     * (state di window), dialog pengganggu ditutup.
     */
    public static String usageStep(int tick) { return usageStep(tick, ""); }
    public static String usageStep(int tick, String token) {
        return bcPrelude(token) +
        "(function(){var o={step:'usage',tick:" + tick + ",text:'',clicked:'',score:0,extra:false,scrolled:false,panel:false,src:'inner',url:location.href};try{" +
        "function txt(el){if(!el)return '';var t=el.innerText||'';if(t.trim().length<50){var c=el.textContent||'';if(c.trim().length>t.trim().length){o.src='text';return c;}}return t;}" +
        "function score(t){var low=t.toLowerCase();var sc=0;" +
        "if(/usage|penggunaan|pemakaian|sisa token|batas mingguan|weekly limit/.test(low))sc++;" +
        "if(/plan|paket|premium/.test(low))sc++;" +
        "if(/[0-9]+(?:[.,][0-9]+)?\\s*%/.test(low))sc++;" +
        "if(/reset|mingguan|weekly/.test(low))sc++;" +
        "if(/additional token|extra token|bonus token|token tambahan|token ekstra|saldo|kredit token|kuota tambahan/.test(low))sc++;" +
        "if(/tokens left|token tersisa|tersisa|remaining/.test(low))sc++;" +
        "if(/never expires|tidak kedaluwarsa|berlaku selamanya|expires|kedaluwarsa/.test(low))sc++;" +
        "if(low.indexOf('token')>=0)sc++;return sc;}" +
        "function hasExtra(t){return /additional token|extra token|bonus token|token tambahan|token ekstra|token bonus|token kredit|token cadangan|saldo token|saldo kredit|kuota tambahan|kredit token/i.test(t);}" +
        // Kandidat: panel/dialog dulu, lalu jendela sekitar kepala usage di halaman.
        "var cands=[];var panels=document.querySelectorAll('[role=\"dialog\"],[role=\"menu\"],[role=\"alertdialog\"],[aria-modal=\"true\"],dialog');" +
        "for(var i=0;i<panels.length;i++){var pt=txt(panels[i]);if(pt.trim().length>20)cands.push({t:pt,panel:true,el:panels[i]});}" +
        "var bodyT=txt(document.body);var blow=bodyT.toLowerCase();" +
        "var heads=['usage','penggunaan','pemakaian','weekly limit','batas mingguan','additional token','token tambahan'];" +
        "for(var h=0;h<heads.length;h++){var idx=blow.indexOf(heads[h]);if(idx>=0){cands.push({t:bodyT.substring(Math.max(0,idx-300),idx+3700),panel:false,el:null});break;}}" +
        "if(bodyT.trim())cands.push({t:bodyT.substring(0,12000),panel:false,el:null});" +
        "var best=null;for(var c=0;c<cands.length;c++){var sc=score(cands[c].t)+(cands[c].panel?2:0);" +
        "if(!best||sc>best.sc)best={t:cands[c].t,sc:sc,panel:cands[c].panel,el:cands[c].el};}" +
        "if(best){o.text=best.t.substring(0,12000);o.score=best.sc;o.panel=best.panel;o.extra=hasExtra(best.t);}" +
        "var now=Date.now();window.__mkUsage=window.__mkUsage||{last:0,scrolled:false};" +
        // Ekstra belum terlihat: scroll panel+halaman ke bawah sekali, baca ulang tick berikut.
        "if(o.score>=3&&!o.extra&&!window.__mkUsage.scrolled){" +
        "window.__mkUsage.scrolled=true;o.scrolled=true;" +
        "try{if(best&&best.el)best.el.scrollTop=best.el.scrollHeight;}catch(e){}" +
        "try{window.scrollTo(0,document.documentElement.scrollHeight);}catch(e){}" +
        "var scs=document.querySelectorAll('div,section,main');for(var q=0;q<scs.length;q++){" +
        "if(scs[q].scrollHeight>scs[q].clientHeight+200&&scs[q].clientHeight>200)scs[q].scrollTop=scs[q].scrollHeight;}}" +
        "else if(o.score<3&&now-window.__mkUsage.last>1800){" +
        // Tutup dialog pengganggu (tanpa sinyal usage) sebelum navigasi.
        "var closed=false;for(var d=0;d<panels.length;d++){if(score(txt(panels[d]))<2){" +
        "var cb=panels[d].querySelector('button[aria-label*=\"lose\" i],button[aria-label*=\"utup\" i]');" +
        "if(cb){cb.click();closed=true;o.clicked='close-dialog';break;}}}" +
        "if(!closed){" +
        "function clickBy(words){var els=document.querySelectorAll('button,a,[role=\"button\"],[role=\"menuitem\"],[role=\"tab\"]');" +
        "var pick=null,pickWord='',pickLen=1e9;" +
        "for(var i=0;i<els.length;i++){var lab=BC.norm(((els[i].getAttribute&&els[i].getAttribute('aria-label'))||'')+' '+((els[i].textContent||'').trim())).toLowerCase();" +
        "if(!lab||lab.length>60)continue;" +
        "for(var w=0;w<words.length;w++){var exact=lab===words[w]||lab.indexOf(words[w]+' ')===0||lab.indexOf(words[w]+':')===0;" +
        "if(exact&&lab.length<pickLen){var r=els[i].getBoundingClientRect();" +
        "if(r.width>0&&r.height>0&&BC.vis(els[i])){pick=els[i];pickWord=words[w];pickLen=lab.length;}}}}" +
        "if(pick){try{pick.dispatchEvent(new PointerEvent('pointerdown',{bubbles:true}));}catch(e){}" +
        "try{pick.dispatchEvent(new MouseEvent('mousedown',{bubbles:true}));}catch(e){}" +
        "pick.click();return pickWord;}return '';}" +
        "o.clicked=clickBy(['usage','penggunaan','pemakaian'])||clickBy(['general','umum'])" +
        "||clickBy(['settings','pengaturan'])||clickBy(['menu','profile','profil','account','akun']);}" +
        "if(o.clicked)window.__mkUsage.last=now;}" +
        "}catch(e){o.err=''+e;}return BC.report(o);})()";
    }

    /**
     * Pembaca kuota jalur DATA (v1.1.3, pola dipelajari dari catatan
     * studi repo multi-akun; kode ditulis sendiri): JS di dalam
     * WebView slot POST Server Action Next.js fetchSubscriptionAction
     * ke muse.ai dengan credentials include (cookie slot ikut,
     * tanpa ekstrak cookie), parse respons RSC subscription.usage
     * {percentUsed,resetsAt} + topupBalance/topupTotal. Action id
     * dari cache Store bila ada; bila gagal/tidak ada, dicari
     * otomatis dari bundle /_next/static/*.js (script halaman +
     * HTML beranda, maks 24 berkas, 4 sejajar; kandidat kuat
     * createServerReference didahulukan, maks 4 dicoba berurutan).
     * Hasil async disimpan di window.__remuseUsageData (dipoll
     * usageDataPoll lewat ValueCallback) dan dilaporkan lewat
     * bridge bila terlihat. Gagal -> pemanggil jatuh ke usageStep.
     */
    public static String usageData(String token, String cachedActionId) {
        return bcPrelude(token) +
        "(function(){" +
        "var CACHED=" + quote(cachedActionId == null ? "" : cachedActionId) + ";" +
        "var o={step:'usage-data',ok:false,reason:'',actionId:''};" +
        "function done(r){try{window.__remuseUsageData={token:BC_TOKEN,result:r};}catch(e){}" +
        "try{BC.report(r);}catch(e){}}" +
        "function fail(reason){o.ok=false;o.reason=reason;done(o);}" +
        "function validId(id){return typeof id==='string'&&/^[a-f0-9]{32,64}$/i.test(id);}" +
        "function withTimeout(p,ms){var t=null;var q=new Promise(function(_,rej){" +
        "t=setTimeout(function(){rej(new Error('timeout'));},ms);});" +
        "return Promise.race([p,q]).then(function(v){clearTimeout(t);return v;}," +
        "function(e){clearTimeout(t);throw e;});}" +
        "function fetchText(url,opts,ms){" +
        "var ctl=null;try{ctl=new AbortController();}catch(e){}" +
        "var oo={};for(var k in opts)oo[k]=opts[k];" +
        "oo.credentials='include';if(ctl)oo.signal=ctl.signal;" +
        "var timer=ctl?setTimeout(function(){try{ctl.abort();}catch(e){}},ms):null;" +
        "return withTimeout(fetch(url,oo),ms+1000).then(function(r){" +
        "return r.text().then(function(t){if(timer)clearTimeout(timer);" +
        "return {status:r.status,text:t};});}).catch(function(e){" +
        "if(timer)clearTimeout(timer);throw e;});}" +
        "function findSub(v,depth,found){" +
        "if(!v||typeof v!=='object'||depth>12)return;" +
        "if(found.done&&found.balance!==undefined&&found.total!==undefined)return;" +
        "if(Array.isArray(v)){for(var i=0;i<v.length;i++)findSub(v[i],depth+1,found);return;}" +
        "if(typeof v.topupBalance==='number'&&found.balance===undefined)found.balance=v.topupBalance;" +
        "if(typeof v.topupTotal==='number'&&found.total===undefined)found.total=v.topupTotal;" +
        "var u=v.usage;" +
        "if(!found.done&&u&&typeof u==='object'&&(typeof u.percentUsed==='number'" +
        "||typeof u.resetsAt==='string'||typeof u.resetsAt==='number')){" +
        "found.weekly=(typeof u.percentUsed==='number')?u.percentUsed:-1;" +
        "found.resetsAt=(u.resetsAt===undefined||u.resetsAt===null)?'':String(u.resetsAt);" +
        "if(typeof v.topupBalance==='number')found.balance=v.topupBalance;" +
        "if(typeof v.topupTotal==='number')found.total=v.topupTotal;" +
        "if(typeof u.topupBalance==='number')found.balance=u.topupBalance;" +
        "if(typeof u.topupTotal==='number')found.total=u.topupTotal;" +
        "var lab=v.planName||v.plan||v.tier||v.label||u.planName||u.plan||'';" +
        "if(typeof lab==='string'&&lab.length<=40)found.plan=lab;" +
        "found.done=true;}" +
        "for(var key in v)findSub(v[key],depth+1,found);}" +
        "function parseRsc(text){" +
        "var found={done:false,weekly:-1,resetsAt:'',plan:''};" +
        "var lines=String(text||'').split('\\n');" +
        "for(var i=0;i<lines.length&&i<300;i++){" +
        "if(found.done&&found.balance!==undefined&&found.total!==undefined)break;" +
        "var line=lines[i];var a=line.indexOf('{');var b=line.indexOf('[');" +
        "var start=(a<0)?b:((b<0)?a:Math.min(a,b));if(start<0)continue;" +
        "try{findSub(JSON.parse(line.substring(start)),0,found);}catch(e){}}" +
        "if(!found.done){" +
        "try{findSub(JSON.parse(String(text||'')),0,found);}catch(e){}}" +
        "return found;}" +
        "function postAction(id){" +
        "return fetchText(location.origin+'/',{method:'POST'," +
        "headers:{'Next-Action':id,'Accept':'text/x-component'," +
        "'Content-Type':'text/plain;charset=UTF-8'}," +
        "body:JSON.stringify([{includeAgreement:!!window.__remuseAgree}])},9000).then(function(r){" +
        "o.httpStatus=r.status;" +
        "if(r.status<200||r.status>=300)throw new Error('http-'+r.status);" +
        "var f=parseRsc(r.text);" +
        "if(!f.done&&!window.__remuseAgree){window.__remuseAgree=true;return postAction(id);}" +
        "if(!f.done)throw new Error('no-subscription');" +
        "o.ok=true;o.reason='';o.actionId=id;o.weeklyUsedPct=f.weekly;" +
        "o.resetsAt=f.resetsAt;o.plan=f.plan||'';" +
        "if(f.balance!==undefined)o.topupBalance=f.balance;" +
        "if(f.total!==undefined)o.topupTotal=f.total;" +
        "return o;});}" +
        "function idNearName(js){" +
        "var exact=js.match(/createServerReference\\s*\\)\\s*\\(\\s*[\"']([a-f0-9]{32,64})[\"'][^)]{0,200}[\"']fetchSubscriptionAction[\"']/i);" +
        "if(exact&&validId(exact[1]))return {id:exact[1],strong:true};" +
        "var name='fetchSubscriptionAction';var idx=js.indexOf(name);" +
        "while(idx>=0){" +
        "var from=Math.max(0,idx-700);" +
        "var win=js.substring(from,Math.min(js.length,idx+700));" +
        "var m=win.match(/createServerReference\\s*\\)?\\s*\\(\\s*[\"']([a-f0-9]{32,64})[\"']/i);" +
        "if(m&&validId(m[1]))return {id:m[1],strong:true};" +
        "var all=win.match(/[\"']([a-f0-9]{32,64})[\"']/gi);" +
        "if(all){for(var i=0;i<all.length;i++){" +
        "var cand=all[i].replace(/[\"']/g,'');" +
        "if(validId(cand))return {id:cand,strong:false};}}" +
        "idx=js.indexOf(name,idx+name.length);}" +
        "return null;}" +
        "function bundleUrls(){" +
        "var seen={};var urls=[];" +
        "function add(u){if(!u)return;try{u=new URL(u,location.origin).href;}catch(e){return;}" +
        "if(u.indexOf('/_next/static/')<0||u.indexOf('.js')<0)return;" +
        "if(!seen[u]){seen[u]=1;urls.push(u);}}" +
        "try{var scripts=document.querySelectorAll('script[src],link[href]');" +
        "for(var i=0;i<scripts.length;i++)add(scripts[i].src||scripts[i].href);}catch(e){}" +
        "return fetchText(location.origin+'/',{method:'GET'," +
        "headers:{'Accept':'text/html'}},7000).then(function(r){" +
        "var html=String(r.text||'').replace(/\\\\u002f/gi,'/').replace(/\\\\\\//g,'/');" +
        "var m=html.match(/\\/_next\\/static\\/[^\\s\"'<>\\\\]+\\.js/g);" +
        "if(m)for(var j=0;j<m.length;j++)add(m[j]);" +
        "return urls.slice(0,24);}).catch(function(){return urls.slice(0,24);});}" +
        "function discover(){" +
        "return bundleUrls().then(function(urls){" +
        "var pos=0;var strong=[];var weak=[];" +
        "function addCand(c){if(!c||c.id===CACHED)return;" +
        "var list=c.strong?strong:weak;" +
        "if(list.indexOf(c.id)<0&&strong.indexOf(c.id)<0&&weak.indexOf(c.id)<0)list.push(c.id);}" +
        "function batch(){" +
        "if(pos>=urls.length||strong.length)return Promise.resolve(" +
        "strong.concat(weak).slice(0,4));" +
        "var part=urls.slice(pos,pos+4);pos+=4;" +
        "return Promise.all(part.map(function(u){" +
        "return fetchText(u,{method:'GET'},7000).then(function(r){" +
        "return (r.status>=200&&r.status<300)?idNearName(r.text):null;})" +
        ".catch(function(){return null;});})).then(function(cands){" +
        "for(var i=0;i<cands.length;i++)addCand(cands[i]);" +
        "return batch();});}" +
        "return batch();});}" +
        "function tryCandidates(ids){" +
        "if(!ids.length)return Promise.reject(new Error('no-action-id'));" +
        "return postAction(ids[0]).catch(function(e){" +
        "if(ids.length<2)throw e;return tryCandidates(ids.slice(1));});}" +
        "try{" +
        "if(!/(^|\\.)muse\\.ai$/i.test(location.hostname||'')){fail('bukan-muse');return '';}" +
        "var FALLBACK=['406cd44441421b58cea8309747129141947de9f499'," +
        "'40e0249eeae158685b6a8d0c3b203f53dd4f2c7d63'];" +
        "var firstIds=(validId(CACHED)?[CACHED]:[]).concat(FALLBACK);" +
        "tryCandidates(firstIds).then(function(r){done(r);}).catch(function(e1){" +
        "discover().then(function(ids){" +
        "if(!ids.length){fail(String(e1&&e1.message||e1||'no-action-id'));return;}" +
        "return tryCandidates(ids).then(function(r){done(r);});" +
        "}).catch(function(e2){fail(String(e2&&e2.message||e2||'gagal'));});});" +
        "}catch(e){fail('error');}" +
        "return '';})()";
    }

    /** Poll hasil usageData async; "" bila belum selesai. */
    public static String usageDataPoll(String token) {
        return bcPrelude(token) +
        "(function(){var r=window.__remuseUsageData;" +
        "if(r&&r.token===BC_TOKEN)return BC.report(r.result);return '';})()";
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
