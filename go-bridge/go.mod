module github.com/yggnode/bridge

go 1.26.0

require (
	github.com/Arceliar/ironwood v0.0.0-20261220114315-92de31e0fe09
	github.com/quic-go/quic-go v0.66.0
	github.com/yggdrasil-network/yggdrasil-go v0.5.16
	gvisor.dev/gvisor v0.0.0-20250503011706-39ed1f5ac29c
)

require (
	filippo.io/edwards25519 v1.2.0 // indirect
	github.com/Arceliar/phony v0.0.0-20220903101357-530938a4b13d // indirect
	github.com/bits-and-blooms/bitset v1.30.0 // indirect
	github.com/bits-and-blooms/bloom/v3 v3.7.2 // indirect
	github.com/coder/websocket v1.8.17 // indirect
	github.com/gologme/log v1.3.0 // indirect
	github.com/google/btree v1.1.2 // indirect
	github.com/hjson/hjson-go/v4 v4.7.1 // indirect
	github.com/wlynxg/anet v0.0.5 // indirect
	golang.org/x/crypto v0.62.0 // indirect
	golang.org/x/mobile v0.0.0-20261011034528-197770444867 // indirect
	golang.org/x/mod v0.43.0 // indirect
	golang.org/x/net v0.65.0 // indirect
	golang.org/x/sync v0.25.0 // indirect
	golang.org/x/sys v0.51.0 // indirect
	golang.org/x/text v0.45.0 // indirect
	golang.org/x/time v0.7.0 // indirect
	golang.org/x/tools v0.53.0 // indirect
)

tool golang.org/x/mobile/cmd/gobind

// Local copy with the backpressure deadlock fix in encrypted/netManager.recv.
replace github.com/Arceliar/ironwood => ./third_party/ironwood
