package network

import (
	"sync"
	"sync/atomic"
	"time"
)

// peerKeepAliveInterval is how often every idle peer link sends a keepalive
// frame. The default is zero: the link then only answers the keepalives of the
// other side, which is what upstream ironwood does.
//
// A link that stays silent is forgotten by the NAT of a mobile carrier in tens
// of seconds: the mapping expires, the packet that arrives next is dropped, and
// the socket reports a reset. One frame per interval keeps the mapping alive.
var peerKeepAliveInterval atomic.Int64

// livePeers holds every peer of this process, so a change of the interval
// reaches the links that are already up. A process runs one node, and a test
// that builds several keeps them apart by the monitor actor.
var livePeers sync.Map // *peer -> struct{}

// SetPeerKeepAliveInterval sets how often an idle peer link sends a keepalive.
// Zero or a negative duration disables the periodic keepalive. The change
// reaches a link at once: a link that is already up rearms its timer.
func SetPeerKeepAliveInterval(d time.Duration) {
	if d < 0 {
		d = 0
	}
	peerKeepAliveInterval.Store(int64(d))
	livePeers.Range(func(key, _ any) bool {
		p, ok := key.(*peer)
		if !ok {
			return true
		}
		p.monitor.Act(nil, func() {
			p.monitor.restartPeriodic()
		})
		return true
	})
}

// PeerKeepAliveInterval returns the configured interval.
func PeerKeepAliveInterval() time.Duration {
	return time.Duration(peerKeepAliveInterval.Load())
}
