package network

import (
	"sync/atomic"
	"time"
)

// pathTimeoutOverride is how long a path stays in the table without traffic
// from its destination. Upstream keeps a path for a minute, which is shorter
// than the idle period of a phone in Doze: the path is gone by the time the
// device wakes up, and every wake starts with a new route lookup.
//
// The default is zero, so upstream behaviour is kept unless a caller asks for
// something else. A process runs one node, and the value is read when the core
// is built.
var pathTimeoutOverride atomic.Int64

// SetPathTimeout sets how long a path stays usable without incoming traffic
// from its destination. Zero or a negative duration restores the one-minute
// upstream default.
func SetPathTimeout(d time.Duration) {
	if d < 0 {
		d = 0
	}
	pathTimeoutOverride.Store(int64(d))
}

// PathTimeoutOverride returns the configured path timeout, or zero when the
// upstream default is in use.
func PathTimeoutOverride() time.Duration {
	return time.Duration(pathTimeoutOverride.Load())
}
