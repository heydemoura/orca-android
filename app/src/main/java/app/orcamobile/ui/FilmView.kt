package app.orcamobile.ui

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import app.orcamobile.net.text
import app.orcamobile.net.CameraTurn
import app.orcamobile.net.Film
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** How a [FilmView] gets on. [Playing.wide]: the picture's width against its height, as it is shown. */
internal sealed interface FilmNews {
    data class Playing(val wide: Float) : FilmNews
    /** It played and stopped; the view keeps trying. */
    data object Lost : FilmNews
    data object Failed : FilmNews
}

/**
 * Plays a camera's video in a browser view of its own: Android has a WebRTC engine nowhere else. The page in it is the
 * app's, and speaks to the camera only: no server elsewhere is asked for the way to it, so it works on the printer's
 * network and not beyond. The view opens nothing else and keeps nothing. For WebRTC the talk with the camera's server goes
 * through [Talk], not the page: browser engines have begun to refuse pages the addresses of a home network.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun FilmView(film: Film, turn: CameraTurn, modifier: Modifier, onNews: (FilmNews) -> Unit) {
    val tell by rememberUpdatedState(onNews)
    key(film, turn) {
        AndroidView(
            factory = { context ->
                object : WebView(context) {
                    // only to look at: a finger on it scrolls the printer's page
                    override fun dispatchTouchEvent(e: MotionEvent) = false
                }.apply {
                    // without a size of its own a web view lays its page out as tall as it likes, not as tall as it is
                    layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    setBackgroundColor(Color.TRANSPARENT)
                    isVerticalScrollBarEnabled = false; isHorizontalScrollBarEnabled = false
                    settings.javaScriptEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.allowFileAccess = false; settings.allowContentAccess = false
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    val origin = Regex("^https?://[^/?#]+").find(film.url.replaceFirst(Regex("^ws"), "http"))?.value ?: film.url
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = request.isForMainFrame
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                            val said = m.message()
                            if (!said.startsWith("film:playing")) Log.i("Film", said)
                            when {
                                said.startsWith("film:playing ") -> tell(FilmNews.Playing(said.substringAfter(' ').toFloatOrNull()?.coerceIn(0.3f, 4f) ?: (16f / 9)))
                                said == "film:lost" -> tell(FilmNews.Lost)
                                said == "film:failed" -> tell(FilmNews.Failed)
                            }
                            return true
                        }
                    }
                    val set = JSONObject().put("kind", film.kind.name).put("url", film.url).put("fx", turn.mirrored).put("fy", turn.upsideDown).put("rot", ((turn.degrees % 360) + 360) % 360)
                    // "</script>" in an address must not end the script
                    // never for a page that isn't the app's own
                    if (film.kind == Film.Kind.Streamer || film.kind == Film.Kind.Whep) addJavascriptInterface(Talk(this, film.url), "talk")
                    if (film.kind == Film.Kind.Janus && film.url.startsWith("http")) addJavascriptInterface(Talk(this, film.url.substringBeforeLast('/')), "talk")
                    loadDataWithBaseURL("$origin/", PAGE.replace("@SET@", set.toString().replace("<", "\\u003c")), "text/html", "utf-8", null)
                }
            },
            modifier = modifier,
            onRelease = { v ->
                // let the page say goodbye to the camera, which else keeps sending for a while
                v.evaluateJavascript("bye()", null)
                Handler(Looper.getMainLooper()).postDelayed({ v.destroy() }, 300)
            },
        )
    }
}

/** Asks the one address of a camera's server for the page in [view], and tells it to end the session it gave. */
private class Talk(private val view: WebView, private val url: String) {
    @JavascriptInterface
    fun post(number: Int, body: String, type: String) = ask(number, "", body, type)

    /** For Janus, which gives each session and what is in it a number, and an address below its own. */
    @JavascriptInterface
    fun janus(number: Int, path: String, body: String) { if (BELOW.matches(path)) ask(number, path, body, "application/json") }

    /** Without a [body] it is asked for news, which may take half a minute to come. */
    private fun ask(number: Int, path: String, body: String, type: String) = thread {
        val (status, said, at) = try {
            val c = open(url + path, if (body.isEmpty()) "GET" else "POST")
            if (body.isEmpty()) c.readTimeout = 45_000 else {
                c.setRequestProperty("Content-Type", type)
                c.doOutput = true
                c.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = c.responseCode
            Triple(code, (if (code < 400) c.inputStream else c.errorStream)?.text(1L shl 20).orEmpty(), c.getHeaderField("Location").orEmpty())
        } catch (e: IOException) { Triple(0, e.message.orEmpty(), "") }
        view.post { view.evaluateJavascript("said($number,$status,${JSONObject.quote(said)},${JSONObject.quote(at)})", null) }
    }

    /** [at]: where the server put the session, as it said it. */
    @JavascriptInterface
    fun end(at: String) = thread {
        runCatching {
            val whole = URL(URL(url), at)
            if (whole.host == URL(url).host) open(whole.toString(), "DELETE").run { responseCode; disconnect() }
        }
    }

    private fun open(address: String, method: String) = (URL(address).openConnection() as HttpURLConnection).apply { requestMethod = method; connectTimeout = 4000; readTimeout = 8000 }
    private fun thread(run: () -> Unit) { kotlin.concurrent.thread(isDaemon = true, name = "camera", block = run) }

    private companion object { val BELOW = Regex("(/\\d+){0,2}") }
}

private const val PAGE = """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1"><style>
html,body{margin:0;height:100%;overflow:hidden;background:transparent}
#v{visibility:hidden}
#v,#p{position:absolute;border:0;object-fit:contain}
</style></head><body><script>
const S=@SET@; const side=S.rot%180!==0; let pc=null, session=null, line=null, played=false, over=false, tries=0, timer=0;
const say=m=>console.log('film:'+m), wait=ms=>new Promise(r=>setTimeout(r,ms));
const box=document.createElement(S.kind==='Page'?'iframe':'video'); box.id=S.kind==='Page'?'p':'v'; document.body.appendChild(box);
function fit(){const w=innerWidth,h=innerHeight; box.style.left=w/2+'px'; box.style.top=h/2+'px'; box.style.width=(side?h:w)+'px'; box.style.height=(side?w:h)+'px';
  box.style.transform='translate(-50%,-50%) scaleX('+(S.fx?-1:1)+') scaleY('+(S.fy?-1:1)+') rotate('+S.rot+'deg)'}
addEventListener('resize',fit); fit();
function shown(){const a=box.videoWidth/box.videoHeight; if(a>0){played=true; box.style.visibility='visible'; tries=0; clearTimeout(timer); say('playing '+(side?1/a:a))}}
function shut(){if(pc){pc.onconnectionstatechange=null; pc.close(); pc=null} if(session){talk.end(session); session=null} if(line){line.end(); line=null}}
function bye(){over=true; clearTimeout(timer); shut(); box.removeAttribute('src'); box.srcObject=null}
async function again(why){ if(over)return; clearTimeout(timer); shut(); tries++; console.log('camera: '+why);
  if(played)say('lost'); else if(tries>=2){over=true; say('failed'); return}
  await wait(played?3000:800); if(!over)start()}
function peer(){const c=new RTCPeerConnection(); pc=c; c.ontrack=e=>{if(e.track.kind==='video')box.srcObject=e.streams[0]||new MediaStream([e.track])};
  c.onconnectionstatechange=()=>{if(c===pc&&(c.connectionState==='failed'||c.connectionState==='disconnected'))again(c.connectionState)};
  // camera-streamer asks now and then whether anyone is still looking
  c.ondatachannel=e=>{if(e.channel.label==='keepalive')e.channel.onmessage=m=>{if(m.data==='ping')e.channel.send('pong')}};
  return c}
// every way to this phone goes along with the answer, so none has to be sent after it
const gathered=c=>c.iceGatheringState==='complete'?0:Promise.race([wait(2000),new Promise(r=>c.addEventListener('icegatheringstatechange',()=>{if(c.iceGatheringState==='complete')r()}))]);
const asked={}; let number=0;
function said(n,status,text,at){const f=asked[n]; delete asked[n]; if(f)status>=200&&status<300?f[0]({text,at}):f[1](Error('answer '+status+' '+text.slice(0,120)))}
const post=(body,type)=>new Promise((ok,no)=>{asked[++number]=[ok,no]; talk.post(number,body,type)});
// Janus over its web address (one request a message, and one always waiting for news) or its socket
async function janus(root,news){
  const me={sid:0,hid:0,done:false}, open={}, tx=()=>Math.random().toString(36).slice(2,14); line=me;
  const web=root.startsWith('http'), req=(path,o)=>new Promise((ok,no)=>{asked[++number]=[ok,no]; talk.janus(number,path,o?JSON.stringify(o):'')}).then(r=>JSON.parse(r.text));
  const reply=m=>{if(m.janus==='error')throw Error('janus '+(m.error||{}).reason); return m};
  let ws=null, beat=0;
  me.say=async(o,to)=>{o.transaction=tx();
    if(web)return reply(await req(to===2?'/'+me.sid+'/'+me.hid:to===1?'/'+me.sid:'',o));
    if(to)o.session_id=me.sid; if(to===2)o.handle_id=me.hid;
    return reply(await new Promise((ok,no)=>{open[o.transaction]=ok; me.fail=no; ws.send(JSON.stringify(o))}))};
  me.end=()=>{me.done=true; clearInterval(beat); if(me.sid)try{me.say({janus:'destroy'},1).catch(()=>0)}catch(e){} if(ws){ws.onclose=null; setTimeout(()=>ws.close(),100)}};
  const heard=m=>{if(!me.done)news(m)};
  if(!web){ws=new WebSocket(root,'janus-protocol'); await new Promise((ok,no)=>{ws.onopen=ok; ws.onerror=()=>no(Error('no socket'))});
    ws.onmessage=e=>{const m=JSON.parse(e.data), f=open[m.transaction]; if(f&&m.janus!=='event'){delete open[m.transaction]; f(m)}else heard(m)};
    ws.onclose=()=>{if(me.fail)me.fail(Error('socket closed')); if(!me.done&&line===me)again('socket closed')}}
  me.sid=(await me.say({janus:'create'},0)).data.id;
  if(web)(async()=>{while(!me.done){try{heard(await req('/'+me.sid))}catch(e){if(!me.done&&line===me)again(''+e); return}}})();
  else beat=setInterval(()=>me.say({janus:'keepalive'},1).catch(()=>0),25000);
  me.hid=(await me.say({janus:'attach',plugin:'janus.plugin.streaming'},1)).data.id;
  return me}
async function start(){
  timer=setTimeout(()=>again('no picture in time'),9000);
  try{
    if(S.kind==='Streamer'){
      const o=JSON.parse((await post(JSON.stringify({type:'request',keepAlive:true}),'application/json')).text); if(over)return;
      const c=peer(); c.addTransceiver('video',{direction:'recvonly'});
      await c.setRemoteDescription({type:o.type,sdp:o.sdp}); await c.setLocalDescription(await c.createAnswer()); await gathered(c);
      if(c===pc)await post(JSON.stringify({type:'answer',id:o.id,sdp:c.localDescription.sdp}),'application/json');
    }else if(S.kind==='Whep'){
      const c=peer(); c.addTransceiver('video',{direction:'recvonly'});
      await c.setLocalDescription(await c.createOffer()); await gathered(c); if(c!==pc)return;
      const r=await post(c.localDescription.sdp,'application/sdp');
      if(r.at)session=r.at;
      if(over){shut();return}
      await c.setRemoteDescription({type:'answer',sdp:r.text});
    }else if(S.kind==='Janus'){
      const at=S.url.lastIndexOf('/');
      const me=await janus(S.url.slice(0,at),async m=>{try{
        const bad=m.plugindata&&m.plugindata.data&&m.plugindata.data.error;
        if(bad||m.janus==='hangup'||m.janus==='timeout'||m.janus==='error')return again('janus '+(bad||m.reason||m.janus));
        if(!m.jsep)return;
        if(pc){pc.onconnectionstatechange=null; pc.close()}
        const c=peer(); await c.setRemoteDescription(m.jsep); await c.setLocalDescription(await c.createAnswer()); await gathered(c);
        if(c===pc&&line===me)await me.say({janus:'message',body:{request:'start'},jsep:{type:'answer',sdp:c.localDescription.sdp}},2)
      }catch(e){if(line===me)again(''+e)}});
      if(over||line!==me){me.end();return}
      await me.say({janus:'message',body:{request:'watch',id:+S.url.slice(at+1)}},2);
    }else if(S.kind==='Video'){box.src=S.url}
  }catch(e){again(''+e)}
}
if(S.kind==='Page'){box.onload=()=>say('playing '+(side?9/16:16/9)); box.src=S.url}
else{box.muted=true; box.autoplay=true; box.playsInline=true; box.onplaying=shown; box.onresize=()=>{if(played)shown()}; box.onerror=()=>{if(S.kind==='Video')again('video error')}; box.onended=()=>again('ended'); start()}
</script></body></html>"""
