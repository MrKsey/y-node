package yggnode

import (
	"testing"
	"time"
)

// A handshake sequence that moves backwards is dropped by every peer, which is
// the whole reason the clock exists. The test pins the two cases that matter: a
// clock corrected backwards and a process that starts again with the same data
// directory.
func TestHandshakeClockIsMonotonic(t *testing.T) {
	dir := t.TempDir()
	clock := newHandshakeClock(dir)

	first := clock.next()
	second := clock.next()
	if second <= first {
		t.Fatalf("next() = %d after %d, want a greater value", second, first)
	}

	// A clock set into the future and then corrected back must not hand out a
	// smaller value than the one a peer already saw.
	clock.mu.Lock()
	clock.last = uint64(time.Now().Unix()) + 600
	want := clock.last + 1
	clock.mu.Unlock()
	if got := clock.next(); got != want {
		t.Fatalf("after the clock moved back next() = %d, want %d", got, want)
	}

	// A fresh process reads the file and continues from the stored value.
	restarted := newHandshakeClock(dir)
	if got := restarted.next(); got <= want {
		t.Fatalf("a restarted clock returned %d, want more than %d", got, want)
	}
}

// An empty directory is the in-memory case: the value still grows, and nothing
// is written anywhere.
func TestHandshakeClockWithoutDataDir(t *testing.T) {
	clock := newHandshakeClock("")
	first := clock.next()
	if first == 0 {
		t.Fatal("next() returned zero")
	}
	if second := clock.next(); second <= first {
		t.Fatalf("next() = %d after %d, want a greater value", second, first)
	}
}
