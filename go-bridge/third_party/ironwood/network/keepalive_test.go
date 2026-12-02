package network

import (
	"bufio"
	"io"
	"net"
	"testing"
	"time"
)

// TestPeriodicKeepAlive covers the timer that keeps an idle NAT mapping alive:
// the monitor has to write a keepalive frame without any incoming traffic.
func TestPeriodicKeepAlive(t *testing.T) {
	client, server := net.Pipe()
	defer client.Close()
	defer server.Close()

	p := &peer{
		conn: client,
		done: make(chan struct{}),
	}
	p.monitor.peer = p
	p.writer.peer = p
	p.writer.wbuf = bufio.NewWriter(client)

	SetPeerKeepAliveInterval(10 * time.Millisecond)
	defer SetPeerKeepAliveInterval(0)

	p.monitor.Act(nil, func() {
		p.monitor.restartPeriodic()
	})

	_ = server.SetReadDeadline(time.Now().Add(2 * time.Second))
	frame := make([]byte, 2)
	if _, err := io.ReadFull(server, frame); err != nil {
		t.Fatalf("no keepalive frame: %v", err)
	}
	if frame[0] != 0x01 || frame[1] != byte(wireKeepAlive) {
		t.Fatalf("unexpected frame %v", frame)
	}

	close(p.done)
}
