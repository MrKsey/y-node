// Package yggnode exposes the Yggdrasil node to Android through gomobile.
//
// The node runs entirely in userspace: the IPv6 packets are exchanged with the
// Android VpnService file descriptor by the Kotlin side, so no root and no
// system TUN device are needed.
package yggnode

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/url"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/yggdrasil-network/yggdrasil-go/src/address"
	"github.com/yggdrasil-network/yggdrasil-go/src/config"
	"github.com/yggdrasil-network/yggdrasil-go/src/core"
	"github.com/yggdrasil-network/yggdrasil-go/src/ipv6rwc"
	"github.com/yggdrasil-network/yggdrasil-go/src/version"

	iwn "github.com/Arceliar/ironwood/network"
)

// Logger receives the log lines produced by the node. Android passes an
// implementation that appends them to the connection log.
type Logger interface {
	Log(level string, message string)
}

// yggRange is the whole Yggdrasil address space. Peer links pointing into it are
// refused: on Android a peering URI inside the tunnel would route the peering
// traffic through the tunnel itself.
var yggRange = net.IPNet{IP: net.ParseIP("200::"), Mask: net.CIDRMask(7, 128)}

// maxPeerURILength keeps a malformed URI from reaching the parser.
const maxPeerURILength = 512

// yggVersion is the Yggdrasil core that this library is built against.
const yggVersion = "0.5.16"

// ---------------------------------------------------------------------------
// Logging
// ---------------------------------------------------------------------------

// goLogger implements core.Logger and forwards every level to the Android
// logger. Debug lines carry the dial errors of the peer links, which is the
// only way to see why a peer did not come up; trace lines are dropped.
type goLogger struct {
	mu  sync.RWMutex
	out Logger
}

func (g *goLogger) setTarget(l Logger) {
	g.mu.Lock()
	g.out = l
	g.mu.Unlock()
}

func (g *goLogger) emit(level, format string, args ...any) {
	g.mu.RLock()
	out := g.out
	g.mu.RUnlock()
	if out == nil {
		return
	}
	msg := format
	if len(args) > 0 {
		msg = fmt.Sprintf(format, args...)
	}
	msg = strings.TrimRight(msg, "\n")
	if msg == "" {
		return
	}
	// A link that this app closes on purpose makes the core report the canceled
	// read of its own socket. The line repeats the restart message and says
	// nothing about the network, so it is dropped instead of teaching the user
	// to ignore the log.
	if strings.Contains(msg, "failed to get reader: context canceled") {
		return
	}
	out.Log(level, msg)
}

func (g *goLogger) Printf(f string, a ...any) { g.emit("info", f, a...) }
func (g *goLogger) Println(a ...any)          { g.emit("info", "%s", fmt.Sprint(a...)) }
func (g *goLogger) Infof(f string, a ...any)  { g.emit("info", f, a...) }
func (g *goLogger) Infoln(a ...any)           { g.emit("info", "%s", fmt.Sprint(a...)) }
func (g *goLogger) Warnf(f string, a ...any)  { g.emit("warn", f, a...) }
func (g *goLogger) Warnln(a ...any)           { g.emit("warn", "%s", fmt.Sprint(a...)) }
func (g *goLogger) Errorf(f string, a ...any) { g.emit("error", f, a...) }
func (g *goLogger) Errorln(a ...any)          { g.emit("error", "%s", fmt.Sprint(a...)) }
func (g *goLogger) Debugf(f string, a ...any) { g.emit("debug", f, a...) }
func (g *goLogger) Debugln(a ...any)          { g.emit("debug", "%s", fmt.Sprint(a...)) }
func (g *goLogger) Traceln(...any)            {}

// ---------------------------------------------------------------------------
// Node
// ---------------------------------------------------------------------------

// PeerStatus is the JSON shape returned by GetPeersJSON.
type PeerStatus struct {
	URI           string  `json:"uri"`
	Up            bool    `json:"up"`
	Inbound       bool    `json:"inbound"`
	Key           string  `json:"key"`
	IP            string  `json:"ip"`
	LatencyMs     float64 `json:"latencyMs"`
	Cost          uint64  `json:"cost"`
	RXBytes       uint64  `json:"rxBytes"`
	TXBytes       uint64  `json:"txBytes"`
	UptimeSeconds float64 `json:"uptimeSeconds"`
	LastError     string  `json:"lastError"`
	LastErrorUnix int64   `json:"lastErrorUnix"`
}

// Node is a running Yggdrasil instance. Only one instance is used per process.
type Node struct {
	mu      sync.Mutex
	core    *core.Core
	rwc     *ipv6rwc.ReadWriteCloser
	tun     *tun2socks
	inner   *internalNet
	exit    *exitManager
	dns     *dnsRouter
	logger  *goLogger
	running bool
	mtu     int
	address string
	subnet  string
	pubkey  string

	// Forwarder settings are kept so the stack can be rebuilt when the exit
	// configuration changes without restarting the whole node.
	exitRaw   string
	protector Protector
	writer    PacketWriter
	tunMTU    int
	tunV4     net.IP
	tunGen    uint64

	// coreStatsBusy guards the one diagnostic query of the core that may be in
	// flight. A core whose actors stopped answering never returns from it, so
	// the query runs on its own goroutine and a second call reports the stuck
	// one instead of piling up more.
	coreStatsBusy atomic.Bool
}

// NewNode creates a stopped node.
func NewNode() *Node {
	return &Node{logger: &goLogger{}, mtu: 1280}
}

// SetLogger attaches the Android logger. Safe to call at any time.
func (n *Node) SetLogger(l Logger) {
	n.logger.setTarget(l)
}

type startConfig struct {
	PrivateKey string   `json:"privateKey"`
	Peers      []string `json:"peers"`
	MTU        int      `json:"mtu"`
	// KeepAlive is the interval in seconds between keepalive frames on an idle
	// peer link. Zero keeps the upstream behaviour: the link only answers the
	// keepalives of the other side.
	KeepAlive int `json:"keepAlive"`
	// DataDir is the app's private directory. The handshake clock keeps its
	// last issued value there, so a clock that moves backwards cannot make the
	// node invisible to its peers after a restart.
	DataDir string `json:"dataDir"`
}

// GenerateKey creates a fresh identity and returns it as JSON:
// {"privateKey":"..","publicKey":"..","address":"200:.."}.
func GenerateKey() string {
	pub, priv, err := ed25519.GenerateKey(nil)
	if err != nil {
		return `{"error":"` + err.Error() + `"}`
	}
	addr := address.AddrForKey(pub)
	out := map[string]string{
		"privateKey": hex.EncodeToString(priv),
		"publicKey":  hex.EncodeToString(pub),
		"address":    net.IP(addr[:]).String(),
	}
	b, _ := json.Marshal(out)
	return string(b)
}

// SummaryForPrivateKey derives the public key and address from a private key.
func SummaryForPrivateKey(privateKeyHex string) string {
	priv, err := parsePrivateKey(privateKeyHex)
	if err != nil {
		return `{"error":"` + err.Error() + `"}`
	}
	pub := priv.Public().(ed25519.PublicKey)
	addr := address.AddrForKey(pub)
	snet := address.SubnetForKey(pub)
	subnetIP := append(snet[:], 0, 0, 0, 0, 0, 0, 0, 0)
	out := map[string]string{
		"privateKey": hex.EncodeToString(priv),
		"publicKey":  hex.EncodeToString(pub),
		"address":    net.IP(addr[:]).String(),
		"subnet":     net.IP(subnetIP).String() + "/64",
	}
	b, _ := json.Marshal(out)
	return string(b)
}

func parsePrivateKey(h string) (ed25519.PrivateKey, error) {
	raw, err := hex.DecodeString(strings.TrimSpace(h))
	if err != nil {
		return nil, fmt.Errorf("private key is not hex: %w", err)
	}
	switch len(raw) {
	case ed25519.PrivateKeySize:
		return ed25519.PrivateKey(raw), nil
	case ed25519.SeedSize:
		return ed25519.NewKeyFromSeed(raw), nil
	default:
		return nil, fmt.Errorf("unexpected private key length %d", len(raw))
	}
}

// Start brings the node up with the given configuration JSON:
//
//	{"privateKey":"..","peers":["tls://host:port"],"mtu":1280}
//
// An empty private key generates a new identity, which is only useful for the
// probe node; the app always passes a persisted key.
func (n *Node) Start(cfgJSON string) error {
	n.mu.Lock()
	if n.running {
		n.mu.Unlock()
		return errors.New("node is already running")
	}
	n.mu.Unlock()

	var sc startConfig
	if strings.TrimSpace(cfgJSON) == "" {
		sc = startConfig{}
	} else if err := json.Unmarshal([]byte(cfgJSON), &sc); err != nil {
		return fmt.Errorf("bad start config: %w", err)
	}

	var priv ed25519.PrivateKey
	var err error
	if strings.TrimSpace(sc.PrivateKey) == "" {
		_, priv, err = ed25519.GenerateKey(nil)
	} else {
		priv, err = parsePrivateKey(sc.PrivateKey)
	}
	if err != nil {
		return err
	}

	mtu := sc.MTU
	if mtu < 1280 {
		mtu = 1280
	}

	// The handshake sequence must never move backwards: a phone whose clock was
	// set by hand or corrected by the network would otherwise be ignored by
	// every peer for as long as it takes real time to catch up.
	newHandshakeClock(sc.DataDir).install()

	nc := config.GenerateConfig()
	nc.PrivateKey = config.KeyBytes(priv)
	if err := nc.GenerateSelfSignedCertificate(); err != nil {
		return fmt.Errorf("could not build the node certificate: %w", err)
	}
	// A phone is a leaf node: it never listens, never runs the admin socket and
	// never advertises over multicast. Android blocks the multicast traffic and
	// the node is meant to reach the network through the chosen peers only.
	nc.IfName = "none"
	nc.Listen = []string{}
	nc.AdminListen = "none"
	nc.MulticastInterfaces = nil
	nc.Peers = nil
	nc.IfMTU = uint64(mtu)
	nc.NodeInfo = map[string]any{
		"name":     "Y-Node",
		"platform": "android",
	}

	opts := []core.SetupOption{
		core.NodeInfo(nc.NodeInfo),
		core.NodeInfoPrivacy(false),
		core.PeerFilter(func(ip net.IP) bool {
			// Never peer with an address inside the tunnel itself.
			return !yggRange.Contains(ip)
		}),
	}

	// A link that stays silent is forgotten by the NAT of a mobile carrier in
	// tens of seconds: the mapping expires, the next packet is dropped, and the
	// link reports a reset. The core does not pass options down to the network
	// layer of ironwood, so the interval is set there directly. A zero value
	// resets the previous interval of a stopped node.
	iwn.SetPeerKeepAliveInterval(time.Duration(sc.KeepAlive) * time.Second)
	// A phone in Doze does not run timers on schedule, and the system wakes it
	// up only every few minutes. The upstream one-minute path timeout deleted
	// the exit route between two wakes, so every wake began with "no exit path"
	// and a rebuilt link.
	//
	// The timeout is short either way. A cached path is only as good as the
	// traffic that refreshes it: ironwood never invalidates a route when a
	// remote node moves in the tree, so the path keeps pointing at a branch
	// this node no longer belongs to and every packet on it is lost without an
	// error until the timer expires. A phone that slept for hours then woke
	// with a table full of paths that carried nothing, and the first request
	// after the wake spent its whole budget on a blackholed route: the public
	// resolvers stayed red until something recreated every link by hand. With
	// a short timeout the stale paths are gone by the time the phone wakes, and
	// the first packet starts a fresh lookup instead.
	//
	// The exit path does not need the long timeout: the keepalive greeting
	// crosses it every interval and refreshes the timer, and without a greeting
	// the route is dead anyway and a long timeout only hides that.
	iwn.SetPathTimeout(3 * time.Minute)
	// A link that carried a packet waits for an answer from the peer before it
	// is declared dead. The deadline is an absolute time on the local socket,
	// and a parked CPU does not read: the reply waits in the buffer, and the
	// first read after a wake finds the deadline in the past. With the upstream
	// three seconds every sleep longer than that killed the socket with
	// "i/o timeout" although the peer had answered, and the link was redialled,
	// which is the constant connect/disconnect churn the screen-off log is full
	// of. A minute covers the gap between wake slots and still catches a peer
	// that really went away, because the health check reads the live links
	// separately.
	iwn.SetPeerTimeout(time.Minute)

	c, err := core.New(nc.Certificate, n.logger, opts...)
	if err != nil {
		return fmt.Errorf("could not start the node: %w", err)
	}

	rwc := ipv6rwc.NewReadWriteCloser(c)
	if max := int(rwc.MaxMTU()); mtu > max {
		mtu = max
	}
	rwc.SetMTU(uint64(mtu))

	added := 0
	for _, uri := range sc.Peers {
		if err := addPeer(c, uri); err != nil {
			n.logger.emit("warn", "peer %q was not added: %v", uri, err)
			continue
		}
		added++
	}

	pub := c.PublicKey()
	addr := address.AddrForKey(pub)
	snet := address.SubnetForKey(pub)
	subnetIP := append(snet[:], 0, 0, 0, 0, 0, 0, 0, 0)

	n.mu.Lock()
	n.core = c
	n.rwc = rwc
	n.mtu = mtu
	n.running = true
	n.address = net.IP(addr[:]).String()
	n.subnet = net.IP(subnetIP).String() + "/64"
	n.pubkey = hex.EncodeToString(pub)
	n.mu.Unlock()
	// A query of a previous core may still be blocked in an actor that will
	// never answer again. The new core gets its own query slot.
	n.coreStatsBusy.Store(false)

	// The stack the node uses for its own DNS and HTTP requests. It is a
	// convenience, not part of the tunnel, so a failure only disables the DNS
	// health check and the web-directory browser.
	inner, ierr := newInternalNet(mtu, n.address, func(packet []byte) error {
		_, werr := rwc.Write(packet)
		return werr
	}, n.logger)
	if ierr != nil {
		n.logger.emit("warn", "internal network is unavailable: %v", ierr)
	} else {
		// The DNS router drops the route to a resolver that stopped answering,
		// so the next lookup starts a fresh one. Only that destination is
		// touched: the exit path and the other routes stay.
		inner.resetPath = func(key ed25519.PublicKey) {
			c.ResetPath(key)
		}
		n.mu.Lock()
		n.inner = inner
		n.mu.Unlock()
	}

	keepAlive := "off"
	if sc.KeepAlive > 0 {
		keepAlive = fmt.Sprintf("%ds", sc.KeepAlive)
	}
	n.logger.emit("info", "node started: address=%s peers=%d mtu=%d keepalive=%s",
		net.IP(addr[:]).String(), added, mtu, keepAlive)
	return nil
}

func addPeer(c *core.Core, uri string) error {
	uri = strings.TrimSpace(uri)
	if uri == "" {
		return errors.New("empty peer URI")
	}
	if len(uri) > maxPeerURILength {
		return errors.New("peer URI is too long")
	}
	u, err := url.Parse(uri)
	if err != nil {
		return fmt.Errorf("bad peer URI: %w", err)
	}
	if u.Host == "" {
		return errors.New("peer URI has no host")
	}
	if ip := net.ParseIP(u.Hostname()); ip != nil && yggRange.Contains(ip) {
		return errors.New("peer is inside the Yggdrasil range")
	}
	return c.AddPeer(u, "")
}

// Stop shuts the node down and releases the goroutines. It unblocks a pending
// Recv, so the data path thread can exit.
func (n *Node) Stop() {
	n.mu.Lock()
	wasRunning := n.running
	n.running = false
	rwc := n.rwc
	tun := n.tun
	manager := n.exit
	n.rwc = nil
	n.tun = nil
	n.exit = nil
	n.exitRaw = ""
	n.dns = nil
	n.core = nil
	n.protector = nil
	n.writer = nil
	n.tunV4 = nil
	n.tunGen++
	n.mu.Unlock()

	// The UDP association of the exit keeps two sockets and a ticker alive.
	// Dropping the manager without closing it left them running after the node
	// was stopped, which looked like a client that was still on the network.
	if manager != nil {
		manager.close()
	}
	if tun != nil {
		tun.stop()
	}
	n.mu.Lock()
	inner := n.inner
	n.inner = nil
	n.mu.Unlock()
	if inner != nil {
		inner.stop()
	}
	if rwc != nil {
		// Close stops the core and unblocks ReadFrom.
		_ = rwc.Close()
	}
	if wasRunning {
		n.logger.emit("info", "node stopped")
	}
}

// IsRunning reports whether the node is up.
func (n *Node) IsRunning() bool {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.running
}

// ResetPaths drops the overlay routes cached by the core. A phone that slept
// for a long time comes back with routes built before the sleep: a route that
// went through a link the system dropped is not marked broken, it just stops
// answering, and the DNS check and the web directory keep failing until the
// route expires while the exit node stays reachable on its own route. The app
// calls this after a long sleep, so the next request starts a fresh lookup.
func (n *Node) ResetPaths() {
	n.mu.Lock()
	c := n.core
	running := n.running
	n.mu.Unlock()
	if !running || c == nil {
		return
	}
	c.ResetPaths()
	n.logger.emit("debug", "overlay routes were reset")
}

// SetKeepAlive changes the interval between keepalive frames on an idle peer
// link, in seconds. Zero disables it. The change reaches the links that are
// already up, so a running tunnel does not have to be rebuilt.
func (n *Node) SetKeepAlive(seconds int) {
	if seconds < 0 {
		seconds = 0
	}
	iwn.SetPeerKeepAliveInterval(time.Duration(seconds) * time.Second)
}

// Send hands one fully formed IPv6 packet to the network.
func (n *Node) Send(p []byte, length int) error {
	n.mu.Lock()
	rwc := n.rwc
	running := n.running
	n.mu.Unlock()
	if !running || rwc == nil {
		return errors.New("node is not running")
	}
	if length < 0 || length > len(p) {
		return fmt.Errorf("bad packet length %d", length)
	}
	if length == 0 {
		return nil
	}
	_, err := rwc.Write(p[:length])
	// A rejected packet is normal: the core drops link-local traffic and the
	// duplicate-address-detection probes the kernel sends from `::` right after
	// the interface comes up. The caller logs it and keeps the data path alive.
	return err
}

// Recv blocks until one IPv6 packet arrives and copies it into buf. It returns
// the number of bytes written. The call unblocks with an error after Stop.
//
// Packets that belong to the node's own connections (the DNS check and the web
// directory) are consumed here: they never reach the TUN, where no socket of the
// kernel is waiting for them.
func (n *Node) Recv(buf []byte) (int, error) {
	n.mu.Lock()
	rwc := n.rwc
	running := n.running
	n.mu.Unlock()
	if !running || rwc == nil {
		return 0, errors.New("node is not running")
	}
	for {
		read, err := rwc.Read(buf)
		if err != nil {
			return 0, err
		}
		n.mu.Lock()
		stillRunning := n.running
		n.mu.Unlock()
		if !stillRunning {
			return 0, errors.New("node stopped")
		}
		if read <= 0 {
			continue
		}
		if inner := n.internal(); inner != nil {
			inner.recvPackets.Add(1)
			if inner.addressedToUs(buf[:read]) {
				inner.addrPackets.Add(1)
			}
			if inner.owns(buf[:read]) {
				inner.ownedPackets.Add(1)
				inner.inject(buf[:read])
				continue
			}
		}
		return read, nil
	}
}

// internal returns the userspace stack of the node's own connections.
func (n *Node) internal() *internalNet {
	n.mu.Lock()
	defer n.mu.Unlock()
	if !n.running {
		return nil
	}
	return n.inner
}

// InternalStats describes the userspace stack that carries the node's own
// connections. The app reads it when the exit stops answering: the counters
// tell a stack that no longer receives its packets from one that cannot open a
// socket, which look the same from the outside.
func (n *Node) InternalStats() string {
	inner := n.internal()
	if inner == nil {
		return "stack: not running"
	}
	return inner.statsLine()
}

// coreStatsTimeout bounds the state query. GetPeers, GetSessions and GetPaths
// run through the phony actors of the core; a deadlocked actor blocks them
// forever, and that is itself the answer the log needs.
const coreStatsTimeout = 3 * time.Second

// CoreStats describes the overlay from the core's own point of view: the links
// with their byte counters, the sessions, and the path to the exit address the
// app names. The exit health report logs it when the exit stops answering, so
// the next report can separate three cases that look identical in the app:
// the links stopped carrying bytes, the session with the exit stopped
// receiving, or the core stopped answering at all.
func (n *Node) CoreStats(exitAddress string) string {
	n.mu.Lock()
	c := n.core
	running := n.running
	n.mu.Unlock()
	if !running || c == nil {
		return "core: not running"
	}
	if !n.coreStatsBusy.CompareAndSwap(false, true) {
		return "core: the previous state query is still running"
	}
	var exit net.IP
	if parsed := net.ParseIP(strings.TrimSpace(exitAddress)); parsed != nil {
		exit = parsed.To16()
	}
	done := make(chan string, 1)
	go func() {
		defer n.coreStatsBusy.Store(false)
		done <- describeCore(c, exit)
	}()
	select {
	case line := <-done:
		return line
	case <-time.After(coreStatsTimeout):
		return "core: the state query timed out, the core does not answer"
	}
}

// goroutineDumpLimit bounds the dump: the log is a file on the phone and only
// the stacks that can hold the core matter here.
const goroutineDumpLimit = 128 << 10

// GoroutineDump returns the stacks of the goroutines that belong to the
// overlay: the core, the library and this bridge. The app calls it when the
// state query of the core timed out, which means some actor stopped answering;
// the stack of that goroutine names the exact call it is stuck in.
func (n *Node) GoroutineDump() string {
	buf := make([]byte, 1<<20)
	buf = buf[:runtime.Stack(buf, true)]
	var b strings.Builder
	for _, block := range strings.Split(string(buf), "\n\n") {
		if !strings.Contains(block, "yggdrasil-network") &&
			!strings.Contains(block, "Arceliar/ironwood") &&
			!strings.Contains(block, "Arceliar/phony") &&
			!strings.Contains(block, "yggnode.") {
			continue
		}
		if b.Len()+len(block)+2 > goroutineDumpLimit {
			b.WriteString("... the dump was cut here\n")
			break
		}
		b.WriteString(block)
		b.WriteString("\n\n")
	}
	if b.Len() == 0 {
		return "dump: no overlay goroutine is running"
	}
	return strings.TrimRight(b.String(), "\n")
}

// describeCore renders one compact line. Only the numbers that change while a
// connection is supposed to flow are printed: a link whose rx stays still while
// the exit keeps sending points at the link, a link that keeps receiving while
// the session to the exit shows nothing points at the session.
func describeCore(c *core.Core, exit net.IP) string {
	var b strings.Builder
	fmt.Fprintf(&b, "core: routes %d, tree %d", c.GetSelf().RoutingEntries, len(c.GetTree()))
	peers := c.GetPeers()
	up := 0
	for _, p := range peers {
		if p.Up {
			up++
		}
	}
	fmt.Fprintf(&b, ", peers %d up %d [", len(peers), up)
	first := true
	for _, p := range peers {
		if !p.Up {
			continue
		}
		if !first {
			b.WriteString(" | ")
		}
		first = false
		fmt.Fprintf(&b, "%s rx %s tx %s %s",
			peerLabel(p.URI), humanBytes(p.RXBytes), humanBytes(p.TXBytes),
			p.Latency.Round(time.Millisecond))
	}
	b.WriteString("]")

	sessions := c.GetSessions()
	exitRX, exitTX := uint64(0), uint64(0)
	exitUptime := time.Duration(0)
	haveExit := false
	type sessionLine struct {
		key    ed25519.PublicKey
		rx, tx uint64
		uptime time.Duration
	}
	lines := make([]sessionLine, 0, len(sessions))
	for _, s := range sessions {
		lines = append(lines, sessionLine{key: s.Key, rx: s.RXBytes, tx: s.TXBytes, uptime: s.Uptime})
		if exit != nil && net.IP(address.AddrForKey(s.Key)[:]).Equal(exit) {
			haveExit = true
			exitRX, exitTX, exitUptime = s.RXBytes, s.TXBytes, s.Uptime
		}
	}
	fmt.Fprintf(&b, ", sessions %d", len(sessions))
	if exit != nil {
		if haveExit {
			fmt.Fprintf(&b, ", exit session rx %s tx %s %s",
				humanBytes(exitRX), humanBytes(exitTX), exitUptime.Round(time.Second))
		} else {
			b.WriteString(", no exit session")
		}
	}
	paths := c.GetPaths()
	exitPath := -1
	for _, p := range paths {
		if exit != nil && net.IP(address.AddrForKey(p.Key)[:]).Equal(exit) {
			exitPath = len(p.Path)
		}
	}
	fmt.Fprintf(&b, ", paths %d", len(paths))
	if exit != nil {
		if exitPath >= 0 {
			fmt.Fprintf(&b, ", exit path %d hop(s)", exitPath)
		} else {
			b.WriteString(", no exit path")
		}
	}
	return b.String()
}

// peerLabel keeps one link short: the host and port, or the URI when it does
// not parse. The key in the query string of a websocket URI is noise here.
func peerLabel(uri string) string {
	parsed, err := url.Parse(uri)
	if err != nil || parsed.Host == "" {
		return uri
	}
	return parsed.Host
}

// humanBytes prints a counter in the unit a person reads at a glance.
func humanBytes(n uint64) string {
	switch {
	case n >= 1<<30:
		return fmt.Sprintf("%.1fGB", float64(n)/(1<<30))
	case n >= 1<<20:
		return fmt.Sprintf("%.1fMB", float64(n)/(1<<20))
	case n >= 1<<10:
		return fmt.Sprintf("%.1fKB", float64(n)/(1<<10))
	default:
		return fmt.Sprintf("%dB", n)
	}
}

// tunSettings are the pieces the Kotlin side provides to the forwarder. They
// are kept so the stack can be rebuilt when the exit configuration changes.
type tunSettings struct {
	protector Protector
	writer    PacketWriter
	mtu       int
	v4        net.IP
}

// EnableTun2Socks starts the userspace TCP/IP stack that carries ordinary
// internet traffic for the apps of the VPN allow list. Their sockets are bound
// to the VPN network by Android and never fall back to the real one, so the
// tunnel has to forward IPv4 itself. protector and writer are implemented on
// the Kotlin side: the first protects an upstream socket, the second writes a
// packet back into the tunnel.
//
// exitConfigJSON is the exit node configuration: when it enables an exit, every
// public TCP connection is sent through SOCKS5 over Yggdrasil. Private and LAN
// destinations always stay on the phone's own network.
func (n *Node) EnableTun2Socks(protector Protector, writer PacketWriter, mtu int, v4Address string, exitConfigJSON string) error {
	n.mu.Lock()
	running := n.running
	previous := n.tun
	raw := n.exitRaw
	if strings.TrimSpace(exitConfigJSON) != "" {
		raw = exitConfigJSON
	}
	n.tun = nil
	n.exit = nil
	n.dns = nil
	n.tunGen++
	gen := n.tunGen
	n.mu.Unlock()

	if previous != nil {
		previous.stop()
	}
	if !running {
		return errors.New("node is not running")
	}

	var v4 net.IP
	if strings.TrimSpace(v4Address) != "" {
		parsed := net.ParseIP(strings.TrimSpace(v4Address))
		if parsed == nil {
			return fmt.Errorf("bad tun2socks address %q", v4Address)
		}
		v4 = parsed
	}

	settings := tunSettings{protector: protector, writer: writer, mtu: mtu, v4: v4}
	t, manager, router, err := n.buildForwarder(settings, raw)
	if err != nil {
		return err
	}

	n.mu.Lock()
	if !n.running || n.tunGen != gen {
		n.mu.Unlock()
		t.stop()
		return errors.New("node stopped while tun2socks was starting")
	}
	n.tun = t
	n.exit = manager
	n.dns = router
	n.exitRaw = raw
	n.protector = protector
	n.writer = writer
	n.tunMTU = mtu
	n.tunV4 = v4
	n.mu.Unlock()

	n.logger.emit("info", "tun2socks started: mtu=%d address=%s ipv6=%v", mtu, v4, manager.carriesIPv6())
	return nil
}

// buildForwarder assembles the exit manager, the DNS router and the forwarding
// stack for one configuration. The node lock is not held while the stack is
// built, because the constructor starts goroutines.
func (n *Node) buildForwarder(settings tunSettings, rawExit string) (*tun2socks, *exitManager, *dnsRouter, error) {
	n.mu.Lock()
	inner := n.inner
	n.mu.Unlock()

	direct := newDirectDialer(settings.protector, tun2socksDialTimeout)
	manager, err := newExitManager(rawExit, inner, direct, n.logger)
	if err != nil {
		return nil, nil, nil, err
	}
	router := newDNSRouter(manager, inner, direct, n.logger, n.linksSummary)
	t, err := newTun2Socks(settings.mtu, settings.v4, settings.writer, manager, router, n.logger)
	if err != nil {
		return nil, nil, nil, err
	}
	return t, manager, router, nil
}

// SetExitConfig applies a new exit configuration. When the forwarder is
// running it is rebuilt with the new profile list, so a change of the selected
// node takes effect immediately; existing forwarded connections are reset and
// the apps reconnect.
func (n *Node) SetExitConfig(exitConfigJSON string) error {
	if _, err := parseExitConfig(exitConfigJSON); err != nil {
		return err
	}

	n.mu.Lock()
	previous := n.tun
	running := n.running
	settings := tunSettings{
		protector: n.protector,
		writer:    n.writer,
		mtu:       n.tunMTU,
		v4:        n.tunV4,
	}
	n.exitRaw = exitConfigJSON
	n.tun = nil
	n.exit = nil
	n.dns = nil
	n.tunGen++
	gen := n.tunGen
	n.mu.Unlock()

	if previous == nil || !running {
		return nil
	}
	previous.stop()

	t, manager, router, err := n.buildForwarder(settings, exitConfigJSON)
	if err != nil {
		n.logger.emit("warn", "could not rebuild tun2socks: %v", err)
		return err
	}

	n.mu.Lock()
	if !n.running || n.tunGen != gen {
		n.mu.Unlock()
		t.stop()
		return errors.New("the forwarder was disabled while the exit configuration was applied")
	}
	n.tun = t
	n.exit = manager
	n.dns = router
	n.mu.Unlock()
	n.logger.emit("info", "tun2socks restarted with a new exit configuration (ipv6=%v)", manager.carriesIPv6())
	return nil
}

// GetExitStatusJSON returns the current exit state, the profile health and the
// failover list as JSON.
func (n *Node) GetExitStatusJSON() string {
	n.mu.Lock()
	manager := n.exit
	n.mu.Unlock()
	if manager == nil {
		return `{"enabled":false,"state":"off","profiles":[]}`
	}
	return manager.statusJSON()
}

// CheckExitProfiles asks every exit profile's status API whether this node is
// allowed. The requests go through Yggdrasil, so a successful check also proves
// that the exit is reachable. The call blocks for up to timeoutMs.
func (n *Node) CheckExitProfiles(timeoutMs int) string {
	n.mu.Lock()
	manager := n.exit
	n.mu.Unlock()
	if manager == nil {
		return `{"enabled":false,"state":"off","profiles":[]}`
	}
	ctx, cancel := context.WithTimeout(context.Background(), exitTimeout(timeoutMs))
	defer cancel()
	return manager.checkAll(ctx)
}

// CheckExitProfile asks one exit profile's status API whether this node is
// allowed. An empty profileID selects the active profile. The card uses this:
// checking the other configured profiles cannot make the selected node answer
// any faster, and a profile that is not carrying traffic is not what the user
// pressed the button for.
func (n *Node) CheckExitProfile(profileID string, timeoutMs int) string {
	n.mu.Lock()
	manager := n.exit
	n.mu.Unlock()
	if manager == nil {
		return `{"enabled":false,"state":"off","profiles":[]}`
	}
	ctx, cancel := context.WithTimeout(context.Background(), exitTimeout(timeoutMs))
	defer cancel()
	return manager.checkOne(ctx, profileID)
}

// ResetExitHealth clears the last verdict of a profile. The Android service
// calls it when a failed poll is discounted (a fresh link, a cancelled
// handshake): the card must show "Connecting" instead of the stale
// "Unreachable" until the next poll answers.
func (n *Node) ResetExitHealth(profileID string) {
	n.mu.Lock()
	manager := n.exit
	n.mu.Unlock()
	if manager == nil {
		return
	}
	if profile, ok := manager.profile(profileID); ok {
		manager.markChecking(profile.ID)
	}
}

// exitTimeout normalises the budget of one exit check. The old per-profile
// formula made the button wait for the sum of the profiles; the check now runs
// in parallel and one request gets this much time.
func exitTimeout(timeoutMs int) time.Duration {
	if timeoutMs < 1000 {
		timeoutMs = 8000
	}
	if timeoutMs > 30000 {
		timeoutMs = 30000
	}
	return time.Duration(timeoutMs) * time.Millisecond
}

// WarmExit opens the UDP association of the active exit ahead of the first
// datagram. A phone that just woke pays for the TCP control connection and the
// relay dial on its first DNS query, and that query then runs out of budget
// before the relay is up. Warming the association here keeps the first lookup
// on the exit path.
func (n *Node) WarmExit() {
	n.mu.Lock()
	manager := n.exit
	running := n.running
	n.mu.Unlock()
	if !running || manager == nil || !manager.udpEnabled() {
		return
	}
	go func() {
		// The route to the exit is built by the first request that crosses
		// it: on a fresh tunnel the lookup can take seconds. Opening the
		// relay before that spends the dial budget on the lookup and leaves
		// the first datagram without a relay. The greeting builds the path;
		// a dial that still lost the race is repeated instead of leaving the
		// relay closed until an app happens to send something.
		for attempt := 0; attempt < 3; attempt++ {
			probeCtx, cancelProbe := context.WithTimeout(context.Background(), 8*time.Second)
			err := manager.probeActiveSOCKS(probeCtx)
			cancelProbe()
			if err != nil {
				continue
			}
			ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
			association, err := manager.udpAssociation(ctx)
			cancel()
			if err == nil && association != nil {
				return
			}
			time.Sleep(time.Second)
		}
	}()
}

// TouchExitUDP keeps the UDP association of the active exit warm with one
// small DNS query through it. The exit closes an association that stays silent
// for two minutes, and an association opened by an app then idles out between
// its datagrams: the next one pays for a fresh TCP control connection and a new
// SOCKS5 associate over the overlay. One query per keepalive interval keeps the
// relay the apps already started, and it also proves the datagram path instead
// of only the TCP greeting.
//
// The call never opens an association of its own: a phone that sends no datagram
// has nothing to keep, and a relay the exit does not carry must not be created
// just to be idle. A failed query is not reported: the greeting in the keepalive
// loop is the honest check of the exit, this one only keeps a live relay alive.
func (n *Node) TouchExitUDP(timeoutMs int) {
	n.mu.Lock()
	manager := n.exit
	running := n.running
	n.mu.Unlock()
	if !running || manager == nil || !manager.udpEnabled() || !manager.udpOpen() {
		return
	}
	if timeoutMs < 1000 {
		timeoutMs = 8000
	}
	if timeoutMs > 15000 {
		timeoutMs = 15000
	}
	servers := manager.config().DNS
	if len(servers) == 0 {
		servers = []string{"1.1.1.1"}
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutMs)*time.Millisecond)
	defer cancel()
	for _, server := range servers {
		if ctx.Err() != nil {
			return
		}
		if _, _, err := manager.probeDNS(ctx, server); err == nil {
			return
		}
	}
}

// ProbeExitSocks runs one SOCKS greeting against the active exit. An empty
// string means the port answered; otherwise the text names the failure, so the
// app can tell a timeout on a cold radio from a refused port. The probe does
// not write the health state: a greeting that outlives its budget on a waking
// radio says nothing about the exit.
func (n *Node) ProbeExitSocks(timeoutMs int) string {
	n.mu.Lock()
	manager := n.exit
	n.mu.Unlock()
	if manager == nil {
		return "the exit is not configured"
	}
	if timeoutMs <= 0 || timeoutMs > 10000 {
		timeoutMs = int(exitSocksProbeBudget / time.Millisecond)
	}
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutMs)*time.Millisecond)
	defer cancel()
	if err := manager.probeActiveSOCKS(ctx); err != nil {
		return err.Error()
	}
	return ""
}

// NotePathWarmup marks the moment the network path starts over. The first
// seconds after a wake carry failures that say nothing about the exit, and the
// log should not report them as an outage.
func (n *Node) NotePathWarmup() {
	n.mu.Lock()
	manager := n.exit
	router := n.dns
	n.mu.Unlock()
	if manager != nil {
		manager.noteWarmup()
	}
	if router != nil {
		router.noteWarmup()
	}
}

// RegisterExit redeems an invite token on one exit profile. Registration needs
// a live tunnel: the exit authenticates the source address of the request, and
// that address only exists while the node is connected. An empty invite is
// accepted for an address that is already allowlisted, which is how the app
// refreshes the device name and the label.
func (n *Node) RegisterExit(profileID string, invite string, deviceName string, appVersion string, label string) string {
	n.mu.Lock()
	manager := n.exit
	address := n.address
	publicKey := n.pubkey
	running := n.running
	n.mu.Unlock()
	if !running || manager == nil {
		return `{"ok":false,"error":"vpn_not_running"}`
	}
	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()
	result := manager.register(ctx, profileID, invite, address, publicKey, deviceName, appVersion, label)
	b, err := json.Marshal(result)
	if err != nil {
		return `{"ok":false,"error":"encode_failed"}`
	}
	return string(b)
}

// GetExitDNSAddress returns the address the tunnel hands to Android as its
// resolver while an exit node is enabled.
func (n *Node) GetExitDNSAddress() string {
	return dnsVIP
}

// DisableTun2Socks stops the forwarding stack. Safe to call when it is not
// running.
func (n *Node) DisableTun2Socks() {
	n.mu.Lock()
	t := n.tun
	manager := n.exit
	n.tun = nil
	n.exit = nil
	n.dns = nil
	n.tunGen++
	n.mu.Unlock()
	if manager != nil {
		// The UDP association owns sockets and a ticker: dropping the manager
		// without closing it kept them alive after the forwarding stack was
		// rebuilt, which looked like a client still using the exit.
		manager.close()
	}
	if t != nil {
		t.stop()
		n.logger.emit("info", "tun2socks stopped")
	}
}

// SendToStack hands one packet read from the tunnel to the userspace stack.
// Packets addressed into Yggdrasil never come here: they go to Send.
func (n *Node) SendToStack(packet []byte, length int) error {
	if length < 0 || length > len(packet) {
		return fmt.Errorf("bad packet length %d", length)
	}
	if length == 0 {
		return nil
	}
	n.mu.Lock()
	t := n.tun
	n.mu.Unlock()
	if t == nil {
		return errors.New("tun2socks is not running")
	}
	return t.inject(packet[:length])
}

// AddPeer adds a persistent peer.
func (n *Node) AddPeer(uri string) error {
	n.mu.Lock()
	c := n.core
	running := n.running
	n.mu.Unlock()
	if !running || c == nil {
		return errors.New("node is not running")
	}
	return addPeer(c, uri)
}

// RemovePeer drops a persistent peer and disconnects it.
func (n *Node) RemovePeer(uri string) error {
	n.mu.Lock()
	c := n.core
	running := n.running
	n.mu.Unlock()
	if !running || c == nil {
		return errors.New("node is not running")
	}
	u, err := url.Parse(strings.TrimSpace(uri))
	if err != nil {
		return fmt.Errorf("bad peer URI: %w", err)
	}
	return c.RemovePeer(u, "")
}

// SetPeers makes the running peer list match the given JSON array exactly.
// Peers that are no longer wanted are removed, new ones are added.
func (n *Node) SetPeers(urisJSON string) error {
	var wanted []string
	if err := json.Unmarshal([]byte(urisJSON), &wanted); err != nil {
		return fmt.Errorf("bad peer list: %w", err)
	}

	n.mu.Lock()
	c := n.core
	running := n.running
	n.mu.Unlock()
	if !running || c == nil {
		return errors.New("node is not running")
	}

	want := make(map[string]struct{}, len(wanted))
	for _, uri := range wanted {
		u := strings.TrimSpace(uri)
		if u != "" {
			want[u] = struct{}{}
		}
	}

	var errs []string
	for _, p := range c.GetPeers() {
		if _, keep := want[p.URI]; keep {
			continue
		}
		if u, err := url.Parse(p.URI); err == nil {
			if err := c.RemovePeer(u, ""); err != nil {
				errs = append(errs, fmt.Sprintf("remove %s: %v", p.URI, err))
			}
		}
	}

	have := make(map[string]struct{})
	for _, p := range c.GetPeers() {
		have[p.URI] = struct{}{}
	}
	for uri := range want {
		if _, ok := have[uri]; ok {
			continue
		}
		if err := addPeer(c, uri); err != nil {
			errs = append(errs, fmt.Sprintf("add %s: %v", uri, err))
		}
	}

	// An incoming or ephemeral link is not configured, so the core refuses to
	// remove it by URI (yggdrasil 0.5.16 reports "peer is not configured").
	// Such a link is not part of the wanted list anyway: the supervisor and the
	// exit registration only manage configured peers.
	real := errs[:0]
	for _, message := range errs {
		if strings.Contains(message, "peer is not configured") {
			continue
		}
		real = append(real, message)
	}
	if len(real) > 0 {
		return errors.New(strings.Join(real, "; "))
	}
	return nil
}

// RetryPeersNow makes every configured peer dial again immediately.
func (n *Node) RetryPeersNow() {
	n.mu.Lock()
	c := n.core
	running := n.running
	n.mu.Unlock()
	if running && c != nil {
		c.RetryPeersNow()
	}
}

// GetPeersJSON returns the current peer states as a JSON array.
func (n *Node) GetPeersJSON() string {
	n.mu.Lock()
	c := n.core
	running := n.running
	n.mu.Unlock()
	if !running || c == nil {
		return "[]"
	}

	peers := c.GetPeers()
	out := make([]PeerStatus, 0, len(peers))
	for _, p := range peers {
		st := PeerStatus{
			URI:           p.URI,
			Up:            p.Up,
			Inbound:       p.Inbound,
			RXBytes:       p.RXBytes,
			TXBytes:       p.TXBytes,
			LatencyMs:     float64(p.Latency.Microseconds()) / 1000.0,
			Cost:          p.Cost,
			UptimeSeconds: p.Uptime.Seconds(),
		}
		if len(p.Key) == ed25519.PublicKeySize {
			st.Key = hex.EncodeToString(p.Key)
			if a := address.AddrForKey(p.Key); a != nil {
				st.IP = net.IP(a[:]).String()
			}
		}
		if p.LastError != nil {
			st.LastError = p.LastError.Error()
		}
		if !p.LastErrorTime.IsZero() {
			st.LastErrorUnix = p.LastErrorTime.Unix()
		}
		out = append(out, st)
	}
	b, err := json.Marshal(out)
	if err != nil {
		return "[]"
	}
	return string(b)
}

// linksSummary names every peer link with its state and overlay latency, short
// enough for one log line. A failed in-network DNS lookup is the first sign
// that the overlay lost its route, and this line says whether one link went
// silent or every link is down.
func (n *Node) linksSummary() string {
	n.mu.Lock()
	c := n.core
	running := n.running
	n.mu.Unlock()
	if !running || c == nil {
		return "the node is not running"
	}
	peers := c.GetPeers()
	if len(peers) == 0 {
		return "no links"
	}
	parts := make([]string, 0, len(peers))
	for _, p := range peers {
		state := "down"
		if p.Up {
			state = "up"
		}
		parts = append(parts, fmt.Sprintf("%s %s %dms", p.URI, state, p.Latency.Milliseconds()))
	}
	return strings.Join(parts, "; ")
}

// GetTransitCount returns how many nodes chose this one as their parent in the
// spanning tree. Each of them sends its traffic through this node, so a
// non-zero value is the only reliable sign of transit: a leaf node that merely
// reaches the network through its peers always reports zero.
func (n *Node) GetTransitCount() int {
	n.mu.Lock()
	c := n.core
	running := n.running
	n.mu.Unlock()
	if !running || c == nil {
		return 0
	}
	self := c.PublicKey()
	count := 0
	for _, entry := range c.GetTree() {
		if len(entry.Key) != ed25519.PublicKeySize || len(entry.Parent) != ed25519.PublicKeySize {
			continue
		}
		// The node itself is listed with its own parent; it is not a child.
		if bytes.Equal(entry.Key, self) {
			continue
		}
		if bytes.Equal(entry.Parent, self) {
			count++
		}
	}
	return count
}

// GetAddress returns the node IPv6 address.
func (n *Node) GetAddress() string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.address
}

// GetSubnet returns the routed /64 subnet of the node.
func (n *Node) GetSubnet() string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.subnet
}

// GetPublicKey returns the node public key in hex.
func (n *Node) GetPublicKey() string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.pubkey
}

// GetMTU returns the MTU the node was started with.
func (n *Node) GetMTU() int {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.mtu
}

// GetVersion returns the Yggdrasil build version. The upstream package only
// knows the version when the binary is built from a git checkout, which is not
// the case for a gomobile library, so the pinned version is used as a fallback.
func GetVersion() string {
	if v := version.BuildVersion(); v != "" && v != "unknown" {
		return v
	}
	return yggVersion
}

// ProbeResult is one row of a probe round.
type ProbeResult struct {
	URI       string  `json:"uri"`
	Up        bool    `json:"up"`
	LatencyMs float64 `json:"latencyMs"`
	Key       string  `json:"key"`
	IP        string  `json:"ip"`
	Error     string  `json:"error"`
	ElapsedMs int64   `json:"elapsedMs"`
}

// ProbePeers dials every URI in the JSON array with a temporary node and reports
// which ones completed the Yggdrasil handshake and how long the protocol took to
// answer. The caller runs this in rounds of five and tops the list up.
//
// timeoutMs bounds the whole round. The temporary node is always stopped before
// the call returns.
func ProbePeers(urisJSON string, timeoutMs int, logger Logger) string {
	var uris []string
	if err := json.Unmarshal([]byte(urisJSON), &uris); err != nil {
		b, _ := json.Marshal([]ProbeResult{{Error: "bad probe list: " + err.Error()}})
		return string(b)
	}
	if len(uris) == 0 {
		return "[]"
	}
	if timeoutMs < 1000 {
		timeoutMs = 1000
	}
	if timeoutMs > 30000 {
		timeoutMs = 30000
	}

	gl := &goLogger{}
	gl.setTarget(logger)
	gl.emit("info", "probing %d peer(s), timeout %d ms", len(uris), timeoutMs)

	nc := config.GenerateConfig()
	nc.IfName = "none"
	nc.Listen = []string{}
	nc.AdminListen = "none"
	nc.MulticastInterfaces = nil
	nc.Peers = nil

	c, err := core.New(nc.Certificate, gl, core.PeerFilter(func(ip net.IP) bool {
		return !yggRange.Contains(ip)
	}))
	if err != nil {
		b, _ := json.Marshal([]ProbeResult{{Error: "could not start the probe node: " + err.Error()}})
		return string(b)
	}
	defer c.Stop()

	started := time.Now()
	attempted := make([]string, 0, len(uris))
	for _, uri := range uris {
		u := strings.TrimSpace(uri)
		if u == "" {
			continue
		}
		parsed, perr := url.Parse(u)
		if perr != nil || parsed.Host == "" {
			continue
		}
		if ip := net.ParseIP(parsed.Hostname()); ip != nil && yggRange.Contains(ip) {
			continue
		}
		if err := c.CallPeer(parsed, ""); err != nil {
			gl.emit("warn", "probe %q could not be started: %v", u, err)
			continue
		}
		attempted = append(attempted, u)
	}

	deadline := time.Now().Add(time.Duration(timeoutMs) * time.Millisecond)
	best := make(map[string]PeerStatus, len(attempted))
	for {
		for _, p := range c.GetPeers() {
			prev, seen := best[p.URI]
			cur := PeerStatus{
				URI:       p.URI,
				Up:        p.Up,
				LatencyMs: float64(p.Latency.Microseconds()) / 1000.0,
			}
			if len(p.Key) == ed25519.PublicKeySize {
				cur.Key = hex.EncodeToString(p.Key)
				if a := address.AddrForKey(p.Key); a != nil {
					cur.IP = net.IP(a[:]).String()
				}
			}
			if p.LastError != nil {
				cur.LastError = p.LastError.Error()
			}
			if !seen || (cur.Up && !prev.Up) || (cur.Up && cur.LatencyMs > 0 && prev.LatencyMs == 0) {
				best[p.URI] = cur
			}
		}

		done := true
		for _, uri := range attempted {
			st, ok := best[uri]
			if !ok || !st.Up || st.LatencyMs <= 0 {
				done = false
				break
			}
		}
		if done || time.Now().After(deadline) {
			break
		}
		time.Sleep(150 * time.Millisecond)
	}

	elapsed := time.Since(started).Milliseconds()
	out := make([]ProbeResult, 0, len(attempted))
	for _, uri := range attempted {
		st := best[uri]
		r := ProbeResult{
			URI:       uri,
			Up:        st.Up && st.LatencyMs > 0,
			LatencyMs: st.LatencyMs,
			Key:       st.Key,
			IP:        st.IP,
			Error:     st.LastError,
			ElapsedMs: elapsed,
		}
		if r.Up {
			r.Error = ""
		} else if r.Error == "" {
			r.Error = "no handshake within the timeout"
		}
		out = append(out, r)
	}

	gl.emit("info", "probe round finished in %d ms", elapsed)
	b, err := json.Marshal(out)
	if err != nil {
		return "[]"
	}
	return string(b)
}
