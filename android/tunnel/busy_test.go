package tunnel

import (
	"context"
	"fmt"
	"net"
	"testing"
)

func TestDialRelay_BusyNamesTheSite(t *testing.T) {
	addr, _ := fakeHTTP(t, "HTTP/1.1 503 Service Temporarily Unavailable\r\nContent-Length: 0\r\n\r\n")
	withEndpoint(t, addr, "relay.test", "/app/x")
	withConns(t)
	_, err := dialRelay(context.Background(), testCred, net.IPv4(1, 1, 1, 1), 443)
	if err == nil {
		t.Fatal("dial succeeded")
	}
	var b busySites
	b.note("a.test", err)
	if got, want := b.take(), "relay: busy, 1 conns refused in 10s: a.test 1"; got != want {
		t.Fatalf("got %q, want %q", got, want)
	}
}

func TestBusySites_CountsOnly503(t *testing.T) {
	var b busySites
	b.note("a.test", httpStatus(502))
	b.note("a.test", errTimeout)
	b.note("a.test", nil)
	if got := b.take(); got != "" {
		t.Fatalf("got %q, want nothing", got)
	}
}

func TestBusySites_MostRefusedFirst(t *testing.T) {
	var b busySites
	for i := range busyTop + 1 {
		b.note(fmt.Sprintf("s%d.test", i), httpStatus(503))
	}
	for range 3 {
		b.note("1.2.3.4:443", fmt.Errorf("wrapped: %w", httpStatus(503)))
	}
	want := "relay: busy, 12 conns refused in 10s: 1.2.3.4:443 3, s0.test 1, s1.test 1, s2.test 1, s3.test 1, s4.test 1, s5.test 1, s6.test 1, 2 more sites"
	if got := b.take(); got != want {
		t.Fatalf("got  %q\nwant %q", got, want)
	}
	if got := b.take(); got != "" {
		t.Fatalf("counts survived: %q", got)
	}
}
