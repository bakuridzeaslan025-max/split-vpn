package tunnel

import (
	"bufio"
	"bytes"
	"context"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"log"
	"maps"
	mrand "math/rand/v2"
	"net"
	"net/http"
	"os"
	"slices"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	utls "github.com/refraction-networking/utls"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/fdbased"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
	"gvisor.dev/gvisor/pkg/waiter"
)

// Fake resolver address inside the TUN. Must match TunnelVpnService.
var fakeDNS = net.IPv4(10, 255, 0, 2).To4()

var (
	mu          sync.Mutex
	rc          *routeCache
	s           *stack.Stack
	linkEP      stack.LinkEndpoint
	tunFile     *os.File
	connsMu     sync.Mutex
	activeConns map[net.Conn]struct{}
	doh         *http.Client
	dohCred     []byte // for SetEndpoint's new doh
	proberStop  chan struct{}
)

const (
	KindIntegrity = 1 // proof = 32-byte nonce + Play Integrity token
	KindInvite    = 2 // proof = one-shot invite code

	credSize = 77
)

var (
	ErrRejected  = errors.New("registration rejected")
	ErrNotIssuer = errors.New("relay is not an issuer")
	// The relay answered 404 to our credential: expired or revoked.
	ErrCredRejected = errors.New("credential rejected")
)

// The relay sits behind the cover site's nginx at a secret path. Sessions
// are a WebSocket upgrade (credential in the subprotocol header, raw bytes
// after 101, no WS framing); registration is a POST. See relay/http.go.
// id is the endpoint's label in Remote Config, for DialEvent; "" none.
type relayTarget struct{ addr, sni, path, id string }

// relayEP is read by every new relay session, so SetEndpoint moves them
// without touching sessions already open.
var relayEP atomic.Pointer[relayTarget]

func wsKey() string {
	var k [16]byte
	rand.Read(k[:])
	return base64.StdEncoding.EncodeToString(k[:])
}

const chromeUA = "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36"

// browserHeaders makes the request look like Chrome's and pads it: the
// cookie's random length (padMin..padMax) hides the otherwise constant size
// of our first TLS record. Only the length is visible from outside.
func browserHeaders(sni string) string {
	var n [1]byte
	rand.Read(n[:])
	pad := make([]byte, padMin+int(n[0])*(padMax-padMin)/255)
	rand.Read(pad)
	return "User-Agent: " + chromeUA + "\r\nOrigin: https://" + sni + "\r\n" +
		"Accept-Encoding: gzip, deflate, br\r\nAccept-Language: ru-RU,ru;q=0.9,en-US;q=0.8\r\n" +
		"Cache-Control: no-cache\r\nPragma: no-cache\r\n" +
		"Cookie: sid=" + base64.RawURLEncoding.EncodeToString(pad) + "\r\n"
}

const (
	padMin = 16
	padMax = 256
)

// httpRoundTrip sends one request over c and parses the response. The
// returned reader holds bytes the relay sent right after the headers.
func httpRoundTrip(c net.Conn, req string) (*http.Response, *bufio.Reader, error) {
	if _, err := io.WriteString(c, req); err != nil {
		return nil, nil, err
	}
	br := bufio.NewReader(c)
	res, err := http.ReadResponse(br, nil)
	if err != nil {
		// %w: dialResult tells a timeout and a reset from the cause.
		return nil, nil, fmt.Errorf("relay reply: %w", err)
	}
	return res, br, nil
}

// upgrade does the v3 handshake on c: 101 means the credential is accepted.
func upgrade(c net.Conn, ep *relayTarget, cred []byte) (*bufio.Reader, error) {
	req := "GET " + ep.path + " HTTP/1.1\r\nHost: " + ep.sni + "\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n" +
		browserHeaders(ep.sni) +
		"Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: " + wsKey() + "\r\n" +
		"Sec-WebSocket-Extensions: permessage-deflate; client_max_window_bits\r\n" +
		"Sec-WebSocket-Protocol: " + hex.EncodeToString(cred) + "\r\n\r\n"
	res, br, err := httpRoundTrip(c, req)
	if err != nil {
		return nil, err
	}
	// 404 is the relay's own answer to a bad credential (nginx-like, see
	// relay/http.go). Anything else (502/504) is nginx with no relay behind
	// it: an outage, or the prober would call a dead relay "back".
	switch res.StatusCode {
	case http.StatusSwitchingProtocols:
		return br, nil
	case http.StatusNotFound:
		return nil, ErrCredRejected
	default:
		return nil, httpStatus(res.StatusCode)
	}
}

// httpStatus: the relay's nginx answered the upgrade, but not with 101 or 404.
type httpStatus int

func (s httpStatus) Error() string { return fmt.Sprintf("relay reply: http %d", int(s)) }

// relayAlive: when the VDS last sent anything, in any session, its
// upgrade answers included.
var relayAlive atomic.Int64

// bufConn reads through the bufio.Reader that parsed the 101. It is the
// relay session past the handshake, so it counts the quota both ways.
type bufConn struct {
	net.Conn
	r *bufio.Reader
}

func (c *bufConn) Read(p []byte) (int, error) {
	n, err := c.r.Read(p)
	countQuota(n)
	if n > 0 {
		relayAlive.Store(time.Now().UnixNano())
	}
	return n, err
}

func (c *bufConn) Write(p []byte) (int, error) {
	n, err := c.Conn.Write(p)
	countQuota(n)
	return n, err
}

// CredExpires returns the credential's expiry as unix seconds, 0 if malformed.
func CredExpires(cred []byte) int64 {
	if len(cred) != credSize {
		return 0
	}
	return int64(binary.BigEndian.Uint32(cred[9:13]))
}

// Register asks the issuer relay for a credential. kind is KindIntegrity or
// KindInvite, proof its payload. Does not need the stack: call before Start.
func Register(vpnAddr, sni, path string, kind int, proof []byte) ([]byte, error) {
	if len(proof) == 0 || len(proof) > 16*1024 {
		return nil, fmt.Errorf("bad proof length %d", len(proof))
	}
	if path == "" {
		return nil, errors.New("no relay path")
	}
	// Any endpoint may be asked (anyEndpoint), so its failures say nothing
	// about the one the tunnel uses.
	c, err := dialTLS(context.Background(), notCounted, vpnAddr, sni)
	if err != nil {
		return nil, fmt.Errorf("relay unreachable: %v", err)
	}
	defer c.Close()
	c.SetDeadline(time.Now().Add(20 * time.Second))
	body := append([]byte{byte(kind)}, proof...)
	res, r, err := httpRoundTrip(c, fmt.Sprintf("POST %s HTTP/1.1\r\nHost: %s\r\n%sContent-Type: application/octet-stream\r\nContent-Length: %d\r\n\r\n%s",
		path, sni, browserHeaders(sni), len(body), body))
	if err != nil {
		return nil, err
	}
	// Refusals, including not-an-issuer, are the site's 404.
	if res.StatusCode == http.StatusNotFound {
		return nil, ErrRejected
	}
	if res.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("register: http %d", res.StatusCode)
	}
	var st [2]byte
	if _, err := io.ReadFull(r, st[:]); err != nil {
		return nil, fmt.Errorf("register reply: %v", err)
	}
	switch st[0] {
	case 0:
	case 1:
		return nil, ErrRejected
	case 2:
		return nil, ErrNotIssuer
	default:
		return nil, fmt.Errorf("register status %d", st[0])
	}
	cred := make([]byte, st[1])
	if _, err := io.ReadFull(r, cred); err != nil {
		return nil, fmt.Errorf("register reply: %v", err)
	}
	if len(cred) != credSize {
		return nil, fmt.Errorf("register: credential size %d", len(cred))
	}
	return cred, nil
}

// vpnAddr is "ip:port" — the caller resolves the host before the TUN takes
// over DNS, otherwise DoH would loop through our own resolver. sni is the
// hostname for TLS verification, path the relay's location on the cover
// site, id its label for DialEvent ("" for none), cred a credential from
// Register.
// domains is a newline-separated list of site suffixes that go through the
// relay; any other name inside the routed subnets is dialed directly via
// host. Sessions without a name (MTProto, plain TCP) go through the relay.
// routes are the TUN's subnets ("a.b.c.d/n" per line) and cacheFile the
// route cache (see routes.go); host hears when a listed site resolves
// outside routes. desyncFile keeps what works for direct YouTube on which
// network (desyncpick.go).
func Start(tunFd int, vpnAddr string, sni string, path string, id string, cred []byte, domains string, routes string, cacheFile string, desyncFile string, host Host, logger Logger) error {
	setLogger(logger)
	setDomains(domains)
	protector = host
	// SetQuota before the first Start had no one to tell.
	if overQuota() && host != nil {
		go host.QuotaExceeded()
	}
	routeCacheSet(newRouteCache(cacheFile, routes, host))
	if len(cred) != credSize {
		return fmt.Errorf("no credential")
	}
	if path == "" {
		return errors.New("no relay path")
	}
	// gomobile lends the Java array only for this call; every later
	// connection reads cred, so keep our own copy.
	cred = append([]byte(nil), cred...)
	relayEP.Store(&relayTarget{vpnAddr, sni, path, id})

	// Probe the relay before touching TUN. The probe is a full handshake:
	// ErrCredRejected tells the caller to register again instead of showing
	// "connected" to a 404. An unreachable relay is not an error: no network
	// yet, or one that blocks the VDS, heals like any outage, and the host
	// hears RelayDown meanwhile.
	firstHello.Store(false)
	health.newNetwork()
	wake := health.setHost(host)
	gen := health.generation()
	if err := probeRelay(cred); errors.Is(err, ErrCredRejected) {
		return err
	} else if err != nil {
		health.unreachableAtStart()
	} else {
		health.accepted()
		health.ok(gen)
	}

	mu.Lock()
	if s != nil {
		mu.Unlock()
		return fmt.Errorf("already running")
	}

	// handleTCP of a stopped tunnel may still be untracking.
	connsMu.Lock()
	activeConns = make(map[net.Conn]struct{})
	connsMu.Unlock()

	ep, err := fdbased.New(&fdbased.Options{
		FDs: []int{tunFd},
		MTU: 1500,
	})
	if err != nil {
		mu.Unlock()
		return fmt.Errorf("fdbased: %v", err)
	}

	ns, err := newStack(ep, cred)
	if err != nil {
		mu.Unlock()
		return err
	}

	// Only now take ownership of the fd: on any error above the caller still
	// owns and closes it, and an *os.File left behind would close the same
	// number again from its finalizer once Android reuses it.
	tunFile = os.NewFile(uintptr(tunFd), "tun")
	doh, dohCred = newDoHClient(cred), cred
	s = ns
	linkEP = ep
	proberStop = make(chan struct{})
	go health.prober(proberStop, wake, func() error { return probeRelay(cred) })
	// Only now: a 404 to Start's own probe is its error, not a report.
	if host != nil {
		credReport.Store(&credReporter{host: host, cred: cred})
	}
	mu.Unlock()
	picker.started(desyncFile)
	wifiASN.started()
	return nil
}

// probeRelay is a full handshake and nothing more. Its failures count as
// dials, as dialRelay's do, so a pocketed phone's outage still has its
// error kinds.
func probeRelay(cred []byte) error {
	c, _, err := relayHandshake(context.Background(), health.generation(), relayEP.Load(), cred)
	if err == nil {
		c.Close()
	}
	return err
}

// relayHandshake is TLS to the VDS and the upgrade, for app sessions and
// probes alike: the health record of a failed upgrade and the DialEvent
// are made here. gen and ep are the caller's, read together: a SetEndpoint
// meanwhile changes neither the address dialed nor whose event it is.
func relayHandshake(ctx context.Context, gen uint64, ep *relayTarget, cred []byte) (net.Conn, *bufio.Reader, error) {
	t0, net0 := time.Now(), wifiASN.now()
	c, stage, err := dialTLSStage(ctx, gen, ep.addr, ep.sni)
	if err == nil {
		stage = "upgrade"
		c.SetDeadline(time.Now().Add(handshakeTimeout))
		var br *bufio.Reader
		if br, err = upgrade(c, ep, cred); err == nil {
			dialEvent(gen, ep, stage, nil, t0, net0)
			return c, br, nil
		}
		c.Close()
		// TLS passing and the upgrade dying is an outage too (DPI after the
		// hello, relay down behind nginx). A refused credential is not.
		if errors.Is(err, ErrCredRejected) {
			credRejected(cred)
		} else {
			health.failed(gen, "upgrade", fmt.Sprintf("relay: upgrade failed: %v", err), err)
		}
	}
	dialEvent(gen, ep, stage, err, t0, net0)
	return nil, nil, err
}

// credReporter is the running tunnel's Host.CredRejected, told once.
type credReporter struct {
	host Host
	cred []byte
	told atomic.Bool
}

var credReport atomic.Pointer[credReporter]

// credRejected tells the host the relay refused cred. A handshake of a
// stopped tunnel with another credential must not use up the running
// one's report: the host would never hear of its own.
func credRejected(cred []byte) {
	r := credReport.Load()
	if r == nil || !bytes.Equal(r.cred, cred) || !r.told.CompareAndSwap(false, true) {
		return
	}
	log.Printf("relay: credential rejected, telling the host")
	go r.host.CredRejected(r.cred)
}

// dialBP: the share of handshakes the host hears of, in basis points.
var dialBP atomic.Int32

// SetDialEvents sets the share of relay handshakes reported by
// Host.DialEvent, in basis points: 10000 every one, 0 (or anything outside
// 0..10000) none. Remote Config's dial_event_bp.
func SetDialEvents(bp int) {
	if bp < 0 || bp > 10000 {
		bp = 0
	}
	dialBP.Store(int32(bp))
}

// dialEvent tells the host how a handshake went, if it was sampled. Not
// about the relay's reach: a refused credential (it answered), the caller
// giving up, a handshake that outlived its network or endpoint (health
// drops those too). The dice are Go's, so gomobile is not crossed for the
// handshakes left out. net0 is the network the handshake began on: its
// Wi-Fi's ASN goes along only if it is still the network.
func dialEvent(gen uint64, ep *relayTarget, stage string, err error, t0 time.Time, net0 string) {
	bp := int(dialBP.Load())
	h := protector
	if bp <= 0 || h == nil || ep.id == "" || gen == notCounted || errors.Is(err, ErrCredRejected) || errors.Is(err, context.Canceled) {
		return
	}
	if mrand.IntN(10000) >= bp || health.generation() != gen {
		return
	}
	go h.DialEvent(ep.id, dialResult(stage, err), time.Since(t0).Milliseconds(), wifiASN.of(net0))
}

// dialResult names a handshake's outcome for DialEvent: "ok", or the
// stage (connect, hello, upgrade) and why it failed in one word.
func dialResult(stage string, err error) string {
	if err == nil {
		return "ok"
	}
	var ne net.Error
	var st httpStatus
	switch {
	// handleTCP's 15 s context is shorter than a dial and a hello: its
	// deadline is the server's silence all the same.
	case errors.Is(err, context.DeadlineExceeded) || errors.As(err, &ne) && ne.Timeout():
		return stage + "_timeout"
	case stage == "connect" && errors.Is(err, syscall.ECONNREFUSED):
		return "connect_refused"
	// No network at all: kept apart, or a phone offline would blur the
	// endpoint's shares.
	case stage == "connect" && (errors.Is(err, syscall.ENETUNREACH) || errors.Is(err, syscall.EHOSTUNREACH)):
		return "connect_unreach"
	case stage != "connect" && (errors.Is(err, syscall.ECONNRESET) || errors.Is(err, io.EOF) || errors.Is(err, io.ErrUnexpectedEOF)):
		return stage + "_reset"
	case stage == "upgrade" && errors.As(err, &st):
		return "upgrade_http"
	}
	return stage + "_other"
}

func routeCacheSet(c *routeCache) {
	mu.Lock()
	rc = c
	mu.Unlock()
}

const nicID tcpip.NICID = 1

// newStack builds the netstack over ep and installs the TCP/UDP forwarders.
// Split from Start so tests can drive it with a channel endpoint.
func newStack(ep stack.LinkEndpoint, cred []byte) (*stack.Stack, error) {
	ns := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol},
	})

	if tcpErr := ns.CreateNIC(nicID, ep); tcpErr != nil {
		ns.Close()
		return nil, fmt.Errorf("create NIC: %v", tcpErr)
	}

	ns.SetRouteTable([]tcpip.Route{{
		Destination: header.IPv4EmptySubnet,
		NIC:         nicID,
	}})

	ns.SetPromiscuousMode(nicID, true)
	ns.SetSpoofing(nicID, true)

	tcpForwarder := tcp.NewForwarder(ns, 0, 256, func(r *tcp.ForwarderRequest) {
		id := r.ID()
		go handleTCP(r, id, cred)
	})
	ns.SetTransportProtocolHandler(tcp.ProtocolNumber, tcpForwarder.HandlePacket)

	udpForwarder := udp.NewForwarder(ns, func(r *udp.ForwarderRequest) bool {
		id := r.ID()
		if id.LocalPort != 53 || id.LocalAddress.As4() != [4]byte(fakeDNS) {
			return false
		}
		var wq waiter.Queue
		ep, err := r.CreateEndpoint(&wq)
		if err != nil {
			log.Printf("udp dns endpoint: %v", err)
			return true
		}
		go serveDNSUDP(gonet.NewUDPConn(&wq, ep))
		return true
	})
	ns.SetTransportProtocolHandler(udp.ProtocolNumber, udpForwarder.HandlePacket)

	return ns, nil
}

// NetworkChanged drops idle DoH connections: after a wifi<->LTE switch they
// are dead but would only fail after the client timeout.
func NetworkChanged() {
	health.newNetwork()
	mu.Lock()
	d := doh
	mu.Unlock()
	if d != nil {
		d.CloseIdleConnections()
	}
	DnsChanged()
}

// DnsChanged drops the DNS cache: answers of the old network's resolver may
// be local to it. The host calls it alone when only the default network or
// its resolvers changed, which says nothing about the relay's health.
func DnsChanged() {
	dnsCache.Clear()
	flushDirectFails()
}

// SetEndpoint points new relay sessions (apps, DoH, the prober) at another
// VDS; sessions already open stay where they are. The relay's health starts
// afresh: the prober tries the new one at once and the host hears a new
// RelayDown verdict. Callable any time: outside a running tunnel it only
// stores the endpoint, and the next Start replaces it with its own.
// suspect: the host moves on because the last one was down, so this one may
// be too; apps are refused until a probe gets through, instead of each
// waiting out a dial timeout.
func SetEndpoint(vpnAddr, sni, path, id string, suspect bool) error {
	if path == "" {
		return errors.New("no relay path")
	}
	// Before the health reset: a dial that reads the new generation must
	// also read the new endpoint.
	relayEP.Store(&relayTarget{vpnAddr, sni, path, id})
	health.newEndpoint(suspect)
	firstHello.Store(false)
	// A fresh client: lookups in flight would return their conns to the old
	// pool, and steady DNS traffic would keep reusing the old relay forever.
	mu.Lock()
	d := doh
	if d != nil && dohCred != nil {
		doh = newDoHClient(dohCred)
	}
	mu.Unlock()
	if d != nil {
		d.CloseIdleConnections()
	}
	return nil
}

// SetEndpointID relabels the current endpoint, nothing else: a list from
// Remote Config that only brought the label. SetEndpoint would reset the
// relay's health for the same address.
func SetEndpointID(id string) {
	for {
		old := relayEP.Load()
		if old == nil || old.id == id {
			return
		}
		ep := *old
		ep.id = id
		if relayEP.CompareAndSwap(old, &ep) {
			return
		}
	}
}

// NetworkLost cuts every relay connection: the network they were opened on
// is gone, so they would only fail after minutes of TCP retransmits while
// the app waits. Cutting them makes apps reconnect at once via the new
// network. The tunnel itself stays up. In-flight DoH lookups are among the
// cut connections; net/http retries them (Idempotency-Key).
func NetworkLost() {
	connsMu.Lock()
	conns := make([]net.Conn, 0, len(activeConns))
	for c := range activeConns {
		conns = append(conns, c)
	}
	connsMu.Unlock()
	for _, c := range conns {
		c.Close()
	}
	NetworkChanged()
}

func Stop() {
	credReport.Store(nil)
	health.stopped()
	flushDirectFails()
	picker.stopped()
	mu.Lock()
	if s == nil {
		mu.Unlock()
		return
	}
	ns := s
	s = nil
	if proberStop != nil {
		close(proberStop)
		proberStop = nil
	}
	tf := tunFile
	tunFile = nil
	le := linkEP
	linkEP = nil
	// Snapshot active connections.
	connsMu.Lock()
	conns := make([]net.Conn, 0, len(activeConns))
	for c := range activeConns {
		conns = append(conns, c)
	}
	activeConns = nil
	connsMu.Unlock()
	d := doh
	doh, dohCred = nil, nil
	mu.Unlock()

	if d != nil {
		d.CloseIdleConnections()
	}

	// Force-close every active connection. relay() will unblock immediately.
	for _, c := range conns {
		c.Close()
	}

	// Stack.Close leaves the NIC attached, and its reader asleep in ppoll
	// pins the TUN past close(): Android keeps the interface until a packet
	// wakes it. RemoveNIC detaches the endpoint and waits for the reader,
	// but under the stack's lock; on one CPU the reader delivers packets
	// itself and may wait for that lock (a route for an ICMP reply). So
	// detach first, outside it: RemoveNIC's own Attach(nil) is then a no-op.
	if le != nil {
		le.Attach(nil)
	}
	ns.RemoveNIC(nicID)
	ns.Close()

	if tf != nil {
		tf.Close()
	}
}

func trackConn(c net.Conn) bool {
	connsMu.Lock()
	defer connsMu.Unlock()
	if activeConns == nil {
		return false
	}
	activeConns[c] = struct{}{}
	return true
}

func untrackConn(c net.Conn) {
	connsMu.Lock()
	defer connsMu.Unlock()
	if activeConns == nil {
		return
	}
	delete(activeConns, c)
}

func handleTCP(r *tcp.ForwarderRequest, id stack.TransportEndpointID, cred []byte) {
	defer guard("handleTCP")
	// Only port 53 is served on the fake resolver. Android's opportunistic
	// Private DNS probes DoT (853) on it; answer RST here instead of hauling
	// a doomed session to the relay, and let the system fall back at once.
	if id.LocalAddress.As4() == [4]byte(fakeDNS) && id.LocalPort != 53 {
		r.Complete(true)
		return
	}
	addrBytes := id.LocalAddress.As4()
	dstIP := net.IP(addrBytes[:])
	dstPort := id.LocalPort
	ip := dstIP.String()
	if dstPort == 443 && directOn.Load() && picker.deadNow(ip) {
		if more, ok := refusedLog.allow(ip, time.Now()); ok {
			log.Printf("sni desync: %s dead, connection refused%s", ip, more)
		}
		// The player never waits on the check: it gets the refusal now. A
		// check that cannot happen either way does not take the turn.
		relayOK := !health.down() && !overQuota()
		if st, _ := picker.directProbe(); st != nil || relayOK {
			if gen, ok := picker.recheckDue(ip, relayOK); ok {
				go recheckDead(gen, health.generation(), ip, dstPort, cred)
			}
		}
		r.Complete(true)
		return
	}

	var wq waiter.Queue
	ep, tcpErr := r.CreateEndpoint(&wq)
	if tcpErr != nil {
		r.Complete(true)
		return
	}
	r.Complete(false)

	conn := gonet.NewTCPConn(&wq, ep)
	defer conn.Close()

	if !trackConn(conn) {
		return
	}
	defer untrackConn(conn)

	if dstPort == 53 && dstIP.Equal(fakeDNS) {
		serveDNSTCP(conn)
		return
	}

	// Routing by name: the site from the ClientHello decides. Ours (or no
	// name at all) → relay; anyone else on a shared CDN address → direct.
	// The peeked bytes are forwarded as they were.
	t0 := time.Now()
	first := peekClientHello(conn)
	name := parseSNI(first)
	direct := name != "" && !relayByName(name) && !slices.Contains(relayAlways, ip)
	if name == "" {
		name = "-"
	}
	var out net.Conn
	var err error
	// The relay's network and endpoint as of this session: the dead check
	// must not blame the address for a switch of either. Before the direct
	// try: a relay leg may race it.
	hgen := health.generation()
	// YouTube may get through without the relay, see desync.go.
	if !direct && desyncByName(name) {
		var done bool
		if first, out, err, done = tryDesync(conn, first, name, dstIP, dstPort, t0, cred); done {
			return
		}
		// Turned dead while this one tried direct, or by its failure: direct
		// only, the relay does not reach it.
		if picker.deadNow(ip) {
			if out != nil {
				out.Close()
			}
			return
		}
	}

	if out == nil && err == nil {
		ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
		if direct {
			out, err = dialDirect(ctx, "tcp", fmt.Sprintf("%s:%d", dstIP, dstPort))
			if err == nil {
				out = &trackedConn{Conn: out}
				if !trackConn(out) {
					out.Close()
					err = errors.New("stopped")
				}
			}
		} else {
			out, err = dialRelay(ctx, cred, dstIP, dstPort)
			site := name
			if site == "-" {
				site = fmt.Sprintf("%s:%d", dstIP, dstPort)
			}
			busyLog.note(site, err)
		}
		cancel()
	}
	if err != nil {
		// During an outage or over the quota, the relay's own lines tell the story.
		if direct || !health.down() && !errors.Is(err, errQuota) {
			log.Printf("sni %s → %s:%d %s: %v", name, dstIP, dstPort, way(direct), err)
		}
		return
	}
	defer out.Close()
	// Relayed sessions are the norm and too many to log; direct ones say
	// which foreign sites share our subnets.
	if direct {
		log.Printf("sni %s → %s:%d direct", name, dstIP, dstPort)
	}
	// Only a video cache node: a shared Google front (redirector, the API)
	// must never be refused.
	lower := strings.ToLower(name)
	video := !direct && directOn.Load() && strings.HasSuffix(lower, ".googlevideo.com") && strings.Contains(lower, "---sn-")

	if len(first) > 0 {
		out.SetWriteDeadline(time.Now().Add(handshakeTimeout))
		if _, err := out.Write(first); err != nil {
			return
		}
		out.SetWriteDeadline(time.Time{})
	}
	if video {
		wc := &watchConn{Conn: out, start: time.Now()}
		if verbose.Load() {
			defer wc.logDone(name, dstIP)
		}
		defer videoConns.add(ip, conn, wc)()
		// Whether the address is silent is asked only now: a relay leg that
		// raced the direct try took the session before its verdict. The
		// picker's network must still be this session's: a new key (an ASN
		// found) comes without NetworkLost.
		gen0, _ := picker.silentNow(ip)
		check := func() {
			defer guard("dead check")
			if gen, silent := picker.silentNow(ip); silent && gen == gen0 && wc.first.Load() == 0 {
				checkDead(gen, hgen, ip, wc.start, cred, wc.relayEnd.Load())
			}
		}
		t := time.AfterFunc(deadWait, check)
		// Ended by the relay's side before deadWait, nothing back: the
		// node's reset passed on, or the VDS could not reach it.
		defer func() {
			if t.Stop() && wc.relayEnd.Load() {
				go check()
			}
		}()
		out = wc
	}
	relay(conn, out)
}

// videoConns: relayed googlevideo sessions to cache nodes, so that all of
// an address's go at once when it turns dead.
var videoConns = connsByAddr{m: map[string]map[net.Conn]net.Conn{}}

type connsByAddr struct {
	mu sync.Mutex
	m  map[string]map[net.Conn]net.Conn // ip → app side → relay side
	// ip → first byte of its latest closed session that got one. A player
	// opens a burst to a node; one may answer and close before the rest's
	// deadWait runs out, and its answer must still count.
	last map[string]time.Time
}

func (c *connsByAddr) add(ip string, app, out net.Conn) (remove func()) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.m[ip] == nil {
		c.m[ip] = map[net.Conn]net.Conn{}
	}
	c.m[ip][app] = out
	return func() {
		c.mu.Lock()
		defer c.mu.Unlock()
		delete(c.m[ip], app)
		if len(c.m[ip]) == 0 {
			delete(c.m, ip)
		}
		if wc, ok := out.(*watchConn); ok {
			if f := wc.first.Load(); f > 0 {
				c.keepAnswerLocked(ip, wc.start.Add(time.Duration(f)))
			}
		}
	}
}

// keepAnswerLocked: a check's since is a silent session's start, about
// deadWait before it fires; the check may then wait on a relay probe. An
// answer older than answerKept can no longer clear one, so it is dropped.
func (c *connsByAddr) keepAnswerLocked(ip string, at time.Time) {
	if c.last == nil {
		c.last = map[string]time.Time{}
	}
	old := time.Now().Add(-answerKept)
	for k, t := range c.last {
		if t.Before(old) {
			delete(c.last, k)
		}
	}
	if at.After(c.last[ip]) && !at.Before(old) {
		c.last[ip] = at
	}
}

// answered: a session to ip got its first byte after since, or up to
// deadWait before it, the node is alive and this one's silence is the
// path's. A player's sessions to a node overlap: one may get its bytes just
// before another starts and stalls. Closed sessions count too.
func (c *connsByAddr) answered(ip string, since time.Time) bool {
	since = since.Add(-deadWait)
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.last[ip].After(since) {
		return true
	}
	for _, out := range c.m[ip] {
		if wc, ok := out.(*watchConn); ok {
			if f := wc.first.Load(); f > 0 && wc.start.Add(time.Duration(f)).After(since) {
				return true
			}
		}
	}
	return false
}

func (c *connsByAddr) close(ip string) {
	c.mu.Lock()
	conns := maps.Clone(c.m[ip])
	c.mu.Unlock()
	for app, out := range conns {
		app.Close()
		out.Close()
	}
}

// deadChecks: addresses being judged, one check at a time for the burst
// of sessions a player opens to one node.
var deadChecks sync.Map

// checkDead: a watched relayed session got nothing back in deadWait, or
// eof: its relay side ended it with nothing back. The address is to blame
// (see relayNoAnswer) only if the VDS answers meanwhile: to another
// session since this one's hello, or to a probe of its own. A relay in
// trouble says nothing about the address.
func checkDead(gen, hgen uint64, ip string, since time.Time, cred []byte, eof bool) {
	if picker.deadNow(ip) {
		videoConns.close(ip)
		return
	}
	// Nothing to blame it for: no probe of the VDS.
	if eof && !picker.helloNow(ip) {
		return
	}
	if _, busy := deadChecks.LoadOrStore(ip, true); busy {
		return
	}
	defer deadChecks.Delete(ip)
	if health.down() || overQuota() {
		return
	}
	if relayAlive.Load() <= since.UnixNano() && probeRelay(cred) != nil {
		return
	}
	if health.generation() != hgen || videoConns.answered(ip, since) {
		return
	}
	if picker.relayNoAnswer(gen, ip, eof) {
		videoConns.close(ip)
	}
}

// recheckDead: a dead address the player asked for again, probed both
// ways at once: directly under the current strategy, and through the
// relay. Any answer means it is alive. Silence extends the mark only if
// both probes went out and the VDS answered others meanwhile.
func recheckDead(gen, hgen uint64, ip string, port uint16, cred []byte) {
	defer guard("dead recheck")
	var direct chan bool
	if st, sgen := picker.directProbe(); st != nil && sgen == gen {
		direct = make(chan bool, 1)
		go func() {
			defer guard("dead recheck direct")
			alive := probeDirect(ip, port, st)
			// The relay's probe may take a while yet.
			if alive {
				picker.recheckDone(gen, ip, true, false)
			}
			direct <- alive
		}()
	}
	relay, silent := recheckRelay(hgen, ip, port, cred)
	// Only a relay that cannot take the next turn gives this one back: a
	// failure health does not count (a rejected credential) would bring a
	// handshake to the VDS on every refused SYN.
	if !relay && !silent && (health.down() || overQuota() || health.generation() != hgen) {
		picker.recheckNoRelay(gen, ip)
	}
	if d := direct != nil && <-direct; !d && (relay || silent && direct != nil) {
		picker.recheckDone(gen, ip, false, relay)
	}
}

// recheckRelay: one hello to ip through the relay; any byte back within
// deadWait means it is alive. silent: nothing back, with the VDS answering
// others meanwhile.
func recheckRelay(hgen uint64, ip string, port uint16, cred []byte) (alive, silent bool) {
	if health.down() || overQuota() {
		return false, false
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	out, err := dialRelay(ctx, cred, net.ParseIP(ip).To4(), port)
	cancel()
	if err != nil {
		return false, false
	}
	defer out.Close()
	wc := &watchConn{Conn: out, start: time.Now()}
	wc.SetDeadline(time.Now().Add(deadWait))
	tls.Client(wc, &tls.Config{ServerName: probeName, InsecureSkipVerify: true}).Handshake()
	if health.generation() != hgen {
		return false, false
	}
	alive = wc.first.Load() > 0
	return alive, !alive && relayAlive.Load() > wc.start.UnixNano()
}

var refusedLog = throttle{every: time.Minute}

// watchConn: a relayed googlevideo session, for the dead-address check and
// the debug log.
type watchConn struct {
	net.Conn
	start    time.Time
	first    atomic.Int64 // since start, of the first byte back; 0 before it
	down, up atomic.Int64
	appEnd   atomic.Bool // the app finished sending
	relayEnd atomic.Bool // the relay's side ended first, not by our Close
}

func (c *watchConn) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	if n > 0 {
		c.first.CompareAndSwap(0, int64(time.Since(c.start)))
		c.down.Add(int64(n))
	}
	if err != nil && !errors.Is(err, net.ErrClosed) && !c.appEnd.Load() {
		c.relayEnd.Store(true)
	}
	return n, err
}

func (c *watchConn) Write(p []byte) (int, error) {
	n, err := c.Conn.Write(p)
	c.up.Add(int64(n))
	return n, err
}

func (c *watchConn) logDone(name string, ip net.IP) {
	first := "no byte back"
	if f := c.first.Load(); f > 0 {
		first = "first byte after " + time.Duration(f).Round(time.Millisecond).String()
	}
	log.Printf("sni %s → %s relay done: %s, down %d KB, up %d KB in %s",
		name, ip, first, c.down.Load()/1024, c.up.Load()/1024, time.Since(c.start).Round(100*time.Millisecond))
}

func (c *watchConn) CloseWrite() error {
	c.appEnd.Store(true)
	if hc, ok := c.Conn.(interface{ CloseWrite() error }); ok {
		return hc.CloseWrite()
	}
	return nil
}

func way(direct bool) string {
	if direct {
		return "direct"
	}
	return "relay"
}

// dialRelay opens a TLS session to the VDS, does the upgrade handshake and
// sends the 7-byte header. The returned conn is tracked so Stop() can
// force-close it.
func dialRelay(ctx context.Context, cred []byte, dstIP net.IP, dstPort uint16) (net.Conn, error) {
	if overQuota() {
		return nil, errQuota
	}
	if err := health.allow(); err != nil {
		return nil, err
	}
	gen := health.generation()
	rawConn, br, err := relayHandshake(ctx, gen, relayEP.Load(), cred)
	if err != nil {
		return nil, err
	}
	health.accepted()
	health.ok(gen)
	rawConn.SetDeadline(time.Time{})
	c := &trackedConn{Conn: &bufConn{rawConn, br}}
	if !trackConn(c) {
		rawConn.Close()
		return nil, fmt.Errorf("stopped")
	}

	var hdr [7]byte
	hdr[0] = 0x01
	copy(hdr[1:5], dstIP.To4())
	binary.BigEndian.PutUint16(hdr[5:7], dstPort)

	c.SetWriteDeadline(time.Now().Add(handshakeTimeout))
	if _, err := c.Write(hdr[:]); err != nil {
		c.Close()
		return nil, err
	}
	c.SetWriteDeadline(time.Time{})
	return c, nil
}

// relayRootCAs is nil in production (system roots); tests inject their own.
var relayRootCAs *x509.CertPool

// TrustCA makes the relay's TLS verify against this PEM CA alone, for a
// test relay on the host: Go on Android reads the system store only, never
// a user-installed CA. Empty restores the system roots.
func TrustCA(pemCA string) error {
	if pemCA == "" {
		relayRootCAs = nil
		return nil
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM([]byte(pemCA)) {
		return errors.New("trust ca: no certificate in pem")
	}
	relayRootCAs = pool
	return nil
}

// Chrome 120, not HelloChrome_Auto: the current hello carries an ML-KEM key
// share (~1.8 KB, two TCP segments) and on the user's phone most of those
// never got an answer, on Wi-Fi and LTE alike, while the one-segment hello
// passed 60/60. Still a Chrome fingerprint, just an older one.
var chromeHello = utls.HelloChrome_120

// notCounted as dialTLS's gen: health ignores the dial.
const notCounted = ^uint64(0)

var (
	handshakeTimeout = 10 * time.Second
	// Reset by Start; the first handshake after it logs its details once.
	firstHello atomic.Bool
)

// dialTLS connects to the VDS with a Chrome ClientHello (uTLS): Go's own
// hello is a fingerprint of its own. The tunnelled DoH TLS is not affected.
// Chrome offers h2; our HTTP is 1.1 only, so an h2 pick is an error.
// Every failure is logged with its timing: there is no fallback, the log
// is how a broken hello gets noticed. gen is the caller's, read before it
// picked addr: a failure on the endpoint SetEndpoint just replaced must not
// count against the new one.
func dialTLS(ctx context.Context, gen uint64, addr, sni string) (net.Conn, error) {
	c, _, err := dialTLSStage(ctx, gen, addr, sni)
	return c, err
}

// dialTLSStage is dialTLS that also names the stage a failure came at:
// "connect" or "hello".
func dialTLSStage(ctx context.Context, gen uint64, addr, sni string) (net.Conn, string, error) {
	t0 := time.Now()
	// Idle above the relay's 2 min idle close: a live session ends before
	// the first probe, a dead path (no onLost) still breaks after ~195 s.
	raw, err := (&net.Dialer{Timeout: handshakeTimeout, KeepAliveConfig: net.KeepAliveConfig{
		Enable: true, Idle: 150 * time.Second, Interval: 15 * time.Second, Count: 3,
	}}).DialContext(ctx, "tcp", addr)
	if err != nil {
		health.failed(gen, "connect", fmt.Sprintf("tls: connect %s failed after %s: %v", addr, time.Since(t0).Round(time.Millisecond), err), err)
		return nil, "connect", err
	}
	uc := utls.UClient(raw, &utls.Config{ServerName: sni, RootCAs: relayRootCAs}, chromeHello)
	// The dialer timeout ends at connect; without this a server that never
	// answers the hello hangs us until the kernel gives up (minutes).
	raw.SetDeadline(time.Now().Add(handshakeTimeout))
	if err := uc.HandshakeContext(ctx); err != nil {
		raw.Close()
		health.failed(gen, "hello", fmt.Sprintf("tls: chrome hello to %s failed after %s: %v", sni, time.Since(t0).Round(time.Millisecond), err), err)
		return nil, "hello", err
	}
	raw.SetDeadline(time.Time{})
	st := uc.ConnectionState()
	if st.NegotiatedProtocol == "h2" {
		uc.Close()
		log.Printf("tls: %s picked h2, cannot speak it", sni)
		return nil, "hello", errors.New("server picked h2")
	}
	if firstHello.CompareAndSwap(false, true) {
		log.Printf("tls: chrome hello to %s ok in %s (tls 0x%04x, alpn %q)", sni, time.Since(t0).Round(time.Millisecond), st.Version, st.NegotiatedProtocol)
	}
	return uc, "", nil
}

type trackedConn struct {
	net.Conn
	once sync.Once
}

func (c *trackedConn) Close() error {
	c.once.Do(func() { untrackConn(c) })
	return c.Conn.Close()
}

func (c *trackedConn) CloseWrite() error {
	if hc, ok := c.Conn.(interface{ CloseWrite() error }); ok {
		return hc.CloseWrite()
	}
	return nil
}

func relay(a, b net.Conn) {
	var wg sync.WaitGroup
	wg.Add(2)

	cp := func(dst, src net.Conn) {
		defer wg.Done()
		defer guard("relay")
		io.Copy(dst, src)
		if hc, ok := dst.(interface{ CloseWrite() error }); ok {
			hc.CloseWrite()
		}
	}

	go cp(a, b)
	go cp(b, a)
	wg.Wait()
}
