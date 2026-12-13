package main

import (
	"context"
	"errors"
	"net"
	"reflect"
	"testing"
)

func TestParseDNSServers(t *testing.T) {
	got := parseDNSServers("192.168.1.1, 8.8.8.8;2001:4860:4860::8888 192.168.1.1 example.com 1.1.1.1:53 fe80::1%wlan0 0.0.0.0 ::ffff:9.9.9.9 224.0.0.1 10.0.0.1 10.0.0.2")
	want := []string{"192.168.1.1", "8.8.8.8", "2001:4860:4860::8888", "9.9.9.9"}
	if !reflect.DeepEqual(got, want) {
		t.Fatalf("got %v want %v", got, want)
	}
	if len(parseDNSServers("")) != 0 || len(parseDNSServers(" , ;")) != 0 {
		t.Fatal("empty input must give no servers")
	}
}

func TestChooseDNSServers(t *testing.T) {
	if got := chooseDNSServers("10.1.1.1", false); !reflect.DeepEqual(got, []string{"10.1.1.1"}) {
		t.Fatalf("env wins: %v", got)
	}
	if got := chooseDNSServers("10.1.1.1", true); !reflect.DeepEqual(got, []string{"10.1.1.1"}) {
		t.Fatalf("env wins even with resolv.conf: %v", got)
	}
	if got := chooseDNSServers("", true); got != nil {
		t.Fatalf("resolv.conf present and no env: leave default, got %v", got)
	}
	if got := chooseDNSServers("garbage", true); got != nil {
		t.Fatalf("invalid env must not override: %v", got)
	}
	if got := chooseDNSServers("", false); !reflect.DeepEqual(got, fallbackDNS) {
		t.Fatalf("neither: fallback expected, got %v", got)
	}
	got := chooseDNSServers("", false)
	got[0] = "x"
	if fallbackDNS[0] == "x" {
		t.Fatal("fallback list must be copied")
	}
}

func TestResolverTriesServersInOrderOnPort53(t *testing.T) {
	var dialed []string
	dial := func(ctx context.Context, network, addr string) (net.Conn, error) {
		dialed = append(dialed, addr)
		if addr == "10.0.0.1:53" {
			return nil, errors.New("unreachable")
		}
		c, _ := net.Pipe()
		return c, nil
	}
	r := newResolver([]string{"10.0.0.1", "10.0.0.2"}, dial)
	if !r.PreferGo || r.Dial == nil {
		t.Fatal("resolver must be pure Go with a custom dialer")
	}
	c, err := r.Dial(context.Background(), "udp", "ignored:53")
	if err != nil {
		t.Fatal(err)
	}
	c.Close()
	want := []string{"10.0.0.1:53", "10.0.0.2:53"}
	if !reflect.DeepEqual(dialed, want) {
		t.Fatalf("dialed %v want %v", dialed, want)
	}
}

func TestResolverReportsLastErrorWhenAllFail(t *testing.T) {
	dial := func(ctx context.Context, network, addr string) (net.Conn, error) { return nil, errors.New("down") }
	r := newResolver([]string{"10.0.0.1"}, dial)
	if _, err := r.Dial(context.Background(), "udp", "x"); err == nil {
		t.Fatal("expected error")
	}
}
