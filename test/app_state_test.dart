import 'package:flutter_test/flutter_test.dart';
import 'package:y_node/data/models.dart';
import 'package:y_node/state/app_state.dart';

/// The service pushes a snapshot every second. Only the byte counters move on
/// most of those ticks, and rebuilding every tab for them is what made the
/// scrolling stutter. These tests pin the decision that separates the two.
void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  const peer = PeerStatus(uri: 'tls://peer.example:1', up: true);

  VpnSnapshot snapshot({
    int rx = 0,
    int tx = 0,
    int peersUp = 1,
    List<PeerStatus> peers = const [peer],
  }) => VpnSnapshot(
    status: 'disconnected',
    nodeAddress: '200::1',
    rxBytes: rx,
    txBytes: tx,
    peersUp: peersUp,
    peersTotal: peers.length,
    peers: peers,
  );

  test('a tick that only moves the byte counters does not notify', () {
    final state = AppState();
    var notifications = 0;
    state.addListener(() => notifications++);

    state.applySnapshotForTest(snapshot());
    expect(notifications, 1);

    state.applySnapshotForTest(snapshot(rx: 4096, tx: 1024));
    expect(notifications, 1, reason: 'traffic must not rebuild the tabs');
    expect(state.traffic.value, const TrafficCounters(rx: 4096, tx: 1024));
  });

  test('a real change still notifies even when the counters also move', () {
    final state = AppState();
    var notifications = 0;
    state.addListener(() => notifications++);

    state.applySnapshotForTest(snapshot());
    state.applySnapshotForTest(snapshot(rx: 4096, tx: 1024, peersUp: 0));

    expect(notifications, 2);
    expect(state.traffic.value, const TrafficCounters(rx: 4096, tx: 1024));
  });

  test('the URI map is cached until the snapshot changes', () {
    final state = AppState();
    state.applySnapshotForTest(snapshot());

    final first = state.statusByUri;
    expect(identical(state.statusByUri, first), isTrue);
    expect(first[peer.uri]?.up, isTrue);

    state.applySnapshotForTest(
      snapshot(
        peers: const [PeerStatus(uri: 'tls://peer.example:1', up: false)],
      ),
    );
    expect(identical(state.statusByUri, first), isFalse);
    expect(state.statusByUri[peer.uri]?.up, isFalse);
  });

  test('replacing the peer list invalidates the URI map', () {
    final state = AppState();
    state.applySnapshotForTest(snapshot());
    final first = state.statusByUri;

    state.peers = const [PeerEntry(uri: 'tls://other.example:1')];

    expect(identical(state.statusByUri, first), isFalse);
    // The live status still comes from the snapshot: a configured peer without
    // a link simply has no row of its own.
    expect(state.statusByUri[peer.uri]?.up, isTrue);
    expect(state.statusByUri['tls://other.example:1'], isNull);
  });

  // Android reads the VPN allow list only when the interface is created, so the
  // Apps tab has to tell the user when the running tunnel differs from the
  // settings; the order of the packages is not a change.
  test('split changes are pending until the tunnel is restarted', () {
    final state = AppState();
    expect(state.splitChangesPending, isFalse);

    state.settings = state.settings.copyWith(
      splitEnabled: true,
      splitApps: const ['com.android.chrome', 'org.telegram.messenger'],
    );
    expect(state.splitChangesPending, isTrue);

    state.appliedSplitEnabled = true;
    state.appliedSplitApps = const [
      'org.telegram.messenger',
      'com.android.chrome',
    ];
    expect(state.splitChangesPending, isFalse, reason: 'order must not matter');

    state.appliedSplitApps = const ['com.android.chrome'];
    expect(state.splitChangesPending, isTrue, reason: 'app removed');

    state.appliedSplitApps = const [
      'com.android.chrome',
      'org.telegram.messenger',
      'com.whatsapp',
    ];
    expect(state.splitChangesPending, isTrue, reason: 'app added');

    // Turning the mode off is a change of its own, even with a matching list.
    state.settings = state.settings.copyWith(splitEnabled: false);
    expect(state.splitChangesPending, isTrue);

    state.appliedSplitEnabled = false;
    expect(state.splitChangesPending, isFalse);
  });

  // The link carries the invite, not the API token the exit issued to this
  // node: importing the same server again must keep the token, otherwise the
  // bridge would have to fetch a new one on the next poll.
  test('re-importing an exit profile keeps the issued API token', () async {
    final state = AppState();
    await state.addExitProfile(
      const ExitProfile(
        id: '200::1:1080',
        name: 'first',
        address: '200::1',
        invite: 'invite-1',
        token: 'api-token',
      ),
    );
    await state.addExitProfile(
      const ExitProfile(
        id: '200::1:1080',
        name: 'renamed',
        address: '200::1',
        invite: 'invite-2',
      ),
    );

    final profile = state.settings.exitProfiles.single;
    expect(profile.name, 'renamed');
    expect(profile.invite, 'invite-2');
    expect(profile.token, 'api-token');
  });

  // The exit rotates the token when the operator issues a new one and the
  // bridge fetches it on the next status poll. The token may be the only field
  // that moved in the answer, so it has to be stored before the "nothing
  // changed" early return; otherwise the app keeps showing the revoked one.
  test('a rotated API token is stored in the profile', () {
    final state = AppState();
    state.settings = state.settings.copyWith(
      exitProfiles: const [
        ExitProfile(id: 'e', name: 'exit', address: '200::1', token: 'old'),
      ],
    );

    VpnSnapshot withToken(String token, {required int checkedAt}) =>
        VpnSnapshot(
          status: 'connected',
          exit: ExitStatus(
            enabled: true,
            state: 'online',
            activeId: 'e',
            updatedAt: 1,
            profiles: [
              ExitProfileStatus(
                id: 'e',
                name: 'exit',
                address: '200::1',
                state: 'online',
                token: token,
                authenticated: true,
                checkedAt: checkedAt,
                maxConns: 64,
              ),
            ],
          ),
        );

    state.applySnapshotForTest(withToken('', checkedAt: 5));
    // Same checkedAt: the token alone must still be adopted.
    state.applySnapshotForTest(withToken('new', checkedAt: 5));

    expect(state.settings.exitProfiles.single.token, 'new');
  });

  // The UDP association and the self-checks carry the name the bridge knew at
  // the moment they were created. A rename must still show the current name,
  // because the profile id never changes.
  test('a renamed exit profile is reported under its new name', () {
    final state = AppState();
    state.settings = state.settings.copyWith(
      exitProfiles: const [
        ExitProfile(id: '202::1:1080', name: 'Home exit', address: '202::1'),
      ],
    );

    expect(state.exitProfileName('202::1:1080', 'old name'), 'Home exit');
    // An unknown id keeps what the bridge reported.
    expect(state.exitProfileName('300::9:1080', 'old name'), 'old name');
  });

  // Deleting a built-in resource is the user's decision: the entry must not
  // come back on the next start, which is what the desktop app already does.
  test('a deleted built-in stays out of the book', () {
    const forum = Resource(
      id: 'builtin:forum',
      title: 'Forum in Yggdrasil',
      url: 'http://[21a:34aa:c782:3ad2:1bf8:73f8:141:66e8]/',
      builtIn: true,
    );
    final book = AppState.mergeBuiltInsForTest(
      const [forum],
      const {'builtin:forum'},
    );

    expect(book.any((item) => item.id == 'builtin:forum'), isFalse);
    expect(book.length, 7, reason: 'the catalogue has eight defaults');
  });

  test('the book keeps its order and new defaults go on top', () {
    const mine = Resource(
      id: 'user:1',
      title: 'Mine',
      url: 'https://example.com/',
    );
    const stale = Resource(
      id: 'builtin:myip',
      title: 'old title',
      url: 'http://[320:9c1:e1fa:a105::ad]/',
      builtIn: true,
    );
    const forum = Resource(
      id: 'builtin:forum',
      title: 'Forum in Yggdrasil',
      url: 'http://[21a:34aa:c782:3ad2:1bf8:73f8:141:66e8]/',
      builtIn: true,
    );

    final book = AppState.mergeBuiltInsForTest(const [
      stale,
      mine,
      forum,
    ], const {});

    // Six defaults the list did not have are prepended; the three entries the
    // user kept stay in their order, with the title refreshed from the build.
    expect(book.length, 9);
    expect(book[book.length - 3].id, 'builtin:myip');
    expect(book[book.length - 3].title, 'Show my IP address');
    expect(book[book.length - 2].id, 'user:1');
    expect(book.last.id, 'builtin:forum');
  });

  // The exit resolver answers the in-network names first, and the Settings tab
  // shows the "In use" block in the same order.
  test('the exit resolver is first in the tunnel DNS list', () {
    const profile = ExitProfile(
      id: 'e1',
      name: 'Exit',
      address: '200::1',
      dnsAddress: '10.111.222.2',
    );
    final ordered = AppState.exitDnsOrderForTest(
      const AppSettings(
        exitProfiles: [profile],
        exitActiveId: 'e1',
        exitDnsEnabled: true,
        dnsServers: ['308:84:68:55::', '10.111.222.2'],
      ),
    );

    expect(ordered.dnsServers, ['10.111.222.2', '308:84:68:55::']);
  });

  test('a hand-added exit resolver keeps its place when the switch is off', () {
    const profile = ExitProfile(
      id: 'e1',
      name: 'Exit',
      address: '200::1',
      dnsAddress: '10.111.222.2',
    );
    final ordered = AppState.exitDnsOrderForTest(
      const AppSettings(
        exitProfiles: [profile],
        exitActiveId: 'e1',
        dnsServers: ['308:84:68:55::', '10.111.222.2'],
      ),
    );

    expect(ordered.dnsServers.first, '308:84:68:55::');
  });

  // The cross next to the resolver of an exit node that is switched off is not
  // a permanent delete: the "DNS exit node" switch adds it back with the exit.
  test('a dismissed exit resolver comes back with the exit switch', () async {
    const profile = ExitProfile(
      id: 'e1',
      name: 'Exit',
      address: '200::1',
      dnsAddress: '10.111.222.2',
      invite: 'invite',
    );
    final state = AppState();
    state.settings = const AppSettings(
      exitProfiles: [profile],
      exitActiveId: 'e1',
      exitDnsEnabled: true,
      dnsServers: ['10.111.222.2', '308:84:68:55::'],
    );

    await state.dismissExitDns();
    expect(state.settings.exitDnsHidden, isTrue);
    expect(state.settings.dnsServers, isNot(contains('10.111.222.2')));

    await state.setExitEnabled(true);
    expect(state.settings.exitDnsHidden, isFalse);
    expect(state.settings.dnsServers.first, '10.111.222.2');
  });

  // The cross next to the peer of an exit node that is switched off is not a
  // permanent delete either: the exit switch pins the link again.
  test('a dismissed exit peer comes back with the exit switch', () async {
    const profile = ExitProfile(
      id: 'e1',
      name: 'Exit',
      address: '200::1',
      peer: 'tls://203.0.113.10:13338?key=abc',
      invite: 'invite',
    );
    final state = AppState();
    state.settings = const AppSettings(
      exitProfiles: [profile],
      exitActiveId: 'e1',
    );
    state.peers = const [
      PeerEntry(uri: 'tls://203.0.113.10:13338?key=abc', pinned: true),
      PeerEntry(uri: 'tls://peer.example:1'),
    ];

    await state.dismissExitPeer();
    expect(state.settings.exitPeerHidden, isTrue);
    expect(state.peers.map((peer) => peer.uri), ['tls://peer.example:1']);

    await state.setExitEnabled(true);
    expect(state.settings.exitPeerHidden, isFalse);
    expect(state.peers.first.pinned, isTrue);
    expect(state.peers.first.uri, profile.peer);
  });

  // The spare pool is invisible in the UI. Treating a peer waiting there as
  // already added is what made the plus button answer "already added" for a
  // node that was not on the active list.
  test(
    'a peer from the pool can be added after another one is removed',
    () async {
      final state = AppState();
      state.settings = const AppSettings(autoReplace: false);
      state.peers = const [PeerEntry(uri: 'tls://peer.example:1')];
      state.pool = const [PeerEntry(uri: 'tls://spare.example:1')];

      await state.removePeer('tls://peer.example:1');
      expect(state.peers, isEmpty);

      expect(await state.addPeer('tls://spare.example:1'), isNull);
      expect(state.peers.map((peer) => peer.uri), ['tls://spare.example:1']);
      expect(state.pool, isEmpty);
    },
  );
}
