// Package core 是 App 里的 Tailscale：用 tsnet 在进程内加入 tailnet（不占用系统 VPN），
// 并在 127.0.0.1 开一个带密码的 HTTP 代理给 WebView 用。
// tailnet 的地址走 Tailscale，其他地址走手机自己的网络。
package core

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"crypto/tls"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"net/http/httputil"
	"net/netip"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"

	"tailscale.com/envknob"
	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/net/netmon"
	"tailscale.com/net/tsaddr"
	"tailscale.com/paths"
	"tailscale.com/tsnet"
)

// Platform 由安卓那边实现。
type Platform interface {
	// Interfaces 返回网卡列表的 JSON。安卓 11 起 Go 自己读不到网卡，要由系统 API 给。空串表示用 Go 自带的。
	Interfaces() string
	// OnState 在连接状态变化时调用（可能在任意线程）。
	OnState()
	// Bind 把一个套接字绑到手机本来的网络（Wi-Fi / 流量）上，绕开别的 App 开的 VPN。
	Bind(fd int32)
	// Lookup 用手机本来的网络查域名，返回逗号隔开的 IP。
	Lookup(host string) (string, error)
}

type Node struct {
	dir      string
	platform Platform
	ln       net.Listener
	password string
	proxied  *http.Transport // 代理转发用的连接

	mu      sync.Mutex
	srv     *tsnet.Server
	cancel  context.CancelFunc
	state   string // off | starting | login | approval | running | stopped
	authURL string
	errText string
}

type iface struct {
	Name         string   `json:"name"`
	Index        int      `json:"index"`
	MTU          int      `json:"mtu"`
	Up           bool     `json:"up"`
	Loopback     bool     `json:"loopback"`
	PointToPoint bool     `json:"p2p"`
	Multicast    bool     `json:"multicast"`
	Addrs        []string `json:"addrs"` // CIDR
}

func parseInterfaces(text string) ([]netmon.Interface, error) {
	var list []iface
	if err := json.Unmarshal([]byte(text), &list); err != nil {
		return nil, err
	}
	out := make([]netmon.Interface, 0, len(list))
	for _, item := range list {
		ni := &net.Interface{Index: item.Index, MTU: item.MTU, Name: item.Name}
		if item.Up {
			ni.Flags |= net.FlagUp | net.FlagRunning
		}
		if item.Loopback {
			ni.Flags |= net.FlagLoopback
		}
		if item.PointToPoint {
			ni.Flags |= net.FlagPointToPoint
		}
		if item.Multicast {
			ni.Flags |= net.FlagMulticast
		}
		addrs := []net.Addr{} // 非 nil：告诉 netmon 不要再去问系统
		for _, text := range item.Addrs {
			if prefix, err := netip.ParsePrefix(text); err == nil {
				ip := prefix.Addr().WithZone("")
				addrs = append(addrs, &net.IPNet{IP: ip.AsSlice(), Mask: net.CIDRMask(prefix.Bits(), ip.BitLen())})
			}
		}
		out = append(out, netmon.Interface{Interface: ni, AltAddrs: addrs})
	}
	return out, nil
}

// NewNode 准备好本机代理，还不连接。dir 是 App 私有目录。
func NewNode(dir string, platform Platform) (*Node, error) {
	envknob.SetNoLogsNoSupport() // 不往 Tailscale 官方上传日志
	state := filepath.Join(dir, "tsnet")
	if err := os.MkdirAll(state, 0o700); err != nil {
		return nil, err
	}
	// 安卓没有 HOME 之类的目录，Tailscale 找不到地方放文件就会 panic：都指到 App 私有目录
	os.Setenv("TS_LOGS_DIR", state)
	paths.AppSharedDir.Store(state)
	if platform != nil && platform.Interfaces() != "" {
		netmon.RegisterInterfaceGetter(func() ([]netmon.Interface, error) {
			return parseInterfaces(platform.Interfaces())
		})
		bypassVPN(platform)
	}
	raw := make([]byte, 24)
	if _, err := rand.Read(raw); err != nil {
		return nil, err
	}
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		return nil, err
	}
	c := &Node{dir: state, platform: platform, ln: ln, password: hex.EncodeToString(raw), state: "off"}
	c.proxied = c.transport()
	go (&http.Server{Handler: c.proxyHandler(), ReadHeaderTimeout: 30 * time.Second, ErrorLog: log.New(io.Discard, "", 0)}).Serve(ln)
	return c, nil
}

// ProxyPort、ProxyUser、ProxyPassword：WebView 用的本机代理。密码每次启动都换。
func (c *Node) ProxyPort() int        { return c.ln.Addr().(*net.TCPAddr).Port }
func (c *Node) ProxyUser() string     { return "hub" }
func (c *Node) ProxyPassword() string { return c.password }

// Registered：这台手机以前登录过（本地有节点密钥），不用再填登录密钥。
func (c *Node) Registered() bool {
	_, err := os.Stat(filepath.Join(c.dir, "registered"))
	return err == nil
}

// Start 开始连接，马上返回，进展看 Status。key 只在第一次登录时需要，不保存。
func (c *Node) Start(controlURL, key, hostname string) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.closeLocked()
	if err := os.MkdirAll(c.dir, 0o700); err != nil {
		return err
	}
	srv := &tsnet.Server{Dir: c.dir, ControlURL: controlURL, AuthKey: strings.TrimSpace(key), Hostname: hostname, UserLogf: func(string, ...any) {}}
	ctx, cancel := context.WithCancel(context.Background())
	c.srv, c.cancel, c.state, c.authURL, c.errText = srv, cancel, "starting", "", ""
	go c.run(ctx, srv)
	return nil
}

func (c *Node) set(srv *tsnet.Server, change func()) {
	c.mu.Lock()
	if c.srv != srv { // 已经重新开始或退出了
		c.mu.Unlock()
		return
	}
	change()
	c.mu.Unlock()
	if c.platform != nil {
		c.platform.OnState()
	}
}

func (c *Node) run(ctx context.Context, srv *tsnet.Server) {
	fail := func(err error) {
		if ctx.Err() == nil {
			c.set(srv, func() { c.state, c.errText = "stopped", err.Error() })
		}
	}
	if err := srv.Start(); err != nil {
		fail(err)
		return
	}
	lc, err := srv.LocalClient()
	if err != nil {
		fail(err)
		return
	}
	for ctx.Err() == nil {
		watcher, err := lc.WatchIPNBus(ctx, ipn.NotifyInitialState)
		if err != nil {
			fail(err)
			return
		}
		for {
			n, err := watcher.Next()
			if err != nil {
				break
			}
			c.set(srv, func() {
				if n.ErrMessage != nil && *n.ErrMessage != "" {
					c.errText = *n.ErrMessage
				}
				if n.BrowseToURL != nil {
					c.authURL = *n.BrowseToURL
				}
				if n.State == nil {
					return
				}
				switch *n.State {
				case ipn.Running:
					c.state, c.errText, c.authURL = "running", "", ""
					os.WriteFile(filepath.Join(c.dir, "registered"), nil, 0o600)
				case ipn.NeedsLogin:
					c.state = "login"
				case ipn.NeedsMachineAuth:
					c.state = "approval"
				case ipn.Stopped:
					c.state = "stopped"
				default:
					c.state = "starting"
				}
			})
		}
		watcher.Close()
		select {
		case <-ctx.Done():
		case <-time.After(time.Second):
		}
	}
}

type peer struct {
	Name   string `json:"name"`
	IP     string `json:"ip"`
	OS     string `json:"os"`
	Online bool   `json:"online"`
	Direct bool   `json:"direct"`
}

// Status 返回 JSON：state、authURL、error、ip、name、suffix、peers。
func (c *Node) Status() string {
	c.mu.Lock()
	srv := c.srv
	out := map[string]any{"state": c.state, "authURL": c.authURL, "error": c.errText}
	running := c.state == "running"
	c.mu.Unlock()
	if running {
		ctx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		if lc, err := srv.LocalClient(); err == nil {
			if st, err := lc.Status(ctx); err == nil && st.Self != nil {
				if len(st.Self.TailscaleIPs) > 0 {
					out["ip"] = st.Self.TailscaleIPs[0].String()
				}
				out["name"] = strings.SplitN(st.Self.DNSName, ".", 2)[0]
				if st.CurrentTailnet != nil {
					out["suffix"] = st.CurrentTailnet.MagicDNSSuffix
				}
				peers := []peer{}
				for _, p := range st.Peer {
					item := peer{Name: strings.SplitN(p.DNSName, ".", 2)[0], OS: p.OS, Online: p.Online, Direct: p.CurAddr != ""}
					if len(p.TailscaleIPs) > 0 {
						item.IP = p.TailscaleIPs[0].String()
					}
					peers = append(peers, item)
				}
				out["peers"] = peers
			}
		}
	}
	text, _ := json.Marshal(out)
	return string(text)
}

// NetworkChanged：手机切了 Wi-Fi / 流量，或者从后台回来，让 Tailscale 马上重新找路。
// route 是现在走的网卡，没有网络时是空串。moved 表示换了一个网络（哪怕网卡名和地址没变）：
// 套接字是绑在旧网络上的，得全部重开。
func (c *Node) NetworkChanged(route string, moved bool) {
	setDefaultRoute(route)
	c.proxied.CloseIdleConnections() // 旧连接多半已经断了，别让下一个请求在上面干等
	c.mu.Lock()
	srv, running := c.srv, c.state != "off"
	c.mu.Unlock()
	if srv == nil || !running {
		return
	}
	defer func() { recover() }() // 还没启动完时 Sys() 里是空的
	if mon, ok := srv.Sys().NetMon.GetOK(); ok {
		mon.InjectEvent()
	}
	if ms, ok := srv.Sys().MagicSock.GetOK(); ok && moved && route != "" {
		ms.Rebind()
		ms.ReSTUN("network-changed")
	}
}

// Forget 断开并删掉这台手机的节点密钥，下次要重新登录。
func (c *Node) Forget() error {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.closeLocked()
	c.state, c.authURL, c.errText = "off", "", ""
	return os.RemoveAll(c.dir)
}

func (c *Node) closeLocked() {
	if c.srv == nil {
		return
	}
	c.cancel()
	c.srv.Close()
	c.srv = nil
}

// ---------- 连接 ----------

// isTailnet：要走 Tailscale 的地址。裸主机名（nas）和 MagicDNS 名字也算。
func isTailnet(host, suffix string) bool {
	host = strings.TrimSuffix(strings.ToLower(host), ".")
	if ip, err := netip.ParseAddr(host); err == nil {
		return tsaddr.IsTailscaleIP(ip)
	}
	return !strings.Contains(host, ".") || (suffix != "" && strings.HasSuffix(host, "."+suffix))
}

func (c *Node) suffix() string {
	c.mu.Lock()
	srv, running := c.srv, c.state == "running"
	c.mu.Unlock()
	if !running {
		return ""
	}
	defer func() { recover() }()
	lc, err := srv.LocalClient()
	if err != nil {
		return ""
	}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	st, err := lc.StatusWithoutPeers(ctx)
	if err != nil || st.CurrentTailnet == nil {
		return ""
	}
	return strings.ToLower(st.CurrentTailnet.MagicDNSSuffix)
}

var (
	errOffline  = errors.New("还没有连上 tailnet")
	errLoopback = errors.New("不能通过代理访问手机本机")
	errUnknown  = errors.New("tailnet 里没有这台机器")
)

// failureKind：打不开的原因，App 按它显示说明（见 Tab.kt）。
func failureKind(err error) string {
	switch {
	case errors.Is(err, errOffline):
		return "offline"
	case errors.Is(err, errUnknown):
		return "unknown"
	case strings.Contains(err.Error(), "refused"):
		return "refused"
	}
	return "unreachable"
}

func (c *Node) dial(ctx context.Context, network, addr string) (net.Conn, error) {
	host, port, err := net.SplitHostPort(addr)
	if err != nil {
		return nil, err
	}
	if ip, err := netip.ParseAddr(host); host == "localhost" || (err == nil && (ip.Unmap().IsLoopback() || ip.IsUnspecified())) {
		return nil, errLoopback
	}
	suffix := ""
	if _, err := netip.ParseAddr(host); err != nil && strings.Contains(host, ".") {
		suffix = c.suffix()
	}
	if !isTailnet(host, suffix) {
		// 普通网页照旧跟着系统走（开着 VPN 就走 VPN），域名也用系统的解析
		return (&net.Dialer{Timeout: 20 * time.Second, KeepAlive: 30 * time.Second, Resolver: &net.Resolver{}}).DialContext(ctx, network, addr)
	}
	ctx, cancel := context.WithTimeout(ctx, 25*time.Second)
	defer cancel()
	srv, err := c.waitRunning(ctx)
	if err != nil {
		return nil, err
	}
	ip, err := lookupPeer(ctx, srv, host)
	if err != nil {
		return nil, err
	}
	return srv.Dial(ctx, "tcp", net.JoinHostPort(ip.String(), port))
}

// waitRunning：刚打开 App 时在这里等连上。
func (c *Node) waitRunning(ctx context.Context) (*tsnet.Server, error) {
	for {
		c.mu.Lock()
		srv, state := c.srv, c.state
		c.mu.Unlock()
		switch {
		case state == "running":
			return srv, nil
		case state == "off" && c.Registered(): // 登录过，马上就会开始连
		case srv == nil || state != "starting":
			return nil, errOffline
		}
		select {
		case <-ctx.Done():
			return nil, errOffline
		case <-time.After(100 * time.Millisecond):
		}
	}
}

// lookupPeer 把 tailnet 地址（IP 或名字）对应到一台确实在 tailnet 里的机器。
// 不能直接交给 tsnet：不认识的地址它会改用系统网络去连，而运营商内网也用 100.64.0.0/10，会连到陌生机器。
func lookupPeer(ctx context.Context, srv *tsnet.Server, host string) (netip.Addr, error) {
	lc, err := srv.LocalClient()
	if err != nil {
		return netip.Addr{}, err
	}
	st, err := lc.Status(ctx)
	if err != nil {
		return netip.Addr{}, err
	}
	peers := []*ipnstate.PeerStatus{}
	if st.Self != nil {
		peers = append(peers, st.Self)
	}
	for _, p := range st.Peer {
		peers = append(peers, p)
	}
	ip, notIP := netip.ParseAddr(host)
	host = strings.TrimSuffix(strings.ToLower(host), ".")
	for _, p := range peers {
		if notIP == nil {
			if slices.Contains(p.TailscaleIPs, ip) {
				return ip, nil
			}
			continue
		}
		name := strings.TrimSuffix(strings.ToLower(p.DNSName), ".")
		if len(p.TailscaleIPs) > 0 && (name == host || strings.SplitN(name, ".", 2)[0] == host) {
			return p.TailscaleIPs[0], nil
		}
	}
	return netip.Addr{}, fmt.Errorf("%w：%s", errUnknown, host)
}

func (c *Node) transport() *http.Transport {
	return &http.Transport{
		DialContext:         c.dial,
		DisableCompression:  true, // 原样转给 WebView
		MaxIdleConnsPerHost: 16,
		IdleConnTimeout:     60 * time.Second,
		TLSHandshakeTimeout: 15 * time.Second,
	}
}

func (c *Node) authorized(r *http.Request) bool {
	want := "Basic " + base64.StdEncoding.EncodeToString([]byte(c.ProxyUser()+":"+c.password))
	return subtle.ConstantTimeCompare([]byte(r.Header.Get("Proxy-Authorization")), []byte(want)) == 1
}

func (c *Node) proxyHandler() http.Handler {
	plain := &httputil.ReverseProxy{
		Rewrite:       func(*httputil.ProxyRequest) {}, // 地址、Host 都不改
		Transport:     c.proxied,
		FlushInterval: -1, // SSE 之类要马上送到
		ErrorLog:      log.New(io.Discard, "", 0),
		ErrorHandler: func(w http.ResponseWriter, r *http.Request, err error) {
			w.Header().Set("Content-Type", "text/plain; charset=utf-8")
			w.Header().Set("X-Hub-Proxy-Error", failureKind(err))
			w.WriteHeader(http.StatusBadGateway)
			fmt.Fprintf(w, "打不开 %s：%v", r.URL.Host, err)
		},
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !c.authorized(r) {
			w.Header().Set("Proxy-Authenticate", `Basic realm="hub"`)
			w.WriteHeader(http.StatusProxyAuthRequired)
			return
		}
		if r.Method == http.MethodConnect {
			c.tunnel(w, r)
			return
		}
		if r.URL.Scheme != "http" || r.URL.Host == "" {
			http.Error(w, "bad proxy request", http.StatusBadRequest)
			return
		}
		plain.ServeHTTP(w, r)
	})
}

// tunnel 处理 CONNECT：https 和 WebSocket。
func (c *Node) tunnel(w http.ResponseWriter, r *http.Request) {
	upstream, err := c.dial(r.Context(), "tcp", r.Host)
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadGateway)
		return
	}
	defer upstream.Close()
	client, buffered, err := http.NewResponseController(w).Hijack()
	if err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	defer client.Close()
	if _, err := io.WriteString(client, "HTTP/1.1 200 Connection established\r\n\r\n"); err != nil {
		return
	}
	done := make(chan struct{}, 2)
	copyHalf := func(dst net.Conn, src io.Reader) {
		io.Copy(dst, src)
		if half, ok := dst.(interface{ CloseWrite() error }); ok {
			half.CloseWrite()
		} else {
			dst.Close()
		}
		done <- struct{}{}
	}
	go copyHalf(upstream, buffered)
	go copyHalf(client, upstream)
	<-done
	<-done
}

// IsTailnet：这个主机名是不是 tailnet 里的（自签名证书只对它们询问放行）。
func (c *Node) IsTailnet(host string) bool { return isTailnet(strings.Trim(host, "[]"), c.suffix()) }

// Download 把一个网址的内容写进文件描述符 fd（会关掉它），返回字节数。
// insecure：这个网站的自签名证书用户已经同意过。
func (c *Node) Download(url, cookie, userAgent, referer string, fd int, insecure bool) (int64, error) {
	file := os.NewFile(uintptr(fd), "download")
	if file == nil {
		return 0, errors.New("文件打不开")
	}
	defer file.Close()
	req, err := http.NewRequest(http.MethodGet, url, nil)
	if err != nil {
		return 0, err
	}
	for name, value := range map[string]string{"Cookie": cookie, "User-Agent": userAgent, "Referer": referer} {
		if value != "" {
			req.Header.Set(name, value)
		}
	}
	transport := c.transport()
	transport.ResponseHeaderTimeout = 60 * time.Second
	if insecure {
		// 只对用户同意过的那一个主机放行；跳转到别的主机时照常校验
		host := req.URL.Hostname()
		transport.DialTLSContext = func(ctx context.Context, network, addr string) (net.Conn, error) {
			conn, err := c.dial(ctx, network, addr)
			if err != nil {
				return nil, err
			}
			name, _, _ := net.SplitHostPort(addr)
			secure := tls.Client(conn, &tls.Config{ServerName: name, InsecureSkipVerify: name == host})
			if err := secure.HandshakeContext(ctx); err != nil {
				conn.Close()
				return nil, err
			}
			return secure, nil
		}
	}
	defer transport.CloseIdleConnections()
	res, err := (&http.Client{Transport: transport}).Do(req)
	if err != nil {
		return 0, err
	}
	defer res.Body.Close()
	if res.StatusCode != http.StatusOK {
		return 0, fmt.Errorf("网站返回 %s", res.Status)
	}
	return io.Copy(file, res.Body)
}

// ---------- 首页读 Hub 的数据 ----------

type Response struct {
	Status int
	Type   string
	Body   []byte
}

// Fetch 直接请求一个网址（首页用来读 Hub 的接口和图标），不经过代理端口。
func (c *Node) Fetch(method, url, body string) (*Response, error) {
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, method, url, strings.NewReader(body))
	if err != nil {
		return nil, err
	}
	if method != http.MethodGet {
		req.Header.Set("Content-Type", "application/json")
		req.Header.Set("X-Hub", "1")
	}
	transport := c.transport()
	defer transport.CloseIdleConnections()
	res, err := (&http.Client{Transport: transport}).Do(req)
	if err != nil {
		return nil, err
	}
	defer res.Body.Close()
	data, err := io.ReadAll(io.LimitReader(res.Body, 16<<20))
	if err != nil {
		return nil, err
	}
	return &Response{Status: res.StatusCode, Type: res.Header.Get("Content-Type"), Body: data}, nil
}
