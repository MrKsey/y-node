package network

import (
	"sync/atomic"
	"time"
)

// peerTimeoutOverride is how long a link may stay silent after this node sent
// it a packet before the link is declared dead.
//
// Upstream uses three seconds, which assumes a wired link and a machine that
// never sleeps. A phone on a mobile network breaks both assumptions: the radio
// takes seconds to answer after an idle period, and the CPU is parked between
// wake slots, so a reply that arrived while the device slept is read long after
// the deadline was armed. The link then fails with "i/o timeout" although the
// peer is healthy, is redialled, and the fresh socket dies the same way a
// minute later. The supervisor reports the churn as "link drop" lines while
// the network is fine.
//
// The default is zero, so upstream behaviour is kept unless a caller asks for
// something else. A process runs one node, and the value is read when the core
// is built.
var peerTimeoutOverride atomic.Int64

// SetPeerTimeout sets how long a link may stay silent after a packet was sent
// before it is declared dead. Zero or a negative duration restores the
// three-second upstream default.
func SetPeerTimeout(d time.Duration) {
	if d < 0 {
		d = 0
	}
	peerTimeoutOverride.Store(int64(d))
}

// PeerTimeoutOverride returns the configured peer timeout, or zero when the
// upstream default is in use.
func PeerTimeoutOverride() time.Duration {
	return time.Duration(peerTimeoutOverride.Load())
}
