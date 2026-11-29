package yggnode

import (
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/Arceliar/ironwood/encrypted"
)

// handshakeClock hands ironwood a Unix time that never decreases.
//
// The encrypted session treats the value as a strictly increasing counter: a
// handshake whose sequence is not greater than the stored one is dropped, and
// the stored one comes from the previous handshake with that node. The library
// fills it with the system clock, so a phone whose clock moves backwards is
// ignored by every peer until real time catches up. Android lets the user set
// the clock by hand and network time can jump back after a long sleep.
//
// The last issued value is kept in a file because Android may kill the process
// between sessions, and a fresh process would otherwise start from whatever the
// clock says now. next() returns max(now, last+1) and writes the file only when
// it is called, which happens on a handshake and never on a timer, so an idle
// tunnel costs no wakeup and no disk write.
type handshakeClock struct {
	mu   sync.Mutex
	path string
	last uint64
}

// handshakeClockFile is the name of the file inside the app's data directory.
const handshakeClockFile = "handshake.seq"

// newHandshakeClock reads the last issued value from dir. An empty dir keeps the
// clock in memory only, which still protects against a clock that moves back
// while the process lives.
func newHandshakeClock(dir string) *handshakeClock {
	c := &handshakeClock{}
	if strings.TrimSpace(dir) == "" {
		return c
	}
	c.path = filepath.Join(dir, handshakeClockFile)
	raw, err := os.ReadFile(c.path)
	if err != nil {
		return c
	}
	value, err := strconv.ParseUint(strings.TrimSpace(string(raw)), 10, 64)
	if err != nil {
		return c
	}
	c.last = value
	return c
}

// next returns the value for one handshake. It is never smaller than a value
// handed out before, and it is strictly greater than the stored one, so a peer
// that still remembers the previous handshake accepts this one.
func (c *handshakeClock) next() uint64 {
	c.mu.Lock()
	defer c.mu.Unlock()
	value := uint64(time.Now().Unix())
	if c.last >= value {
		value = c.last + 1
	}
	c.last = value
	if c.path != "" {
		// A failed write only loses the protection across a process restart: the
		// in-memory value still holds for as long as this node runs, so the
		// handshake is not worth failing over it.
		_ = os.WriteFile(c.path, []byte(strconv.FormatUint(value, 10)), 0o600)
	}
	return value
}

// install makes the clock the source of the handshake sequence for this process.
// The encrypted package is a singleton by design: one node runs per process.
func (c *handshakeClock) install() {
	encrypted.SessionSeq = c.next
}
