package core

import (
	"net"

	"tailscale.com/net/dnscache"
	"tailscale.com/net/netmon"
	"tailscale.com/net/netns"
)

func setDefaultRoute(name string) { netmon.UpdateLastKnownDefaultRouteInterface(name) }

// bypassVPN：Tailscale 自己的连接和域名解析都走 Wi-Fi / 流量，不进别的 App 开的 VPN。
// 代理软件常常不转发 UDP、IPv6，或者把家里的地址绕到外面去，从里面走 tailnet 会连不上。
func bypassVPN(platform Platform) {
	netns.SetAndroidBindToNetworkFunc(func(fd int) error {
		platform.Bind(int32(fd)) // 绑不上（VPN 不允许绕过）就照常走 VPN
		return nil
	})
	resolver := newResolver(platform.Lookup)
	net.DefaultResolver = resolver
	dnscache.Get().Forward = resolver
}
