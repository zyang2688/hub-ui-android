package core

import (
	"crypto/sha1"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	"tailscale.com/net/netns"
	"tailscale.com/tsnet"
	"tailscale.com/tstest/integration"
	"tailscale.com/tstest/integration/testcontrol"
	"tailscale.com/types/logger"
)

// TestE2EServer 给模拟器用的假环境：假控制服务器 + 一台 tailnet 机器，上面有假 Hub 和测试网页。
// HUB_E2E=<这台电脑的局域网 IP> go test -run TestE2EServer -timeout 0
// 信息写进 $HUB_E2E_DIR/info.json，收到的东西记在 $HUB_E2E_DIR/log；删掉 info.json 就停。
func TestE2EServer(t *testing.T) {
	ip, dir := os.Getenv("HUB_E2E"), os.Getenv("HUB_E2E_DIR")
	if ip == "" {
		t.Skip("只在测安卓时用")
	}
	netns.SetEnabled(false)
	logFile, err := os.Create(dir + "/log")
	if err != nil {
		t.Fatal(err)
	}
	note := func(format string, args ...any) { fmt.Fprintf(logFile, format+"\n", args...) }
	control := &testcontrol.Server{DERPMap: integration.RunDERPAndSTUN(t, logger.Discard, ip), MagicDNSDomain: "tail-scale.ts.net", Logf: logger.Discard, RequireAuthKey: "good-key"}
	ln, err := net.Listen("tcp", ip+":0")
	if err != nil {
		t.Fatal(err)
	}
	control.HTTPTestServer = httptest.NewUnstartedServer(control)
	control.HTTPTestServer.Listener.Close()
	control.HTTPTestServer.Listener = ln
	control.HTTPTestServer.Start()
	defer control.HTTPTestServer.Close()

	peer := &tsnet.Server{Dir: t.TempDir(), ControlURL: control.HTTPTestServer.URL, Hostname: "nas", AuthKey: "good-key"}
	defer peer.Close()
	st, err := peer.Up(t.Context())
	if err != nil {
		t.Fatal(err)
	}
	peerIP := st.TailscaleIPs[0].String()

	mux := http.NewServeMux()
	page := func(title, body string) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			note("page")
			w.Header().Set("Content-Type", "text/html; charset=utf-8")
			fmt.Fprintf(w, `<!doctype html><meta name=viewport content="width=device-width"><title>%s</title><body style="font:17px sans-serif;padding:14px">%s`, title, body)
		}
	}
	mux.HandleFunc("/", page("测试网页", `<h3>测试网页</h3>
<p id=ws>WebSocket：…</p><p id=fetch>POST：…</p><p id=loop>本机：…</p><p id=bridge>接口：…</p><p id=up>上传：…</p>
<p><input type=file id=f multiple style="height:44px"></p>
<p><a href="/second" style="display:inline-block;padding:12px;background:#ddd">下一页</a> <a href="/second" target=_blank style="display:inline-block;padding:12px;background:#ddd">新标签</a></p>
<p><a href="/file" style="display:inline-block;padding:12px;background:#ddd">下载</a> <button id=blob style="padding:12px">blob 下载</button> <button id=open style="padding:12px">window.open</button></p>
<p><input id=text placeholder=输入框 style="height:44px;width:90%"></p>
<script>
var $=function(i){return document.getElementById(i)};document.cookie='who=phone';
var s=new WebSocket('ws://'+location.host+'/ws');s.onmessage=function(e){$('ws').textContent='WebSocket：'+e.data};s.onerror=function(){$('ws').textContent='WebSocket：失败'};
fetch('/echo',{method:'POST',body:'hello'}).then(function(r){return r.text()}).then(function(x){$('fetch').textContent='POST：'+x});
fetch('http://127.0.0.1:18099/',{mode:'no-cors'}).then(function(){return '请求发出去了'},function(e){return '被拦 '+e.message}).then(function(x){$('loop').textContent='本机：'+x});
$('bridge').textContent='接口：'+(typeof Native);
$('f').onchange=function(){var d=new FormData();[].forEach.call(this.files,function(x){d.append('f',x)});fetch('/upload',{method:'POST',body:d}).then(function(r){return r.text()}).then(function(x){$('up').textContent='上传：'+x})};
$('blob').onclick=function(){var a=document.createElement('a');a.href=URL.createObjectURL(new Blob(['blob 内容'],{type:'text/plain'}));a.download='报告.txt';a.click();URL.revokeObjectURL(a.href)};
$('open').onclick=function(){var w=window.open('','_blank');w.opener=null;setTimeout(function(){w.location.replace('/second?open')},300)};
</script>`))
	mux.HandleFunc("/second", page("第二页", `<h3>第二页</h3><p id=q></p><script>q.textContent=location.href+' 历史 '+history.length</script>`))
	mux.HandleFunc("/echo", func(w http.ResponseWriter, r *http.Request) {
		data, _ := io.ReadAll(r.Body)
		fmt.Fprintf(w, "%s %s", r.Method, data)
	})
	mux.HandleFunc("/upload", func(w http.ResponseWriter, r *http.Request) {
		r.ParseMultipartForm(32 << 20)
		for _, file := range r.MultipartForm.File["f"] {
			fmt.Fprintf(w, "%s %d 字节；", file.Filename, file.Size)
			note("upload %s %d", file.Filename, file.Size)
		}
	})
	mux.HandleFunc("/file", func(w http.ResponseWriter, r *http.Request) {
		note("download cookie=%s", r.Header.Get("Cookie"))
		w.Header().Set("Content-Type", "application/pdf")
		w.Header().Set("Content-Disposition", `attachment; filename="report.pdf"`)
		io.WriteString(w, strings.Repeat("x", 300000))
	})
	// 网站自己的基本认证：App 应该问用户，绝不能把代理密码给它
	mux.HandleFunc("/private", func(w http.ResponseWriter, r *http.Request) {
		user, password, ok := r.BasicAuth()
		note("private auth=%v user=%s hexpass=%v", ok, user, len(password) == 48)
		if user != "me" {
			w.Header().Set("WWW-Authenticate", `Basic realm="hub"`)
			w.WriteHeader(401)
			return
		}
		fmt.Fprint(w, "进来了")
	})
	mux.HandleFunc("/ws", func(w http.ResponseWriter, r *http.Request) {
		sum := sha1.Sum([]byte(r.Header.Get("Sec-WebSocket-Key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))
		conn, buf, err := http.NewResponseController(w).Hijack()
		if err != nil {
			return
		}
		defer conn.Close()
		fmt.Fprintf(buf, "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: %s\r\n\r\n", base64.StdEncoding.EncodeToString(sum[:]))
		text := "通了"
		buf.Write(append([]byte{0x81, byte(len(text))}, text...))
		buf.Flush()
		io.Copy(io.Discard, conn)
	})
	for _, r := range []struct {
		port string
		tls  bool
	}{{":80", false}, {":5667", true}} {
		ln, err := peer.Listen("tcp", r.port)
		if err != nil {
			t.Fatal(err)
		}
		server := httptest.NewUnstartedServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if r.Header.Get("Proxy-Authorization") != "" {
				note("LEAK proxy-authorization")
			}
			mux.ServeHTTP(w, r)
		}))
		server.Listener.Close()
		server.Listener = ln
		if r.tls {
			server.StartTLS()
		} else {
			server.Start()
		}
	}

	state, err := os.ReadFile(os.Getenv("HUB_E2E_STATE"))
	if err != nil {
		t.Fatal(err)
	}
	hub := http.NewServeMux()
	hub.HandleFunc("/api/state", func(w http.ResponseWriter, r *http.Request) {
		if _, err := os.Stat(dir + "/nohub"); err == nil {
			panic(http.ErrAbortHandler) // 假装 Hub 挂了
		}
		w.Header().Set("Content-Type", "application/json")
		w.Write([]byte(strings.ReplaceAll(string(state), "100.101.102.5", peerIP)))
	})
	hub.HandleFunc("/api/scan", func(w http.ResponseWriter, r *http.Request) {
		data, _ := io.ReadAll(r.Body)
		note("scan %s x-hub=%s %s", r.Method, r.Header.Get("X-Hub"), data)
		io.WriteString(w, "{}")
	})
	hub.HandleFunc("/icons/", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "image/svg+xml")
		io.WriteString(w, `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24"><circle cx="12" cy="12" r="10" fill="#3b82f6"/></svg>`)
	})
	hubLn, err := peer.Listen("tcp", ":9300")
	if err != nil {
		t.Fatal(err)
	}
	go http.Serve(hubLn, hub)

	// HUB_E2E_CLOUDCLI=127.0.0.1:4330：把这台电脑上的一个网页服务挂到假机器的 4320 端口（测默认网页、自动更新）
	if target := os.Getenv("HUB_E2E_CLOUDCLI"); target != "" {
		ln, err := peer.Listen("tcp", ":4320")
		if err != nil {
			t.Fatal(err)
		}
		go func() {
			for {
				conn, err := ln.Accept()
				if err != nil {
					return
				}
				go func() {
					defer conn.Close()
					out, err := net.Dial("tcp", target)
					if err != nil {
						return
					}
					defer out.Close()
					go io.Copy(out, conn)
					io.Copy(conn, out)
				}()
			}
		}()
	}

	info, _ := json.Marshal(map[string]string{"control": control.HTTPTestServer.URL, "peer": peerIP})
	os.WriteFile(dir+"/info.json", info, 0o600)
	for {
		if _, err := os.Stat(dir + "/info.json"); err != nil {
			return
		}
		// 登录完就不再要密钥（真的控制服务器认已经登录的设备，testcontrol 不会）
		if _, err := os.Stat(dir + "/nokey"); err == nil && control.RequireAuthKey != "" {
			control.RequireAuthKey = ""
		}
		time.Sleep(300 * time.Millisecond)
	}
}
