package core

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"syscall"
	"testing"
	"time"

	"tailscale.com/net/netns"
	"tailscale.com/tsnet"
	"tailscale.com/tstest/integration"
	"tailscale.com/tstest/integration/testcontrol"
	"tailscale.com/types/logger"
)

type fakePlatform struct{ interfaces string }

func (f fakePlatform) Interfaces() string            { return f.interfaces }
func (f fakePlatform) OnState()                      {}
func (f fakePlatform) Bind(int32)                    {}
func (f fakePlatform) Lookup(string) (string, error) { return "", nil }

func waitState(t *testing.T, c *Node, want string) {
	t.Helper()
	for deadline := time.Now().Add(30 * time.Second); time.Now().Before(deadline); time.Sleep(50 * time.Millisecond) {
		if strings.Contains(c.Status(), `"state":"`+want+`"`) {
			return
		}
	}
	t.Fatalf("没有变成 %s：%s", want, c.Status())
}

func TestProxyOverTailnet(t *testing.T) {
	netns.SetEnabled(false)
	control := &testcontrol.Server{DERPMap: integration.RunDERPAndSTUN(t, logger.Discard, "127.0.0.1"), MagicDNSDomain: "tail-scale.ts.net", Logf: logger.Discard, RequireAuthKey: "good-key"}
	control.HTTPTestServer = httptest.NewUnstartedServer(control)
	control.HTTPTestServer.Start()
	t.Cleanup(control.HTTPTestServer.Close)
	controlURL := control.HTTPTestServer.URL

	ctx, cancel := context.WithTimeout(context.Background(), time.Minute)
	defer cancel()
	peer := &tsnet.Server{Dir: t.TempDir(), ControlURL: controlURL, Hostname: "nas", AuthKey: "good-key"}
	t.Cleanup(func() { peer.Close() })
	st, err := peer.Up(ctx)
	if err != nil {
		t.Fatal(err)
	}
	ln, err := peer.Listen("tcp", ":80")
	if err != nil {
		t.Fatal(err)
	}
	go http.Serve(ln, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Header.Get("Proxy-Authorization") != "" {
			t.Error("代理密码漏给了网站")
		}
		body, _ := io.ReadAll(r.Body)
		fmt.Fprintf(w, "host=%s method=%s xhub=%s body=%s", r.Host, r.Method, r.Header.Get("X-Hub"), body)
	}))
	peerIP := st.TailscaleIPs[0].String()

	dir := t.TempDir()
	c, err := NewNode(dir, fakePlatform{})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Forget() })
	if c.Registered() {
		t.Fatal("还没登录就说登录过")
	}
	c.Start(controlURL, "", "phone")
	waitState(t, c, "login")
	if _, err := c.Fetch("GET", "http://"+peerIP+"/", ""); err == nil {
		t.Fatal("没登录也能访问 tailnet")
	}
	c.Start(controlURL, "good-key", "phone")
	waitState(t, c, "running")
	if !c.Registered() {
		t.Fatal("登录后没记下来")
	}

	base := fmt.Sprintf("127.0.0.1:%d", c.ProxyPort())
	client := func(password string) *http.Client {
		return &http.Client{Timeout: 30 * time.Second, Transport: &http.Transport{Proxy: http.ProxyURL(&url.URL{Scheme: "http", Host: base, User: url.UserPassword("hub", password)})}}
	}
	get := func(address string) string {
		t.Helper()
		res, err := client(c.ProxyPassword()).Post(address, "text/plain", strings.NewReader("hi"))
		if err != nil {
			t.Fatal(err)
		}
		defer res.Body.Close()
		text, _ := io.ReadAll(res.Body)
		return string(text)
	}
	if got := get("http://" + peerIP + "/x"); got != "host="+peerIP+" method=POST xhub= body=hi" {
		t.Fatalf("按 IP：%q", got)
	}
	if got := get("http://nas/x"); !strings.HasPrefix(got, "host=nas ") {
		t.Fatalf("按短名字：%q", got)
	}
	if got := get("http://nas.tail-scale.ts.net/x"); !strings.HasPrefix(got, "host=nas.tail-scale.ts.net ") {
		t.Fatalf("按 MagicDNS 名字：%q", got)
	}
	// 没有密码、密码不对：别的 App 用不了
	res, err := client("wrong").Get("http://" + peerIP + "/")
	if err != nil || res.StatusCode != http.StatusProxyAuthRequired {
		t.Fatalf("密码不对应该是 407：%v %v", res, err)
	}
	// 手机本机的端口不给访问
	if got := get("http://127.0.0.1:1/"); !strings.Contains(got, "本机") {
		t.Fatalf("本机地址应该被拒绝：%q", got)
	}
	// 不在 tailnet 里的 100.64 地址、名字：不能改走系统网络
	for _, host := range []string{"100.101.102.5", "nobody", "nobody.tail-scale.ts.net"} {
		if got := get("http://" + host + ":9300/"); !strings.Contains(got, "tailnet 里没有") {
			t.Fatalf("%s 应该被拒绝：%.100q", host, got)
		}
	}
	// CONNECT（https、WebSocket）
	conn, err := net.Dial("tcp", base)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()
	conn.SetDeadline(time.Now().Add(20 * time.Second))
	request, _ := http.NewRequest("CONNECT", "http://"+peerIP+":80", nil)
	request.Host = peerIP + ":80"
	request.SetBasicAuth("hub", c.ProxyPassword())
	request.Header.Set("Proxy-Authorization", request.Header.Get("Authorization"))
	request.Header.Del("Authorization")
	request.Write(conn)
	reader := bufio.NewReader(conn)
	if res, err := http.ReadResponse(reader, request); err != nil || res.StatusCode != 200 {
		t.Fatalf("CONNECT：%v %v", res, err)
	}
	io.WriteString(conn, "GET /t HTTP/1.1\r\nHost: inner\r\nConnection: close\r\n\r\n")
	if res, err := http.ReadResponse(reader, nil); err != nil || res.StatusCode != 200 {
		t.Fatalf("隧道里的请求：%v %v", res, err)
	}

	if res, err := c.Fetch("POST", "http://nas/api/scan", "{}"); err != nil || !strings.Contains(string(res.Body), "xhub=1 body={}") {
		t.Fatalf("Fetch：%+v %v", res, err)
	}
	if !strings.Contains(c.Status(), `"name":"nas"`) {
		t.Fatalf("状态里没有对方：%s", c.Status())
	}
	c.NetworkChanged("en0", true)

	target, err := os.Create(filepath.Join(t.TempDir(), "file"))
	if err != nil {
		t.Fatal(err)
	}
	fd, err := syscall.Dup(int(target.Fd()))
	if err != nil {
		t.Fatal(err)
	}
	if n, err := c.Download("http://nas/file", "a=b", "ua", "", fd, false); err != nil || n == 0 {
		t.Fatalf("下载：%d %v", n, err)
	}
	if data, _ := os.ReadFile(target.Name()); !strings.HasPrefix(string(data), "host=nas method=GET") {
		t.Fatalf("下载的内容：%q", data)
	}

	// 重新打开 App：不给密钥也能连上，还是同一台设备。
	// testcontrol 的 RequireAuthKey 对已登录的设备也要密钥（真的控制服务器不会），所以先去掉。
	selfIP := regexp.MustCompile(`"ip":"[^"]+","name":"phone"`)
	before := selfIP.FindString(c.Status())
	control.RequireAuthKey = ""
	c.Start(controlURL, "", "phone")
	waitState(t, c, "running")
	if after := selfIP.FindString(c.Status()); before == "" || after != before {
		t.Fatalf("重连后变成了另一台设备：%q → %q", before, after)
	}
	if got := get("http://nas/again"); !strings.HasPrefix(got, "host=nas ") {
		t.Fatalf("重连后：%q", got)
	}
	c.Forget()
	if c.Registered() {
		t.Fatal("退出后还留着登录")
	}
}

func TestParseInterfaces(t *testing.T) {
	list, err := parseInterfaces(`[{"name":"wlan0","index":3,"mtu":1500,"up":true,"multicast":true,"addrs":["192.168.0.20/24","fe80::1%wlan0/64","fd00::2/64"]},{"name":"lo","index":1,"up":true,"loopback":true,"addrs":["127.0.0.1/8"]}]`)
	if err != nil || len(list) != 2 {
		t.Fatal(list, err)
	}
	if list[0].Flags&net.FlagUp == 0 || list[0].AltAddrs[0].String() != "192.168.0.20/24" || !list[1].IsLoopback() {
		t.Fatalf("%+v", list)
	}
}

func TestIsTailnet(t *testing.T) {
	for host, want := range map[string]bool{"100.101.102.5": true, "fd7a:115c:a1e0::5": true, "nas": true, "nas.ts.example.com": true, "NAS.ts.example.com.": true, "192.168.0.17": false, "example.cn": false, "evilts.example.com": false, "8.8.8.8": false} {
		if got := isTailnet(host, "ts.example.com"); got != want {
			t.Errorf("%s = %v", host, got)
		}
	}
}
