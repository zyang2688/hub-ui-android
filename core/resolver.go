package core

import (
	"context"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/netip"
	"strings"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

// 手机开着代理类 VPN 时，系统默认的域名解析归 VPN 管，常常给的是只在 VPN 里有效的假地址（fake-ip）。
// Tailscale 的连接绕开了 VPN，域名也得用手机本来的网络（Wi-Fi / 流量）去查，由安卓那边的 Lookup 完成。
//
// Go 的解析器只能换“怎么连 DNS 服务器”，所以这里在内存里扮演一个只会回答 A / AAAA 的 DNS 服务器。
func newResolver(lookup func(host string) (string, error)) *net.Resolver {
	return &net.Resolver{PreferGo: true, Dial: func(context.Context, string, string) (net.Conn, error) {
		client, server := net.Pipe() // 不是 PacketConn，Go 会用 DNS over TCP 的格式：两字节长度 + 内容
		go serveDNS(server, lookup)
		return client, nil
	}}
}

func serveDNS(conn net.Conn, lookup func(string) (string, error)) {
	defer conn.Close()
	for {
		conn.SetDeadline(time.Now().Add(30 * time.Second))
		var size [2]byte
		if _, err := io.ReadFull(conn, size[:]); err != nil {
			return
		}
		query := make([]byte, binary.BigEndian.Uint16(size[:]))
		if _, err := io.ReadFull(conn, query); err != nil {
			return
		}
		answer, err := answerDNS(query, lookup)
		if err != nil {
			return
		}
		if _, err := conn.Write(append(binary.BigEndian.AppendUint16(nil, uint16(len(answer))), answer...)); err != nil {
			return
		}
	}
}

func answerDNS(query []byte, lookup func(string) (string, error)) ([]byte, error) {
	var parser dnsmessage.Parser
	header, err := parser.Start(query)
	if err != nil {
		return nil, err
	}
	q, err := parser.Question()
	if err != nil {
		return nil, err
	}
	reply := dnsmessage.Message{
		Header:    dnsmessage.Header{ID: header.ID, Response: true, RecursionDesired: true, RecursionAvailable: true},
		Questions: []dnsmessage.Question{q},
	}
	if q.Type != dnsmessage.TypeA && q.Type != dnsmessage.TypeAAAA {
		return reply.Pack()
	}
	found, err := lookup(strings.TrimSuffix(q.Name.String(), "."))
	if err == nil && found == "" {
		err = errors.New("no address")
	}
	if err != nil {
		reply.RCode = dnsmessage.RCodeServerFailure
		return reply.Pack()
	}
	for text := range strings.SplitSeq(found, ",") {
		ip, err := netip.ParseAddr(text)
		if err != nil {
			continue
		}
		head := dnsmessage.ResourceHeader{Name: q.Name, Type: q.Type, Class: dnsmessage.ClassINET, TTL: 30}
		switch ip = ip.Unmap(); {
		case ip.Is4() && q.Type == dnsmessage.TypeA:
			reply.Answers = append(reply.Answers, dnsmessage.Resource{Header: head, Body: &dnsmessage.AResource{A: ip.As4()}})
		case ip.Is6() && q.Type == dnsmessage.TypeAAAA:
			reply.Answers = append(reply.Answers, dnsmessage.Resource{Header: head, Body: &dnsmessage.AAAAResource{AAAA: ip.As16()}})
		}
	}
	return reply.Pack()
}
