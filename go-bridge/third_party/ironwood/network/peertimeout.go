package network

import (
	"sync/atomic"
	"time"
)

// peerTimeoutOverride is how long this node waits for an answer from a peer
// after it sent that peer a non-keepalive packet, before the link is declared
// dead. The wait is on our side: the peer is not told about it and keeps its
// own timer on its side of the link.
//
// Upstream uses three seconds, which assumes a machine that never sleeps. The
// read deadline is an absolute time on the local socket: a parked CPU does not
// read, so a reply that arrived while the device slept waits in the socket
// buffer, and the first read after a wake finds the deadline in the past and
// fails with "i/o timeout" although the peer answered long ago. The link is
// redialled, and the fresh socket dies the same way after the next sleep. The
// supervisor reports the churn as "link drop" lines while the network is fine.
// A minute covers the alarm slot that wakes the phone, so a deadline armed
// before the sleep is still in the future when the read resumes.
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
