package yggnode

import (
	"context"
	"encoding/binary"
	"testing"
	"time"
)

// answerOK turns a query into a successful response with no records: the race
// only has to see a usable answer, the address itself is not part of the test.
func answerOK(query []byte) []byte {
	response := append([]byte(nil), query...)
	flags := binary.BigEndian.Uint16(response[2:4])
	flags |= 0x8000
	flags |= 0x0080
	flags &^= 0x000F
	binary.BigEndian.PutUint16(response[2:4], flags)
	return response
}

// A dead resolver must not hold back the answer of a live one: the group is
// raced and the first usable answer wins.
func TestRaceResolversTakesTheFirstUsableAnswer(t *testing.T) {
	query := dnsQuery(0x1234, "example.ygg", dnsTypeAAAA)
	slow := "200::1"
	fast := "200::2"
	log := &goLogger{}
	started := time.Now()
	got := raceResolvers(context.Background(), []string{slow, fast}, query,
		func(_ context.Context, server string, query []byte) ([]byte, error) {
			if server == slow {
				time.Sleep(300 * time.Millisecond)
				return servfail(query), nil
			}
			return answerOK(query), nil
		}, log, "test")
	if dnsRcode(got) != 0 {
		t.Fatalf("race returned %s", dnsRcodeText(got))
	}
	if elapsed := time.Since(started); elapsed > 250*time.Millisecond {
		t.Fatalf("the slow resolver delayed the answer: %s", elapsed)
	}
}

// A SERVFAIL describes the moment, not the name: it must never be cached for
// the TTL of the answer section.
func TestDNSErrorAnswerIsNotCached(t *testing.T) {
	query := dnsQuery(0x2222, "example.ygg", dnsTypeAAAA)
	if ttl := dnsTTL(servfail(query)); ttl != 0 {
		t.Fatalf("an error answer is cached for %s", ttl)
	}
	if dnsUsable(servfail(query)) {
		t.Fatal("an error answer counts as usable")
	}
}

// The question is checked before an answer is accepted: a shared exit relay can
// deliver the answer of another in-flight lookup.
func TestSameDNSQuestionRejectsAnotherQuestion(t *testing.T) {
	query := dnsQuery(0x3333, "example.ygg", dnsTypeAAAA)
	other := dnsQuery(0x3333, "other.ygg", dnsTypeAAAA)
	if sameDNSQuestion(query, other) {
		t.Fatal("an answer for another name was accepted")
	}
	if !sameDNSQuestion(query, answerOK(query)) {
		t.Fatal("a matching answer was rejected")
	}
}

// servfail keeps the id of the query so the client can match it.
func TestServfailKeepsTheID(t *testing.T) {
	query := dnsQuery(0x4444, "example.ygg", dnsTypeAAAA)
	answer := servfail(query)
	if binary.BigEndian.Uint16(answer[0:2]) != 0x4444 {
		t.Fatalf("id = %x", answer[0:2])
	}
	if dnsRcode(answer) != 2 {
		t.Fatalf("rcode = %d", dnsRcode(answer))
	}
}

// The log line of a failed lookup names the name and the type: a bare
// "name does not exist" cannot tell which of the queries in flight was
// rejected, and .ygg names exist only as AAAA.
func TestDNSQuestionLabelNamesNameAndType(t *testing.T) {
	cases := []struct {
		name  string
		qtype uint16
		want  string
	}{
		{"rutor.ygg", dnsTypeAAAA, "rutor.ygg AAAA"},
		{"privatebin.ygg", 1, "privatebin.ygg A"},
		{"howto.ygg", 16, "howto.ygg TXT"},
	}
	for _, tc := range cases {
		query := dnsQuery(0x5555, tc.name, tc.qtype)
		if got := dnsQuestionLabel(query); got != tc.want {
			t.Errorf("label = %q, want %q", got, tc.want)
		}
	}
	if got := dnsQuestionLabel([]byte{1, 2, 3}); got != "an unreadable question" {
		t.Errorf("broken query label = %q", got)
	}
}

// The exit's public list is asked on the real network only when the traffic
// does not leave through the exit, or when no resolver of the real network is
// known: with an exit in use those addresses belong to the relay.
func TestPublicResolversDirectly(t *testing.T) {
	cases := []struct {
		name      string
		exitPath  bool
		systemDNS []string
		want      bool
	}{
		{"no exit, carrier resolver known", false, []string{"213.87.142.95"}, true},
		{"no exit, no carrier resolver", false, nil, true},
		{"exit, no carrier resolver", true, nil, true},
		{"exit, carrier resolver known", true, []string{"213.87.142.95"}, false},
	}
	for _, tc := range cases {
		if got := publicResolversDirectly(tc.exitPath, tc.systemDNS); got != tc.want {
			t.Errorf("%s: got %v, want %v", tc.name, got, tc.want)
		}
	}
}

// A cached answer must carry the id of the query that is being answered now.
// Android matches a reply by the transaction id, so a reply with the id of the
// first lookup is dropped, and the name looks unresolvable until the entry
// expires.
func TestDNSCacheKeepsTheQueryID(t *testing.T) {
	router := &dnsRouter{cache: make(map[string]dnsCacheEntry)}
	first := dnsQuery(0x1111, "forum.ygg", dnsTypeAAAA)
	router.storeFor("forum.ygg|28", answerOK(first), time.Minute)

	second := dnsQuery(0x2222, "forum.ygg", dnsTypeAAAA)
	response := router.handle(second)
	if len(response) < 12 {
		t.Fatal("the cached answer was not returned")
	}
	if id := binary.BigEndian.Uint16(response[0:2]); id != 0x2222 {
		t.Fatalf("cached answer carries id %x, want 2222", id)
	}
}
