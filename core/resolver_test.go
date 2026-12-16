package core

import (
	"context"
	"errors"
	"net/netip"
	"slices"
	"testing"
	"time"
)

func TestResolver(t *testing.T) {
	r := newResolver(func(host string) (string, error) {
		switch host {
		case "both.example.com":
			return "192.0.2.7,2001:db8::7", nil
		case "four.example.com":
			return "192.0.2.4", nil
		}
		return "", errors.New("unknown host")
	})
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	for host, want := range map[string][]string{"both.example.com": {"192.0.2.7", "2001:db8::7"}, "four.example.com": {"192.0.2.4"}} {
		got, err := r.LookupNetIP(ctx, "ip", host)
		var text []string
		for _, ip := range got {
			text = append(text, netip.Addr(ip).Unmap().String())
		}
		slices.Sort(text)
		if err != nil || !slices.Equal(text, want) {
			t.Errorf("%s = %v %v，应该是 %v", host, text, err, want)
		}
	}
	start := time.Now()
	if got, err := r.LookupNetIP(ctx, "ip", "missing.example.com"); err == nil {
		t.Errorf("不存在的域名查到了 %v", got)
	}
	if took := time.Since(start); took > 2*time.Second {
		t.Errorf("查不到时等了 %v", took)
	}
}
