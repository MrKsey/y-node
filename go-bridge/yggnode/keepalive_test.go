package yggnode

import (
	"testing"
	"time"

	iwn "github.com/Arceliar/ironwood/network"
)

// TestSetKeepAliveReachesIronwood covers the setting the UI writes: the value
// has to reach the network layer, and a negative one has to mean "off".
func TestSetKeepAliveReachesIronwood(t *testing.T) {
	defer iwn.SetPeerKeepAliveInterval(0)

	n := NewNode()
	n.SetKeepAlive(25)
	if got := iwn.PeerKeepAliveInterval(); got != 25*time.Second {
		t.Fatalf("interval = %v, want 25s", got)
	}

	n.SetKeepAlive(-5)
	if got := iwn.PeerKeepAliveInterval(); got != 0 {
		t.Fatalf("negative interval = %v, want 0", got)
	}
}
