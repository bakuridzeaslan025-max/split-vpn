package main

import (
	"bufio"
	"bytes"
	"crypto/ed25519"
	"crypto/x509"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"io"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"
)

// credLife is how long a freshly minted credential lives.
func credLife(cred []byte) time.Duration {
	return time.Until(time.Unix(int64(binary.BigEndian.Uint32(cred[9:13])), 0))
}

// installIssuer makes this relay both issuer and verifier for the test.
func installIssuer(t *testing.T) {
	t.Helper()
	pub, priv, _ := ed25519.GenerateKey(nil)
	op, oi := credPub, issuerPriv
	credPub, issuerPriv = pub, priv
	t.Cleanup(func() { credPub, issuerPriv = op, oi })
}

func TestCredential_RoundTripExpiryAndTamper(t *testing.T) {
	installIssuer(t)
	now := time.Unix(1_800_000_000, 0)
	cred := issueCred(kindIntegrity, now.Add(time.Hour))
	if len(cred) != credSize {
		t.Fatalf("cred size %d", len(cred))
	}
	dev, err := verifyCred(cred, now)
	if err != nil || dev == "" {
		t.Fatalf("verify: %v dev=%q", err, dev)
	}
	if _, err := verifyCred(cred, now.Add(2*time.Hour)); err == nil {
		t.Fatal("expired credential accepted")
	}
	bad := bytes.Clone(cred)
	bad[5] ^= 1
	if _, err := verifyCred(bad, now); err == nil {
		t.Fatal("tampered credential accepted")
	}
	if _, err := verifyCred(cred[:10], now); err == nil {
		t.Fatal("short credential accepted")
	}
}

func TestCredential_Revoked(t *testing.T) {
	installIssuer(t)
	now := time.Now()
	cred := issueCred(kindInvite, now.Add(time.Hour))
	dev, _ := verifyCred(cred, now)
	f := filepath.Join(t.TempDir(), "revoked")
	os.WriteFile(f, []byte("deadbeef\n"+dev+"\n"), 0o600)
	old := revokedFile
	revokedFile = f
	t.Cleanup(func() { revokedFile = old })
	if _, err := verifyCred(cred, now); err == nil {
		t.Fatal("revoked credential accepted")
	}
}

func TestRelay_CredentialSession(t *testing.T) {
	installIssuer(t)
	relay := startRelay(t)
	ip, port := startEcho(t)
	cred := issueCred(kindIntegrity, time.Now().Add(time.Hour))
	if got := dialAndSend(t, relay, preamble(cred, typeTCP, ip, port), []byte("hi")); string(got) != "hi" {
		t.Fatalf("got %q", got)
	}
	expired := issueCred(kindIntegrity, time.Now().Add(-time.Minute))
	if got := dialAndSend(t, relay, preamble(expired, typeTCP, ip, port), []byte("hi")); len(got) != 0 {
		t.Fatalf("expired cred relayed: %q", got)
	}
}

func TestRelay_PerDeviceLimit(t *testing.T) {
	installIssuer(t)
	withLimits(t, 100, 100, false)
	od := maxConnsPerDevice
	maxConnsPerDevice = 1
	t.Cleanup(func() { maxConnsPerDevice = od })
	relay := startRelay(t)
	ip, port := startEcho(t)
	a := issueCred(kindIntegrity, time.Now().Add(time.Hour))
	b := issueCred(kindIntegrity, time.Now().Add(time.Hour))
	holdConn(t, relay, preamble(a, typeTCP, ip, port))
	if got := dialAndSend(t, relay, preamble(a, typeTCP, ip, port), []byte("x")); len(got) != 0 {
		t.Fatalf("second session of the same device relayed: %q", got)
	}
	// Not the 404 of a bad credential: the client would drop a good one.
	if raw := rawReply(t, relay, upgradeReq(a)); !strings.HasPrefix(raw, "HTTP/1.1 503 Service Temporarily Unavailable\r\nServer: nginx\r\n") {
		t.Fatalf("over the limit: %q", raw)
	}
	holdConn(t, relay, preamble(b, typeTCP, ip, port))
}

// register posts a proof and returns (status, credential). A refusal must be
// byte for byte the 404 a stranger's GET gets; it comes back as statusRejected.
func register(t *testing.T, relayAddr string, kind byte, proof []byte) (byte, []byte) {
	t.Helper()
	body := append([]byte{kind}, proof...)
	raw := rawReply(t, relayAddr, "POST /s/x HTTP/1.1\r\nHost: site\r\nContent-Length: "+
		strconv.Itoa(len(body))+"\r\n\r\n"+string(body))
	if strings.HasPrefix(raw, "HTTP/1.1 404") {
		if probe := rawReply(t, relayAddr, "GET / HTTP/1.1\r\nHost: site\r\n\r\n"); raw != probe {
			t.Fatalf("refusal differs from a probe's 404:\n%q\n%q", raw, probe)
		}
		return statusRejected, nil
	}
	res, err := http.ReadResponse(bufio.NewReader(strings.NewReader(raw)), nil)
	if err != nil {
		return statusClosed, nil
	}
	b, _ := io.ReadAll(res.Body)
	if res.StatusCode != 200 || len(b) < 2 {
		return statusClosed, nil
	}
	if b[0] != statusOK {
		return b[0], nil
	}
	return b[0], b[2 : 2+int(b[1])]
}

func TestRegister_InviteOnceThenCredentialWorks(t *testing.T) {
	installIssuer(t)
	f := filepath.Join(t.TempDir(), "invites")
	os.WriteFile(f, []byte("alpha\nbravo\n"), 0o600)
	old := invitesFile
	invitesFile = f
	t.Cleanup(func() { invitesFile = old })
	relay := startRelay(t)
	ip, port := startEcho(t)

	st, cred := register(t, relay, kindInvite, []byte("bravo"))
	if st != statusOK || len(cred) != credSize {
		t.Fatalf("status %d cred %d", st, len(cred))
	}
	if d := credLife(cred); d < 29*24*time.Hour || d > credTTLInvite {
		t.Fatalf("invite credential lives %v, want 30 days", d)
	}
	if got := dialAndSend(t, relay, preamble(cred, typeTCP, ip, port), []byte("hi")); string(got) != "hi" {
		t.Fatalf("got %q", got)
	}
	if st, _ := register(t, relay, kindInvite, []byte("bravo")); st != statusRejected {
		t.Fatalf("reused invite: status %d", st)
	}
	if st, _ := register(t, relay, kindInvite, []byte("nope")); st != statusRejected {
		t.Fatalf("unknown invite: status %d", st)
	}
	left, _ := os.ReadFile(f)
	if string(left) != "alpha\n" {
		t.Fatalf("invites file: %q", left)
	}
}

func TestRegister_NotIssuer(t *testing.T) {
	installIssuer(t)
	issuerPriv = nil
	relay := startRelay(t)
	if st, _ := register(t, relay, kindInvite, []byte("x")); st != statusRejected {
		t.Fatalf("status %d", st)
	}
}

type fakeVerifier struct{ ok bool }

func (f fakeVerifier) Verify(token []byte, nonce []byte) error {
	if !f.ok {
		return errVerdict
	}
	return nil
}

func TestRegister_IntegrityViaVerifier(t *testing.T) {
	installIssuer(t)
	old := integrity
	t.Cleanup(func() { integrity = old })
	relay := startRelay(t)
	proof := append(bytes.Repeat([]byte{7}, nonceSize), []byte("token")...)

	integrity = fakeVerifier{ok: true}
	st, cred := register(t, relay, kindIntegrity, proof)
	if st != statusOK || len(cred) != credSize {
		t.Fatalf("status %d cred %d", st, len(cred))
	}
	if d := credLife(cred); d < 6*24*time.Hour || d > credTTL {
		t.Fatalf("integrity credential lives %v, want 7 days", d)
	}
	integrity = fakeVerifier{ok: false}
	if st, _ := register(t, relay, kindIntegrity, proof); st != statusRejected {
		t.Fatalf("bad verdict: status %d", st)
	}
	integrity = nil
	if st, _ := register(t, relay, kindIntegrity, proof); st != statusRejected {
		t.Fatalf("no verifier: status %d", st)
	}
}

// Play Integrity decode against fake Google endpoints.
func TestPlayIntegrity_Verdicts(t *testing.T) {
	nonce := bytes.Repeat([]byte{1}, nonceSize)
	nonceB64 := "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE" // base64url(nonce), no padding
	var verdict string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/token":
			w.Write([]byte(`{"access_token":"at","expires_in":3600}`))
		case "/v1/org.duckdns.splitvpn:decodeIntegrityToken":
			if r.Header.Get("Authorization") != "Bearer at" {
				w.WriteHeader(401)
				return
			}
			w.Write([]byte(verdict))
		default:
			w.WriteHeader(404)
		}
	}))
	t.Cleanup(srv.Close)

	cert := bytes.Repeat([]byte{0xfb, 0xff, 0xbf}, 11)[:32] // base64 differs per alphabet: "+/" vs "-_"
	v := &playIntegrity{
		pkg:      "org.duckdns.splitvpn",
		cert:     cert,
		tokenURL: srv.URL + "/token",
		apiBase:  srv.URL + "/v1/",
		saEmail:  "sa@test",
		saKey:    testRSAKey(t),
		now:      func() time.Time { return time.UnixMilli(1_700_000_000_000) },
	}
	good := `{"tokenPayloadExternal":{"requestDetails":{"requestPackageName":"org.duckdns.splitvpn","nonce":"` + nonceB64 + `","timestampMillis":"1699999990000"},"appIntegrity":{"appRecognitionVerdict":"PLAY_RECOGNIZED"},"deviceIntegrity":{"deviceRecognitionVerdict":["MEETS_DEVICE_INTEGRITY"]}}}`
	withCert := func(body, verdict, digest string) string {
		return replace(body, `"PLAY_RECOGNIZED"}`, `"`+verdict+`","packageName":"org.duckdns.splitvpn","certificateSha256Digest":["junk!","`+digest+`"]}`)
	}
	noField := replace(good, "PLAY_RECOGNIZED", "UNRECOGNIZED_VERSION")
	ours := base64.StdEncoding.EncodeToString(cert)
	other := base64.StdEncoding.EncodeToString(bytes.Repeat([]byte{9}, 32))
	cases := map[string]struct {
		body string
		ok   bool
	}{
		"good":                            {good, true},
		"good with cert":                  {withCert(good, "PLAY_RECOGNIZED", other), true},
		"unrecognized no digest field":    {noField, false},
		"unrecognized no digest our pkg":  {replace(noField, `"UNRECOGNIZED_VERSION"}`, `"UNRECOGNIZED_VERSION","packageName":"org.duckdns.splitvpn"}`), false},
		"unrecognized our cert other pkg": {replace(withCert(good, "UNRECOGNIZED_VERSION", ours), `"packageName":"org.duckdns.splitvpn"`, `"packageName":"evil.app"`), false},
		"unrecognized our cert no pkg":    {replace(withCert(good, "UNRECOGNIZED_VERSION", ours), `"packageName":"org.duckdns.splitvpn",`, ``), false},
		"unrecognized our cert":           {withCert(good, "UNRECOGNIZED_VERSION", ours), true},
		"unrecognized our cert url":       {withCert(good, "UNRECOGNIZED_VERSION", base64.RawURLEncoding.EncodeToString(cert)), true},
		"unrecognized other cert":         {withCert(good, "UNRECOGNIZED_VERSION", other), false},
		"unrecognized cert no device":     {withCert(replace(good, `["MEETS_DEVICE_INTEGRITY"]`, `["MEETS_BASIC_INTEGRITY"]`), "UNRECOGNIZED_VERSION", ours), false},
		"unevaluated our cert":            {withCert(good, "UNEVALUATED", ours), false},
		"no device":                       {replace(good, `["MEETS_DEVICE_INTEGRITY"]`, `[]`), false},
		"wrong package":                   {replace(good, "org.duckdns.splitvpn\",\"nonce", "evil.app\",\"nonce"), false},
		"wrong nonce":                     {replace(good, nonceB64, "AAAA"), false},
		"stale":                           {replace(good, "1699999990000", "1699990000000"), false},
	}
	for name, c := range cases {
		verdict = c.body
		err := v.Verify([]byte("tok"), nonce)
		if (err == nil) != c.ok {
			t.Errorf("%s: err=%v want ok=%v", name, err, c.ok)
		}
	}

	v.cert = nil
	verdict = withCert(good, "UNRECOGNIZED_VERSION", ours)
	if err := v.Verify([]byte("tok"), nonce); err == nil {
		t.Error("cert check off: UNRECOGNIZED_VERSION passed")
	}
}

func replace(s, old, new string) string {
	return string(bytes.Replace([]byte(s), []byte(old), []byte(new), 1))
}

func TestKeygenOutputParses(t *testing.T) {
	priv, pub := keygen()
	p, _ := hex.DecodeString(priv)
	q, _ := hex.DecodeString(pub)
	if len(p) != ed25519.SeedSize || len(q) != ed25519.PublicKeySize {
		t.Fatalf("seed %d pub %d", len(p), len(q))
	}
	if !bytes.Equal(ed25519.NewKeyFromSeed(p).Public().(ed25519.PublicKey), q) {
		t.Fatal("pub does not match seed")
	}
}

func TestPlayIntegrity_BadServiceAccount(t *testing.T) {
	for name, sa := range map[string]string{
		"not json": "{",
		"no key":   `{"client_email":"a@b"}`,
		"bad pem":  `{"client_email":"a@b","private_key":"-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----\n"}`,
	} {
		if _, err := newPlayIntegrity("pkg", "", sa); err == nil {
			t.Errorf("%s: no error", name)
		}
	}
	if _, err := newPlayIntegrity("pkg", "4cf035", `{}`); err == nil {
		t.Error("short cert: no error")
	}
	der, _ := x509.MarshalPKCS8PrivateKey(testRSAKey(t))
	sa, _ := json.Marshal(map[string]string{"client_email": "a@b",
		"private_key": string(pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der}))})
	keytool := "4C:F0:35:D2:F0:9D:AB:9F:17:81:D6:E5:AF:59:3B:7D:5E:F5:9D:EA:15:B4:5A:DF:E4:A5:96:02:7F:D2:F8:C4"
	for _, in := range []string{keytool, strings.ReplaceAll(keytool, ":", " "), "4cf035d2f09dab9f1781d6e5af593b7d5ef59dea15b45adfe4a596027fd2f8c4"} {
		p, err := newPlayIntegrity("pkg", in, string(sa))
		if err != nil || hex.EncodeToString(p.cert) != "4cf035d2f09dab9f1781d6e5af593b7d5ef59dea15b45adfe4a596027fd2f8c4" {
			t.Errorf("cert %q: err=%v", in, err)
		}
	}
}
