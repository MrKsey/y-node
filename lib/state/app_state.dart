import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:flutter/material.dart' show ThemeMode;
import 'package:flutter/scheduler.dart';

import '../data/geo.dart';
import '../data/geoip.dart';
import '../data/ip_check.dart';
import '../data/models.dart';
import '../data/native.dart';
import '../data/peers_source.dart';
import '../data/probe_service.dart';
import '../data/update_service.dart';
import '../data/web_directory.dart';
import '../data/wiki.dart';
import '../l10n/strings.dart';

/// The state of the whole app: settings, peers, the address book and the live
/// tunnel status.
///
/// Everything persistent is written straight to the shared preference store that
/// the VPN service reads, so the service keeps working (and keeps replacing dead
/// peers) while the UI is not running.
class AppState extends ChangeNotifier {
  AppState({
    PeersSource? peersSource,
    GeoIpService? geoIp,
    ProbeService? probeService,
    WikiService? wiki,
    UpdateService? updateService,
  }) : _peersSource =
           peersSource ??
           PeersSource(
             readCache: () => Native.read(_kPeerCache),
             writeCache: (value) => Native.write(_kPeerCache, value),
           ),
       _geoIp = geoIp ?? GeoIpService(),
       _probe = probeService ?? ProbeService(),
       _wiki = wiki ?? WikiService(),
       _updates = updateService ?? UpdateService();

  final PeersSource _peersSource;
  final GeoIpService _geoIp;
  final ProbeService _probe;
  final WikiService _wiki;
  final UpdateService _updates;

  // Storage keys, shared with `Prefs.kt`.
  static const String _kSettings = 'settings';
  static const String _kPeers = 'peers';
  static const String _kPool = 'pool';
  static const String _kIdentity = 'identity';
  static const String _kBook = 'book';
  static const String _kHiddenServices = 'hidden_services';
  static const String _kTheme = 'theme';
  static const String _kCountry = 'country';
  static const String _kOnboarded = 'onboarded';
  static const String _kPeersUpdated = 'peers_updated_at';
  static const String _kPeerSnapshot = 'peers_snapshot';
  static const String _kPeerErrors = 'peer_errors';

  /// Automatic release check and the version the user was already told about.
  static const String _kUpdateCheck = 'update_check';
  static const String _kUpdateNotified = 'update_notified';

  /// The last public peer list that came from the network, so the app still has
  /// a catalogue when GitHub is unreachable.
  static const String _kPeerCache = 'peers_cache';

  /// One-shot switch that turns the connection log off for installs that were
  /// created while logging was still on by default.
  static const String _kLogDefaultOff = 'log_default_off';

  /// Set when the user ticked "Don't show again" in the browser hint dialog.
  static const String _kBrowserHintOff = 'browser_hint_off';

  /// "1" once "Save battery" was switched on automatically for a low battery.
  /// Cleared when the phone starts charging, so the next discharge may repeat
  /// it, while a manual switch-off is not overridden over and over.
  static const String _kEnergyAuto = 'energy_auto';

  /// The counters the service keeps for the Diagnostics block. A reset writes
  /// zero to the same key the service increments, so counting simply goes on.
  static const String _kWakeCount = 'wake_count';
  static const String _kWakeDay = 'wake_day';
  static const String _kScreenOffPauses = 'screen_off_pauses';
  static const String _kScreenOffDrops = 'screen_off_drops';

  /// Below this level the app switches "Save battery" on by itself.
  static const int _lowBatteryPercent = 15;

  /// How many candidates get the cheap TCP pass before the protocol probes.
  static const int _probePoolSize = 160;

  /// The country of every exit server looked up in this session. Switching the
  /// selected node drops the pinned peer of the old one, so the answer is kept
  /// here and the flag comes back at once when that node is selected again.
  final Map<String, ({String country, String city})> _exitGeo = {};

  AppSettings settings = const AppSettings();
  Identity? identity;
  List<PeerEntry> _peers = const [];
  List<PeerEntry> pool = const [];

  /// The peer list the screens read. Every replacement invalidates the cached
  /// URI map, so a row never shows a status from a peer that was just removed.
  List<PeerEntry> get peers => _peers;

  set peers(List<PeerEntry> value) {
    _peers = value;
    _peerStatusVersion++;
  }

  /// The last error reported by each peer, kept after the link recovers. The
  /// running supervisor writes the same map into the shared store; the copy
  /// here lets the details dialog show it while the tunnel is down.
  Map<String, PeerErrorRecord> peerErrors = const {};

  List<Resource> resources = const [];

  /// The built-in entries the user deleted. They stay out of the book until the
  /// restore action brings them back, across restarts and upgrades: a built-in
  /// is a default, but deleting it is the user's decision, not a reset.
  Set<String> hiddenServices = const {};

  VpnSnapshot snapshot = const VpnSnapshot();

  /// The byte counters, kept apart from [snapshot] on purpose. They change every
  /// second while the tunnel carries data; notifying the whole app for them
  /// rebuilt all five tabs and made the scrolling stutter.
  final ValueNotifier<TrafficCounters> traffic = ValueNotifier(
    const TrafficCounters(),
  );

  ThemeMode themeMode = ThemeMode.system;
  bool onboarded = false;

  /// The country the user picked, or the one GeoIP detected.
  String countrySlug = '';
  String detectedCity = '';
  double? detectedLat;
  double? detectedLon;

  /// Every peer of the public list, ranked by distance. The whole catalogue is
  /// kept so the browser on the Peers tab can filter it; the quick probe only
  /// looks at the first [_probePoolSize] entries.
  List<PeerCandidate> candidates = const [];
  List<ProbeResult> probeAlive = const [];

  /// Every peer that took part in the last probe, alive or not, so the catalogue
  /// can show a measured latency or a failure for each of them.
  List<ProbeResult> probeResults = const [];
  ProbeProgress? probeProgress;
  bool probing = false;

  /// The URIs the catalogue is testing right now, so their rows can show it.
  Set<String> probingUris = const {};
  bool loadingPeers = false;
  bool _probeCancelled = false;

  List<DnsPreset> dnsPresets = WikiService.defaultDnsPresets;

  /// The wiki list plus the resolver of every exit node that publishes one.
  /// Exit entries come first and win over a wiki entry with the same address,
  /// so the row says where the server came from.
  List<DnsPreset> get allDnsPresets {
    final fromExit = <String, DnsPreset>{};
    for (final profile in settings.exitProfiles) {
      if (!profile.hasDns) continue;
      fromExit.putIfAbsent(
        profile.dnsServer,
        () => DnsPreset(
          address: profile.dnsServer,
          location: profile.title,
          note: l10n.t('dnsFromExitNode'),
          fromExit: true,
        ),
      );
    }
    if (fromExit.isEmpty) return dnsPresets;
    return [
      ...fromExit.values,
      for (final preset in dnsPresets)
        if (!fromExit.containsKey(preset.address)) preset,
    ];
  }

  /// DNS health, keyed by server address, measured through the running node.
  Map<String, DnsCheck> dnsChecks = const {};
  bool checkingDns = false;

  /// Servers that did not answer the last check. They stay in the tunnel list
  /// and are marked red there: a resolver that is unreachable for a moment
  /// must not disappear from "In use".
  List<String> dnsDead = const [];
  bool _dnsVerified = false;
  bool _dnsScheduled = false;

  /// Repeats the health check while a resolver is still red. A check that ran
  /// right after a wake can miss the answer while the overlay is still building
  /// the route; without a repeat the red mark would stay until the tunnel is
  /// restarted, which is exactly what the user saw.
  Timer? _dnsRetry;

  /// When the tunnel first became able to carry DNS. The check waits a few
  /// seconds from this moment: the node reports "connected" before the gVisor
  /// stack and the first peer are really ready to resolve a name.
  DateTime? _dnsReadySince;

  /// Bumped whenever the tunnel drops, so a check that was waiting gives up
  /// instead of measuring a dead link.
  int _dnsGeneration = 0;
  bool _presetsRefreshed = false;

  /// The resources of the Yggdrasil web directory, loaded through the tunnel.
  List<Resource> directoryResources = const [];
  bool loadingDirectory = false;

  /// A translation key of the last directory read, or null. It is kept apart
  /// from [lastError] so a failed import is reported on the Services screen
  /// instead of the tunnel card.
  String? directoryError;

  List<InstalledApp> installedApps = const [];
  bool loadingApps = false;

  String appVersion = '';
  String yggVersion = '';
  bool batteryExempt = false;
  bool notificationsAllowed = true;

  /// How many wake-up alarms fired today, counted by the service. Shown in
  /// Settings so the battery work of the tunnel can be checked without adb.
  int wakeCount = 0;

  /// How often the two screen-off options really fired. A window that comes
  /// back already connected cannot tell whether the tunnel was paused or the
  /// peers were dropped, so the service counts both.
  int screenOffPauses = 0;
  int screenOffDrops = 0;

  /// Automatic release check against the project's GitHub releases. Off by
  /// default: the check contacts GitHub, so the user opts in from Settings.
  bool updateCheckEnabled = false;

  /// The last newer release found by a check, or null when the build is up to
  /// date. The Update section keeps it after the dialog is dismissed.
  UpdateInfo? availableUpdate;

  /// True while a release check is in flight.
  bool updateCheckInFlight = false;

  /// The version the user was already notified about at startup.
  String _lastNotifiedVersion = '';

  DateTime? peersUpdatedAt;

  /// A translation key of the last failure, or null.
  String? lastError;

  /// True from the tap on Connect until the service reports a state. The
  /// permission dialog can be up for a while before the service says anything,
  /// so the UI uses this flag to show that the work has started.
  bool connecting = false;

  /// True while a disconnect is being confirmed by the service, so a second
  /// tap on the button does not start a parallel teardown.
  bool _disconnecting = false;

  /// The split-tunnelling configuration the running tunnel was started with.
  /// The Apps tab compares the settings against it to decide whether a restart
  /// is needed.
  List<String> appliedSplitApps = const [];
  bool appliedSplitEnabled = false;

  /// The exit configuration the running tunnel was started with. The Exit node
  /// screen shows a Reconnect banner while this differs from the settings.
  String appliedExitSignature = '';

  /// True while a switch of the selected exit node is being applied to the
  /// running forwarder. The pending-changes banner must not flash for it: the
  /// switch is applied in place and needs no reconnect.
  bool _exitApplyInFlight = false;

  /// The last exit health read from the bridge, kept until a new snapshot with
  /// its own exit status arrives.
  ExitStatus? _exitChecked;
  bool checkingExit = false;
  // The last automatic DNS retry that followed the exit resolver becoming
  // ready. Keeps the retry from running on every status poll.
  DateTime _lastExitDnsRetry = DateTime.fromMillisecondsSinceEpoch(0);
  // A capability check runs once per connection, after the first peer has
  // finished its handshake: the status API goes through Yggdrasil and cannot
  // answer before that.
  bool _exitCheckedOnConnect = false;

  /// True while the UDP relay self-check runs.
  bool testingUdp = false;

  /// True while the IPv6 self-check runs.
  bool testingIpv6 = false;

  /// True while the stored invites are being redeemed.
  bool _redeemingInvites = false;

  /// Profiles whose invite is settled: redeemed, or refused for good (expired,
  /// used, unknown). The retry loop leaves them alone instead of filling the
  /// exit log.
  final Set<String> _settledInvites = {};

  /// The user asked not to see the "add the browser to the VPN" hint again.
  bool browserHintDismissed = false;

  bool _refreshingCache = false;

  /// A translation key to show once after a peer was added, or null.
  String? peerNotice;

  bool _initialised = false;
  bool _launchConnectDone = false;
  StreamSubscription<VpnSnapshot>? _statusSub;
  Timer? _poll;
  bool _polling = false;

  /// True while the window is not on screen. The service keeps pushing
  /// snapshots, but rebuilding a hidden tree is pure work: the next visible
  /// frame reads a fresh one through [refreshFromStore].
  bool _paused = false;

  /// Set by [dispose]: a poll that was already in flight must not schedule the
  /// next one on a dead notifier.
  bool _disposed = false;

  String _lastSignature = '';

  /// Bumped whenever [snapshot] or [peers] changes; the URI map is rebuilt only
  /// then. Several widgets look a peer up per row, so building the map on every
  /// call made the list quadratic in the number of peers.
  int _peerStatusVersion = 0;
  Map<String, PeerStatus>? _peerStatusCache;
  int _peerStatusCacheVersion = -1;

  @override
  void notifyListeners() {
    // A timer can fire while the frame is being built or laid out. Marking an
    // element dirty in that phase does not schedule a new frame, so on a slow
    // first layout (onboarding, first connect) the UI could stay frozen on the
    // old snapshot until the user touched a tab. Defer such a notification to
    // the end of the frame, where a new frame is always scheduled.
    final phase = SchedulerBinding.instance.schedulerPhase;
    if (phase == SchedulerPhase.transientCallbacks ||
        phase == SchedulerPhase.midFrameMicrotasks ||
        phase == SchedulerPhase.persistentCallbacks) {
      if (_notifyDeferred) return;
      _notifyDeferred = true;
      SchedulerBinding.instance.addPostFrameCallback((_) {
        _notifyDeferred = false;
        super.notifyListeners();
      });
      SchedulerBinding.instance.scheduleFrame();
      return;
    }
    super.notifyListeners();
  }

  bool _notifyDeferred = false;

  L10n get l10n => L10n.instance;
  bool get isConnected => snapshot.isConnected;
  bool get isBusy => snapshot.isBusy;
  bool get isRunning => !snapshot.isDisconnected;

  /// True when the node can really carry DNS queries. "Connected" only means
  /// that the VPN interface is up: an in-network resolver stays unreachable
  /// until the first peer has finished its handshake, and a check started
  /// before that marks every server dead.
  bool get dnsReady =>
      snapshot.isConnected && !snapshot.isBusy && snapshot.peersUp > 0;

  int get peersUp => snapshot.peersUp;
  String get nodeAddress => identity?.address ?? snapshot.nodeAddress;

  /// Pinned links belong to exit profiles. They are infrastructure, not peers
  /// the user picked, so they never count against [AppSettings.peerCount].
  int get pinnedPeerCount => peers.where((peer) => peer.pinned).length;

  int get publicPeerCount => peers.length - pinnedPeerCount;

  /// How many links the node keeps in total: the configured number of public
  /// peers plus the pinned exit peers.
  int get peerTarget => settings.peerCount + pinnedPeerCount;

  /// Connected public peers, for the counters on the tunnel screen.
  ({int up, int total}) get publicPeerStats {
    final statuses = statusByUri;
    var up = 0;
    var total = 0;
    for (final peer in peers) {
      if (peer.pinned) continue;
      total++;
      if (statuses[peer.uri]?.up ?? false) up++;
    }
    return (up: up, total: total);
  }

  /// True when the exit node is switched on and the tunnel carries traffic
  /// through it.
  bool get exitInUse => settings.exitActive && snapshot.isConnected;

  /// The active exit profile when it publishes a DNS resolver. The
  /// "DNS exit node" switch in the exit settings controls this one server.
  ExitProfile? get exitDnsProfile {
    final profile = settings.exitActiveProfile;
    return profile != null && profile.hasDns ? profile : null;
  }

  /// The resolver the active exit node publishes, empty when there is none.
  String get exitDnsServer => exitDnsProfile?.dnsServer ?? '';

  /// True when the resolver of the active exit node is in the tunnel list and
  /// the app actually uses that list.
  bool get exitDnsInUse =>
      settings.exitDnsEnabled &&
      settings.dnsMode != DnsMode.system &&
      exitDnsServer.isNotEmpty &&
      settings.dnsServers.contains(exitDnsServer);

  /// True when [server] is the resolver the "DNS exit node" switch manages.
  /// A resolver the user added by hand while the switch was off is an ordinary
  /// entry: it can be removed without touching the switch.
  bool isExitDnsServer(String server) =>
      settings.exitDnsEnabled &&
      exitDnsServer.isNotEmpty &&
      server == exitDnsServer;

  /// True when [server] is published by any exit profile. The DNS list uses
  /// this to mark the row as an exit-node server, not a wiki one.
  bool isExitDnsPreset(String server) {
    for (final profile in settings.exitProfiles) {
      if (profile.hasDns && profile.dnsServer == server) return true;
    }
    return false;
  }

  /// True while the service is still bringing the link up: either the status
  /// says so, or the tunnel is up but no peer has finished its handshake yet.
  bool get establishing {
    if (connecting) return true;
    if (snapshot.isBusy) return true;
    if (!snapshot.isConnected) return false;
    if (snapshot.peersUp > 0) return false;
    final started = snapshot.connectedAt;
    if (started <= 0) return true;
    final age = DateTime.now().millisecondsSinceEpoch - started;
    return age < 30000;
  }

  // ------------------------------------------------------------------
  // Lifecycle
  // ------------------------------------------------------------------

  Future<void> init() async {
    if (_initialised) return;
    _initialised = true;

    final stored = await Native.readAll();
    if (stored.containsKey(_kSettings)) {
      settings = AppSettings.fromJson(_decode(stored[_kSettings]));
    }
    // The log used to be on by default. Turn it off once for installs that were
    // created before that changed; a later manual choice is kept.
    if (stored[_kLogDefaultOff] != '1') {
      if (settings.logging) {
        settings = settings.copyWith(logging: false);
        await Native.write(_kSettings, _encode(settings.toJson()));
      }
      await Native.write(_kLogDefaultOff, '1');
    }
    final migrated = _withExitDnsFirst(
      _migrateExitDns(_migratePeerTimeouts(_migrateDns(settings))),
    );
    if (migrated != settings) {
      settings = migrated;
      await Native.write(_kSettings, _encode(settings.toJson()));
    }
    appliedSplitApps = [...settings.splitApps];
    appliedSplitEnabled = settings.splitEnabled;
    if (stored.containsKey(_kIdentity)) {
      identity = decodeIdentity(stored[_kIdentity] ?? '');
    }
    peers = PeerEntry.listFromJson(stored[_kPeers]);
    pool = PeerEntry.listFromJson(stored[_kPool]);
    peerErrors = PeerErrorRecord.mapFromJson(stored[_kPeerErrors]);
    resources = Resource.listFromJson(stored[_kBook]);
    hiddenServices = _hiddenFromJson(stored[_kHiddenServices]);
    themeMode = _themeFromCode(stored[_kTheme]);
    countrySlug = stored[_kCountry] ?? '';
    onboarded = stored[_kOnboarded] == '1';
    browserHintDismissed = stored[_kBrowserHintOff] == '1';
    updateCheckEnabled = stored[_kUpdateCheck] == '1';
    _lastNotifiedVersion = stored[_kUpdateNotified] ?? '';
    probeAlive = _probeFromPeers(
      PeerEntry.listFromJson(stored[_kPeerSnapshot]),
    );
    // An install that stored an exit profile before the pinned peer existed (or
    // a list that was cleared) gets its direct exit link back on start.
    await _syncExitPeers(settings.exitProfiles);
    unawaited(_resolveExitCountries());
    peersUpdatedAt = DateTime.tryParse(stored[_kPeersUpdated] ?? '');
    final book = _withCurrentBuiltins(
      resources.isEmpty ? _defaultResources : resources,
      hiddenServices,
    );
    if (!_sameResources(book, resources)) {
      resources = book;
      await _persistResources();
    }

    _listenToStatus();
    _startPolling();
    notifyListeners();

    unawaited(_loadDiagnostics());
    unawaited(refreshPeerCache());
    if (identity == null) {
      unawaited(ensureIdentity());
    }
  }

  @override
  void dispose() {
    _disposed = true;
    _poll?.cancel();
    _statusSub?.cancel();
    traffic.dispose();
    super.dispose();
  }

  /// The service pushes snapshots through an event channel, but a plain poll is
  /// kept as the source of truth: it is one small map per second and it always
  /// converges, including after the activity has been paused behind a system
  /// dialog. The interval follows the state: with the tunnel down nothing but a
  /// tap can change the screen, so the poll runs at a third of the rate.
  void _startPolling() {
    _poll?.cancel();
    _poll = null;
    _schedulePoll();
  }

  void _schedulePoll() {
    if (_paused || _disposed) return;
    final idle = snapshot.isDisconnected && !connecting;
    final interval = idle
        ? const Duration(seconds: 3)
        : const Duration(seconds: 1);
    _poll = Timer(interval, () async {
      await _pollState();
      _schedulePoll();
    });
  }

  /// Stops the one-second poll while the app is not on screen. The tunnel is
  /// owned by the service and keeps running; the window reads a fresh snapshot
  /// when it comes back. A timer that kept waking the app in the background is
  /// what the system reports as idle CPU use.
  void pausePolling() {
    _paused = true;
    _poll?.cancel();
    _poll = null;
    _dnsRetry?.cancel();
    _dnsRetry = null;
  }

  /// Restarts the poll after the app returns to the foreground.
  void resumePolling() {
    _paused = false;
    if (_poll != null) return;
    _startPolling();
    unawaited(_pollState());
  }

  Future<void> _pollState() async {
    if (_polling) return;
    _polling = true;
    try {
      final next = await Native.getState();
      if (next == null) return;
      final signature = _signatureOf(next);
      if (signature == _lastSignature) {
        // Only the byte counters moved: publish them without waking the tabs.
        _publishTraffic(next);
        return;
      }
      _applySnapshot(next);
    } catch (_) {
      // The Android side is missing (tests, desktop).
    } finally {
      _polling = false;
    }
  }

  void _publishTraffic(VpnSnapshot next) {
    traffic.value = TrafficCounters(rx: next.rxBytes, tx: next.txBytes);
  }

  /// Stores a new snapshot and, once the tunnel is really ready to carry DNS,
  /// schedules the checks that only make sense while the node is up: the DNS
  /// servers and the wiki list of them.
  void _applySnapshot(VpnSnapshot next) {
    final signature = _signatureOf(next);
    final changed = signature != _lastSignature;
    final wasConnected = snapshot.isConnected;
    snapshot = next;
    _lastSignature = signature;
    _peerStatusVersion++;
    _publishTraffic(next);
    // The token and the resolver the bridge learned are stored in the profile
    // before the "did anything change" test: a token is a credential, not a
    // value on screen, so it may be the only field that moved in the answer.
    // Leaving this below the early return dropped a rotated token and the app
    // kept showing the previous one for hours.
    _adoptExitStatus(next.exit);
    // A stats tick that only moved the byte counters is not a state change:
    // nothing the screens show has moved, so they must not be rebuilt.
    if (!changed) return;
    // A lookup that failed before the link was up is retried here, so the exit
    // node shows its flag on the first connection instead of the next launch.
    if (!wasConnected && next.isConnected) {
      unawaited(_resolveExitCountries());
      // A profile imported while the tunnel was down still carries its unused
      // invite: redeem it now that the exit is reachable.
      unawaited(_redeemPendingInvites());
    }
    if (next.exit.updatedAt > 0) _exitChecked = null;
    // A manual check belongs to the session it ran in: while the tunnel is
    // down or reconnecting the live snapshot is the only source of truth.
    if (!next.isConnected) {
      _exitChecked = null;
      _exitCheckedOnConnect = false;
    }
    // The status answer carries the resolver the exit publishes. Checking once
    // when the tunnel is ready lets a profile that was imported before the
    // server turned DNS on pick the resolver up without a manual check.
    if (next.isConnected &&
        dnsReady &&
        !_exitCheckedOnConnect &&
        settings.exitActive) {
      _exitCheckedOnConnect = true;
      unawaited(checkExitProfiles(heal: false));
    }
    if (next.isConnected && appliedExitSignature.isEmpty) {
      appliedExitSignature = _exitSignatureOf(settings);
    }
    if (next.isDisconnected) appliedExitSignature = '';
    _rememberPeerErrors(next.peers);
    final ready = dnsReady;
    if (!ready) {
      _dnsVerified = false;
      _dnsScheduled = false;
      _dnsReadySince = null;
      _dnsGeneration++;
      _dnsRetry?.cancel();
      _dnsRetry = null;
    } else {
      _dnsReadySince ??= DateTime.now();
      _maybeScheduleDnsCheck();
      if (!_presetsRefreshed) {
        _presetsRefreshed = true;
        unawaited(refreshDnsPresets());
      }
    }
    notifyListeners();
  }

  /// Starts the DNS health check once the tunnel can carry queries.
  ///
  /// A hidden window does not run it: the result would only be stored for a
  /// screen nobody sees, while the check itself resolves a name through the
  /// tunnel and costs traffic. The next visible frame calls this again.
  void _maybeScheduleDnsCheck() {
    if (_paused) return;
    if (!dnsReady || _dnsVerified || _dnsScheduled) return;
    if (settings.dnsMode == DnsMode.system) {
      _dnsVerified = true;
      return;
    }
    _dnsScheduled = true;
    final generation = ++_dnsGeneration;
    unawaited(_afterTunnelUp(generation));
  }

  /// Keeps the last error of every peer in memory even after the link recovers
  /// or the tunnel goes down. The supervisor already persists the same map, but
  /// this copy is what the details dialog reads when the service has no live
  /// status for the peer.
  void _rememberPeerErrors(List<PeerStatus> peers) {
    Map<String, PeerErrorRecord>? next;
    for (final peer in peers) {
      final current = peer.lastError.isNotEmpty;
      final message = current ? peer.lastError : peer.lastErrorWas;
      if (message.isEmpty) continue;
      final at = current ? peer.lastErrorUnix : peer.lastErrorWasUnix;
      final known = peerErrors[peer.uri];
      if (known != null &&
          known.message == message &&
          known.lastSeenUnix == at) {
        continue;
      }
      next ??= {...peerErrors};
      next[peer.uri] = PeerErrorRecord(message: message, lastSeenUnix: at);
    }
    if (next != null) peerErrors = next;
  }

  /// Waits until the link has been stable for a few seconds and then checks the
  /// DNS servers, retrying while the stack is still warming up. A failed check
  /// is not remembered as "done": the next attempt runs as long as the tunnel
  /// stays up.
  Future<void> _afterTunnelUp(int generation) async {
    try {
      if (settings.dnsMode == DnsMode.system) {
        // Nothing to resolve through the node: the system resolver is used.
        _dnsVerified = true;
        return;
      }
      while (true) {
        if (_paused) return;
        if (generation != _dnsGeneration || !dnsReady) return;
        final since = _dnsReadySince;
        if (since == null) return;
        final age = DateTime.now().difference(since);
        if (age >= const Duration(seconds: 6)) break;
        await Future<void>.delayed(const Duration(milliseconds: 500));
      }
      for (var attempt = 0; attempt < 4; attempt++) {
        if (_paused) return;
        if (generation != _dnsGeneration || !dnsReady) return;
        if (await verifyDns()) {
          _dnsVerified = true;
          _scheduleDnsRetry();
          return;
        }
        await Future<void>.delayed(const Duration(seconds: 3));
      }
    } finally {
      if (generation == _dnsGeneration) _dnsScheduled = false;
    }
  }

  /// Checks the red resolvers again in a couple of minutes. The first check
  /// after a wake can miss the answer while the overlay is still building the
  /// route to the resolver; without a repeat the red mark stayed until the
  /// tunnel was restarted by hand.
  void _scheduleDnsRetry() {
    _dnsRetry?.cancel();
    _dnsRetry = null;
    if (dnsDead.isEmpty || _paused) return;
    _dnsRetry = Timer(const Duration(minutes: 2), () {
      _dnsRetry = null;
      if (_paused || !dnsReady) return;
      _dnsVerified = false;
      _maybeScheduleDnsCheck();
    });
  }

  /// Everything the screens show, except the byte counters. The counters have
  /// their own notifier, so a traffic tick does not count as a state change.
  ///
  /// `updatedAt` is left out on purpose: the bridge stamps it with the current
  /// second on every poll, so including it would wake the UI once a second
  /// while nothing has really changed.
  static String _signatureOf(VpnSnapshot value) => [
    value.status,
    value.stage,
    value.error,
    value.nodeAddress,
    value.subnet,
    value.publicKey,
    value.peersUp,
    value.peersTotal,
    value.transitPeers,
    value.latencyMs,
    value.connectedAt,
    value.dns,
    value.mtu,
    value.peers.length,
    value.peers.where((peer) => peer.up).length,
    // A peer can report a new error, recover or change its cost without any
    // of the numbers above moving; the details dialog still has to refresh.
    for (final peer in value.peers)
      '${peer.uri}|${peer.up}|${peer.latencyMs}|${peer.cost}|'
          '${peer.lastError}|${peer.lastErrorUnix}|'
          '${peer.lastErrorWas}|${peer.lastErrorWasUnix}',
    // The exit card shows the profile health, the load counters and the UDP
    // relay figures, so they are part of the state the screens depend on.
    value.exit.enabled,
    value.exit.state,
    value.exit.activeId,
    value.exit.fallbackDirect,
    value.exit.udp.enabled,
    value.exit.udp.state,
    value.exit.udp.profileId,
    value.exit.udp.profileName,
    value.exit.udp.datagramsIn,
    value.exit.udp.datagramsOut,
    value.exit.udp.bytesIn,
    value.exit.udp.bytesOut,
    value.exit.udp.error,
    for (final profile in value.exit.profiles)
      '${profile.id}|${profile.name}|${profile.address}|${profile.state}|'
          '${profile.latencyMs}|${profile.error}|${profile.checkedAt}|'
          '${profile.token}|'
          '${profile.connections}|${profile.refused}|${profile.quotaRefused}|'
          '${profile.maxConns}|${profile.udpAssociations}|'
          '${profile.maxUdpAssociations}|'
          '${profile.quota?.monthlyBytes}|${profile.quota?.dailyBytes}|'
          '${profile.quota?.downKbps}|${profile.quota?.upKbps}|'
          '${profile.quota?.dayUsed}|${profile.quota?.monthUsed}|'
          '${profile.quota?.exhausted}|${profile.quota?.reason}|'
          '${profile.ipv6Available}|${profile.ipv6State}',
  ].join('|');

  void _listenToStatus() {
    try {
      _statusSub = Native.statusStream().listen(
        (next) {
          // A snapshot that arrives with the window hidden is dropped: the
          // service already slows its own feed down, and marking a tree that
          // nobody sees dirty only wakes the engine for nothing.
          if (_paused) return;
          _applySnapshot(next);
        },
        onError: (Object _) {
          // The poll below is the fallback.
        },
        cancelOnError: false,
      );
    } catch (_) {
      // Same as above.
    }
  }

  Future<void> _loadDiagnostics() async {
    final results = await Future.wait([
      Native.appVersion(),
      Native.yggVersion(),
      Native.isBatteryExempt(),
      Native.hasNotificationPermission(),
      Native.readMany(const [
        _kWakeCount,
        _kWakeDay,
        _kScreenOffPauses,
        _kScreenOffDrops,
      ]),
    ]);
    appVersion = results[0] as String;
    yggVersion = results[1] as String;
    batteryExempt = results[2] as bool;
    notificationsAllowed = results[3] as bool;
    final counters = results[4] as Map<String, String>;
    wakeCount = _wakeCountToday(counters);
    screenOffPauses = int.tryParse(counters[_kScreenOffPauses] ?? '') ?? 0;
    screenOffDrops = int.tryParse(counters[_kScreenOffDrops] ?? '') ?? 0;
    notifyListeners();
  }

  /// Clears one Diagnostics counter and shows the zero at once. The service
  /// keeps counting from the same key, so the next event starts a new tally.
  Future<void> resetWakeCount() => _resetCounter(_kWakeCount);

  Future<void> resetScreenOffPauses() => _resetCounter(_kScreenOffPauses);

  Future<void> resetScreenOffDrops() => _resetCounter(_kScreenOffDrops);

  Future<void> _resetCounter(String key) async {
    await Native.write(key, '0');
    await _loadDiagnostics();
  }

  /// Re-reads the peers the service may have replaced while the UI was away and
  /// asks it to look at the live links right away. A phone that was asleep for a
  /// while comes back with a frozen supervisor thread, so without the request
  /// the latency column stays empty until the next manual refresh.
  Future<void> refreshFromStore() async {
    // Only the keys this method uses: the store also holds the catalogue, the
    // caches and the logs, and reading all of them on every return to the
    // foreground was needless work on the platform channel.
    final stored = await Native.readMany(const [
      _kPeers,
      _kPool,
      _kPeerErrors,
      _kPeersUpdated,
      _kWakeCount,
      _kWakeDay,
      _kScreenOffPauses,
      _kScreenOffDrops,
    ]);
    peers = PeerEntry.listFromJson(stored[_kPeers]);
    pool = PeerEntry.listFromJson(stored[_kPool]);
    peerErrors = PeerErrorRecord.mapFromJson(stored[_kPeerErrors]);
    peersUpdatedAt =
        DateTime.tryParse(stored[_kPeersUpdated] ?? '') ?? peersUpdatedAt;
    wakeCount = _wakeCountToday(stored);
    screenOffPauses = int.tryParse(stored[_kScreenOffPauses] ?? '') ?? 0;
    screenOffDrops = int.tryParse(stored[_kScreenOffDrops] ?? '') ?? 0;
    batteryExempt = await Native.isBatteryExempt();
    if (snapshot.isConnected) {
      // The call waits for the supervisor tick, so one poll afterwards is
      // enough to pick up the fresh peer list.
      await Native.refreshPeers();
      await _pollState();
      // The tunnel may have been through a sleep. A peer list that looked alive
      // while the overlay was dead left the resolvers marked red, and that
      // verdict would outlive the recovery for as long as the tunnel stays up.
      // One fresh check costs a round trip per resolver and runs only when the
      // window comes back.
      _dnsVerified = false;
      _dnsReadySince = DateTime.now();
    }
    // The window is on screen again: a DNS check that was skipped while it was
    // hidden can run now.
    _maybeScheduleDnsCheck();
    await applyLowBatteryMode();
    notifyListeners();
  }

  // ------------------------------------------------------------------
  // Identity
  // ------------------------------------------------------------------

  Future<Identity?> ensureIdentity() async {
    if (identity != null) return identity;
    final generated = await Native.generateIdentity();
    if (generated == null) return null;
    identity = generated;
    await Native.write(_kIdentity, _encode(generated.toJson()));
    notifyListeners();
    return generated;
  }

  // ------------------------------------------------------------------
  // Preferences
  // ------------------------------------------------------------------

  Future<void> setThemeMode(ThemeMode value) async {
    themeMode = value;
    notifyListeners();
    await Native.write(_kTheme, _themeCode(value));
  }

  Future<void> setCountry(String slug) async {
    countrySlug = slug;
    notifyListeners();
    await Native.write(_kCountry, slug);
  }

  Future<void> saveSettings(AppSettings next) async {
    settings = next;
    notifyListeners();
    await Native.write(_kSettings, _encode(next.toJson()));
  }

  Future<void> setOnboarded() async {
    onboarded = true;
    notifyListeners();
    await Native.write(_kOnboarded, '1');
  }

  /// Remembers that the browser hint was dismissed for good.
  Future<void> dismissBrowserHint() async {
    if (browserHintDismissed) return;
    browserHintDismissed = true;
    notifyListeners();
    await Native.write(_kBrowserHintOff, '1');
  }

  /// Persists the automatic update-check preference.
  Future<void> saveUpdateCheck(bool enabled) async {
    updateCheckEnabled = enabled;
    notifyListeners();
    await Native.write(_kUpdateCheck, enabled ? '1' : '');
  }

  /// Runs a release check. Throws [UpdateCheckException] when it fails. On
  /// success [availableUpdate] holds the newer release, or null when the app is
  /// up to date.
  Future<UpdateInfo?> checkForUpdate() async {
    if (updateCheckInFlight) return availableUpdate;
    updateCheckInFlight = true;
    notifyListeners();
    try {
      if (appVersion.isEmpty) {
        appVersion = await Native.appVersion();
      }
      final update = await _updates.checkForUpdate(currentVersion: appVersion);
      availableUpdate = update;
      return update;
    } finally {
      updateCheckInFlight = false;
      notifyListeners();
    }
  }

  /// Startup check. Announces a newer release once per version, and only when
  /// the user turned the automatic check on.
  Future<UpdateInfo?> checkForUpdateOnStart() async {
    if (!updateCheckEnabled) return null;
    try {
      final update = await checkForUpdate();
      if (update == null || update.version == _lastNotifiedVersion) return null;
      return update;
    } catch (_) {
      // A failed startup check is silent: it must not interrupt the tunnel.
      // The manual "Check for updates now" reports the error instead.
      return null;
    }
  }

  /// Remembers the release the user was already shown, so the same version is
  /// not announced on every start.
  Future<void> markUpdateNotified(UpdateInfo info) async {
    _lastNotifiedVersion = info.version;
    await Native.write(_kUpdateNotified, info.version);
  }

  Future<void> refreshBattery() async {
    batteryExempt = await Native.isBatteryExempt();
    notificationsAllowed = await Native.hasNotificationPermission();
    await applyLowBatteryMode();
    notifyListeners();
  }

  /// The counter the service keeps is per calendar day; a value from an older
  /// day means no wake-up happened today.
  static int _wakeCountToday(Map<String, String> stored) {
    final now = DateTime.now();
    final today =
        '${now.year.toString().padLeft(4, '0')}-'
        '${now.month.toString().padLeft(2, '0')}-'
        '${now.day.toString().padLeft(2, '0')}';
    if (stored[_kWakeDay] != today) return 0;
    return int.tryParse(stored[_kWakeCount] ?? '') ?? 0;
  }

  /// Turns "Save battery" on by itself when the phone is about to run flat.
  ///
  /// The switch is a user setting, so the automatic change happens once per
  /// discharge: the stored flag is cleared as soon as the phone is charging
  /// again, which makes the next low battery start a new round instead of
  /// fighting a switch the user turned off in the meantime.
  Future<void> applyLowBatteryMode() async {
    final state = await Native.batteryState();
    if (state.level < 0) return;
    if (state.charging) {
      if (await Native.read(_kEnergyAuto) == '1') {
        await Native.write(_kEnergyAuto, '');
      }
      return;
    }
    if (state.level > _lowBatteryPercent) return;
    if (settings.energySaving) return;
    if (await Native.read(_kEnergyAuto) == '1') return;
    await Native.write(_kEnergyAuto, '1');
    await saveSettings(settings.copyWith(energySaving: true));
  }

  // ------------------------------------------------------------------
  // Tunnel
  // ------------------------------------------------------------------

  /// The "Connect on launch" switch: brings the tunnel up once when the app
  /// opens. A tunnel that is already up (started at boot or kept by the
  /// service) is left alone. The caller runs it after the first frame, so the
  /// VPN consent dialog has a window behind it.
  Future<void> connectOnLaunchIfNeeded() async {
    if (_launchConnectDone) return;
    _launchConnectDone = true;
    if (!settings.connectOnLaunch || peers.isEmpty) return;
    final current = await Native.getState();
    if (current != null && !current.isDisconnected) return;
    await connect();
  }

  Future<bool> connect() async {
    if (peers.isEmpty) {
      lastError = 'errorNoPeers';
      notifyListeners();
      return false;
    }
    if (connecting) return false;
    // The Android permission dialog and the service start can take a moment;
    // from this point the UI already knows the work has begun.
    connecting = true;
    lastError = null;
    notifyListeners();
    try {
      // Android 13+ hides the foreground-service notification without the
      // runtime permission, which makes a working tunnel look dead. Ask once,
      // without blocking the connect itself.
      if (!notificationsAllowed) {
        unawaited(Native.requestNotifications());
      }
      // A discovery can still be dialling dozens of nodes on the bridge thread;
      // the tunnel comes first and the probe stops after its current round.
      if (probing) cancelProbe();
      final granted = await Native.prepare();
      if (!granted) {
        lastError = 'errorVpnPermission';
        return false;
      }
      if (identity == null) {
        await ensureIdentity();
      }
      if (identity == null) {
        lastError = 'errorIdentityMissing';
        return false;
      }
      await Native.applyPeers(peers, pool);
      if (!await Native.connect()) {
        // Android refused the service (or the command never arrived). Without
        // this the button stayed busy and nothing was ever reported.
        lastError = 'errorConnectCommand';
        return false;
      }
      appliedSplitApps = [...settings.splitApps];
      appliedSplitEnabled = settings.splitEnabled;
      appliedExitSignature = _exitSignatureOf(settings);
      // Wait for the first sign of life so the caller (and the split-tunnel
      // restart) sees a real transition instead of a still-disconnected state.
      for (var attempt = 0; attempt < 30; attempt++) {
        await Future<void>.delayed(const Duration(milliseconds: 120));
        final next = await Native.getState();
        if (next == null) continue;
        if (!next.isDisconnected) {
          _applySnapshot(next);
          break;
        }
        if (next.error != null && next.error!.isNotEmpty) {
          lastError = _errorKeyFor(next.error!);
          return false;
        }
      }
      return true;
    } finally {
      connecting = false;
      notifyListeners();
      unawaited(_pollState());
    }
  }

  static String _errorKeyFor(String code) => switch (code) {
    'no_peers' => 'errorNoPeers',
    'identity_missing' => 'errorIdentityMissing',
    'node_start' => 'errorNodeStart',
    'vpn_permission' => 'errorVpnPermission',
    'vpn_taken_over' => 'errorTakenOver',
    _ => 'errorGeneric',
  };

  Future<void> disconnect() async {
    if (_disconnecting) return;
    _disconnecting = true;
    try {
      await Native.disconnect();
      // The service releases the node, the tunnel and the supervisor on its own
      // thread. Waiting for the "disconnected" snapshot here means the next tap
      // of the button sees the real state instead of a stale "connected".
      for (var attempt = 0; attempt < 25; attempt++) {
        final next = await Native.getState();
        if (next == null) {
          await Future<void>.delayed(const Duration(milliseconds: 200));
          continue;
        }
        _applySnapshot(next);
        if (next.isDisconnected) return;
        await Future<void>.delayed(const Duration(milliseconds: 200));
      }
    } finally {
      _disconnecting = false;
    }
  }

  Future<void> toggle() async {
    if (connecting || _disconnecting) return;
    if (isConnected || isBusy) {
      await disconnect();
      return;
    }
    // The UI can lag behind the service (a snapshot lost while the app was in
    // the background). Reading the live state first keeps a tap on the button
    // from restarting a tunnel that is already up instead of stopping it.
    final live = await Native.getState();
    if (live != null) _applySnapshot(live);
    final current = live ?? snapshot;
    if (current.isConnected || current.isBusy) {
      await disconnect();
    } else {
      await connect();
    }
  }

  /// Drops the tunnel and brings it up again, waiting until the service has
  /// actually released it and until the new tunnel is really connected. Used
  /// after the split-tunnelling list changes: the service reads that list only
  /// when it starts.
  Future<bool> reconnect() async {
    // A previous connect or disconnect may still be running: wait for it
    // instead of failing with a misleading message.
    for (var attempt = 0; attempt < 50 && (isBusy || connecting); attempt++) {
      await Future<void>.delayed(const Duration(milliseconds: 200));
      final next = await Native.getState();
      if (next != null) _applySnapshot(next);
    }
    await disconnect();
    var disconnected = false;
    for (var attempt = 0; attempt < 50; attempt++) {
      await Future<void>.delayed(const Duration(milliseconds: 200));
      final next = await Native.getState();
      if (next == null) continue;
      _applySnapshot(next);
      if (next.isDisconnected) {
        disconnected = true;
        break;
      }
    }
    if (!disconnected) {
      lastError = 'reconnectFailed';
      notifyListeners();
      return false;
    }
    // The service calls `stopSelf()` right after it reports "disconnected", so
    // a start command sent in that instant can be lost.
    await Future<void>.delayed(const Duration(milliseconds: 500));
    if (!await connect()) {
      lastError ??= 'reconnectFailed';
      notifyListeners();
      return false;
    }
    // `connect` only proves that the start command was accepted; the split
    // list is applied when the service reaches "connected".
    for (var attempt = 0; attempt < 80; attempt++) {
      await Future<void>.delayed(const Duration(milliseconds: 250));
      final next = await Native.getState();
      if (next == null) continue;
      _applySnapshot(next);
      if (next.isConnected && !next.isBusy) return true;
      if (next.isDisconnected && next.error != null && next.error!.isNotEmpty) {
        lastError = _errorKeyFor(next.error!);
        notifyListeners();
        return false;
      }
    }
    lastError = 'reconnectFailed';
    notifyListeners();
    return false;
  }

  Future<void> retryPeersNow() async {
    await Native.applyPeers(peers, pool);
  }

  /// Asks the service to re-read the live peer state immediately and waits for
  /// the check to finish, so the list is fresh when the caller shows its
  /// confirmation. Returns false when the tunnel is not running.
  Future<bool> refreshPeers() async {
    final ok = await Native.refreshPeers();
    await _pollState();
    // The button may have just recreated the links, so a resolver that was
    // marked red before that says nothing about the tunnel now. One fresh check
    // makes the list agree with the recovered overlay.
    _dnsVerified = false;
    _dnsReadySince = DateTime.now();
    _maybeScheduleDnsCheck();
    return ok;
  }

  // ------------------------------------------------------------------
  // Exit node
  // ------------------------------------------------------------------

  /// The exit state the UI should show: the measured one while the tunnel is
  /// up, otherwise a state derived from the stored configuration.
  ExitStatus get exitStatus {
    final checked = _exitChecked;
    if (checked != null) return _namedExitStatus(checked);
    if (snapshot.isConnected && snapshot.exit.updatedAt > 0) {
      return _namedExitStatus(snapshot.exit);
    }
    final activeId = settings.exitActiveProfile?.id ?? '';
    return ExitStatus(
      enabled: settings.exitActive,
      state: !settings.exitEnabled
          ? 'off'
          : settings.exitProfiles.isEmpty
          ? 'no_profile'
          : 'unknown',
      activeId: activeId,
      fallbackDirect: settings.exitFallbackDirect,
      profiles: [
        for (final profile in settings.exitProfiles)
          ExitProfileStatus(
            id: profile.id,
            name: profile.name,
            address: profile.address,
          ),
      ],
    );
  }

  /// The bridge reports the names it received with the last configuration, so a
  /// renamed profile would keep its old name until the tunnel reconnects. The
  /// stored list is the source of truth for the UI.
  ExitStatus _namedExitStatus(ExitStatus status) {
    if (settings.exitProfiles.isEmpty) return status;
    final names = {
      for (final profile in settings.exitProfiles) profile.id: profile.name,
    };
    var changed = false;
    final profiles = <ExitProfileStatus>[];
    for (final profile in status.profiles) {
      final name = names[profile.id];
      if (name != null && name.isNotEmpty && name != profile.name) {
        profiles.add(profile.copyWith(name: name));
        changed = true;
      } else {
        profiles.add(profile);
      }
    }
    // The UDP association remembers the profile it was created with, so a
    // rename would leave its own name stale even when the profile list above
    // is already correct.
    var udp = status.udp;
    final udpName = names[udp.profileId];
    if (udpName != null && udpName.isNotEmpty && udpName != udp.profileName) {
      udp = udp.copyWith(profileName: udpName);
      changed = true;
    }
    if (!changed) return status;
    return ExitStatus(
      enabled: status.enabled,
      state: status.state,
      activeId: status.activeId,
      fallbackDirect: status.fallbackDirect,
      profiles: profiles,
      udp: udp,
      updatedAt: status.updatedAt,
    );
  }

  /// The name to show for a profile reported by the bridge. The self-checks
  /// carry the name the bridge knew when the check ran; a profile renamed in
  /// the app keeps its id, so the stored list wins.
  String exitProfileName(String profileId, String fallback) {
    for (final profile in settings.exitProfiles) {
      if (profile.id == profileId && profile.name.isNotEmpty) {
        return profile.name;
      }
    }
    return fallback;
  }

  /// Moves API tokens and the DNS resolver learned by the bridge into the
  /// profiles. The bridge gets a token when an exit issues it at registration,
  /// or fetches it from `/v1/token` when a profile predates the token scheme;
  /// the status JSON carries it back here so it survives a restart and is sent
  /// on every poll. The same answer carries the resolver the exit publishes,
  /// so a profile imported before DNS was enabled starts offering the "DNS
  /// exit node" switch without a new invite.
  void _adoptExitStatus(ExitStatus? status) {
    if (status == null || status.profiles.isEmpty) return;
    // A resolver that was still loading its chain when the last DNS check ran
    // is not dead. Once the exit reports it ready, the check is repeated by
    // itself, at most every half a minute: the user must not press "Check now"
    // to see a working DNS.
    final active = status.active;
    if (active != null &&
        active.dnsState == 'ready' &&
        settings.exitDnsEnabled &&
        dnsReady &&
        dnsChecks[exitDnsServer]?.ok == false &&
        DateTime.now().difference(_lastExitDnsRetry) >
            const Duration(seconds: 30)) {
      _lastExitDnsRetry = DateTime.now();
      unawaited(verifyDns());
    }
    var changed = false;
    final next = <ExitProfile>[];
    for (final profile in settings.exitProfiles) {
      var updated = profile;
      for (final item in status.profiles) {
        if (item.id != profile.id) continue;
        if (item.token.isNotEmpty && item.token != updated.token) {
          updated = updated.copyWith(token: item.token);
        }
        if (item.dnsKnown) {
          if (item.dnsAddress.isNotEmpty &&
              (item.dnsAddress != updated.dnsAddress ||
                  item.dnsPort != updated.dnsPort)) {
            updated = updated.copyWith(
              dnsAddress: item.dnsAddress,
              dnsPort: item.dnsPort > 0 ? item.dnsPort : 53,
            );
          } else if (item.dnsAddress.isEmpty && updated.dnsAddress.isNotEmpty) {
            // The exit sent capabilities and they say "no DNS": the old
            // resolver is gone, so the switch must not offer a dead server.
            updated = updated.copyWith(dnsAddress: '', dnsPort: 53);
          }
        }
        break;
      }
      if (!identical(updated, profile)) changed = true;
      next.add(updated);
    }
    if (!changed) return;
    // The same call keeps the DNS list in step with the new resolver: with the
    // "DNS exit node" switch on, a profile that learned its resolver from the
    // status API is added to the list at once.
    unawaited(saveExitProfiles(next));
  }

  /// True when the running tunnel was created with a different split-tunnel
  /// configuration than the one stored in the settings. Android reads the
  /// allow list only when the VPN interface is created, so a change needs a
  /// reconnect; the Apps tab shows the warning and the restart button.
  bool get splitChangesPending {
    if (appliedSplitEnabled != settings.splitEnabled) return true;
    if (!settings.splitEnabled) return false;
    final applied = appliedSplitApps.toSet();
    final wanted = settings.splitApps.toSet();
    return applied.length != wanted.length || !applied.containsAll(wanted);
  }

  bool get exitChangesPending =>
      snapshot.isConnected &&
      !_exitApplyInFlight &&
      appliedExitSignature.isNotEmpty &&
      appliedExitSignature != _exitSignatureOf(settings);

  /// Rebuilds the tunnel when the exit settings changed while the user was on
  /// the exit screen. The screen calls this as it closes: there is no separate
  /// Reconnect button, the change is applied on the way out.
  Future<void> applyPendingExitChanges() async {
    if (!exitChangesPending) return;
    await reconnect();
  }

  static String _exitSignatureOf(AppSettings value) => [
    value.exitEnabled,
    value.exitActiveId,
    value.exitFallbackDirect,
    value.exitLocalDns,
    value.exitUdp,
    ...value.exitDnsServers,
    ...value.exitLocalDnsServers,
    value.dnsMode,
    ...value.dnsServers,
    for (final profile in value.exitProfiles)
      '${profile.id}|${profile.address}|${profile.socksPort}|${profile.apiPort}',
  ].join('|');

  Future<void> setExitEnabled(bool enabled) async {
    if (enabled && settings.exitProfiles.isEmpty) {
      lastError = 'exitNoProfiles';
      notifyListeners();
      return;
    }
    if (settings.exitEnabled == enabled) return;
    if (enabled) {
      // Turning the exit on brings back what the user removed while it was
      // off: the pinned peer and the resolver the "DNS exit node" switch owns.
      var servers = [...settings.dnsServers];
      final resolver = exitDnsServer;
      if (settings.exitDnsEnabled &&
          resolver.isNotEmpty &&
          !servers.contains(resolver)) {
        servers = _exitDnsFirst([...servers, resolver], resolver);
      }
      await saveSettings(
        settings.copyWith(
          exitEnabled: true,
          exitPeerHidden: false,
          exitDnsHidden: false,
          dnsServers: servers,
        ),
      );
      await _syncExitPeers(settings.exitProfiles);
    } else {
      await saveSettings(settings.copyWith(exitEnabled: false));
    }
    if (snapshot.isConnected) await reconnect();
  }

  /// Removes the pinned peer of the exit node from the active list while the
  /// exit is off. The peer comes back the moment the exit is switched on.
  Future<void> dismissExitPeer() async {
    if (settings.exitPeerHidden) return;
    await saveSettings(settings.copyWith(exitPeerHidden: true));
    await _syncExitPeers(settings.exitProfiles);
  }

  /// Removes the resolver of the exit node from the tunnel list while the exit
  /// is off. The "DNS exit node" switch stays on: turning the exit on adds the
  /// resolver back.
  Future<void> dismissExitDns() async {
    final server = exitDnsServer;
    if (server.isEmpty) return;
    await saveSettings(
      settings.copyWith(
        exitDnsHidden: true,
        dnsServers: [
          for (final item in settings.dnsServers)
            if (item != server) item,
        ],
      ),
    );
  }

  Future<void> setExitFallbackDirect(bool value) =>
      saveSettings(settings.copyWith(exitFallbackDirect: value));

  /// The label the client asks the exit node to show. Empty means "let the
  /// service use the device name", which is also the default when the switch is
  /// off. The server enforces the same 32-character limit.
  String get _exitLabel {
    final name = settings.exitNodeName.trim();
    if (!settings.exitNodeNameEnabled || name.isEmpty) return '';
    return _truncateLabel(name);
  }

  /// Counts characters, not UTF-16 units, so an emoji label is not cut in half.
  static String _truncateLabel(String value) {
    final runes = value.runes.toList();
    if (runes.length <= 32) return value;
    return String.fromCharCodes(runes.take(32));
  }

  /// Stores the "My name on exit node" preference and pushes it to a running
  /// exit node at once. A registration with an empty invite is the update path
  /// for a client that is already allowlisted.
  Future<void> setExitNodeName({
    required bool enabled,
    required String name,
  }) async {
    final next = _truncateLabel(name.trim());
    await saveSettings(
      settings.copyWith(exitNodeNameEnabled: enabled, exitNodeName: next),
    );
    if (!snapshot.isConnected) return;
    final profile = settings.exitActiveProfile;
    if (profile == null) return;
    await Native.registerExit(
      profileId: profile.id,
      invite: '',
      label: _exitLabel,
    );
    notifyListeners();
  }

  Future<void> setExitLocalDns(bool value) =>
      saveSettings(settings.copyWith(exitLocalDns: value));

  /// Adds or removes the resolver published by the active exit node. Turning
  /// the switch on also selects Yggdrasil DNS: the system resolver would ignore
  /// the list. The server is checked right away when the tunnel is up.
  ///
  /// The switch stores the user's intent even when the exit node does not
  /// publish a resolver yet: the resolver is added as soon as the status API
  /// reports one, and turning the switch off removes it again. Without a
  /// resolver nothing else changes.
  Future<void> setExitDns(bool value) async {
    final server = exitDnsServer;
    var servers = [...settings.dnsServers];
    if (server.isNotEmpty) {
      if (value) {
        if (!servers.contains(server)) servers.add(server);
        servers = _exitDnsFirst(servers, server);
      } else {
        servers.remove(server);
      }
    }
    final modeChanged =
        value && server.isNotEmpty && settings.dnsMode == DnsMode.system;
    await saveSettings(
      settings.copyWith(
        exitDnsEnabled: value,
        // The switch follows the server until the user makes the choice: a
        // later profile that publishes a resolver no longer turns it on.
        exitDnsTouched: true,
        dnsServers: servers,
        dnsMode: modeChanged ? DnsMode.yggdrasil : settings.dnsMode,
      ),
    );
    if (modeChanged) {
      resetDnsVerification();
    } else if (value && server.isNotEmpty) {
      unawaited(checkDnsServer(server));
    }
  }

  /// Turns the UDP relay of the exit on or off. The bridge opens its SOCKS5
  /// association once, when the tunnel starts, so a running tunnel would keep
  /// the old mode until the next connect: the switch rebuilds it right away.
  /// Returns true when a restart was needed and the tunnel came back up.
  Future<bool> setExitUdp(bool value) async {
    if (settings.exitUdp == value) return false;
    await saveSettings(settings.copyWith(exitUdp: value));
    if (!snapshot.isConnected) return false;
    return reconnect();
  }

  Future<void> setExitDnsServers(List<String> servers) =>
      saveSettings(settings.copyWith(exitDnsServers: servers));

  Future<void> setExitLocalDnsServers(List<String> servers) =>
      saveSettings(settings.copyWith(exitLocalDnsServers: servers));

  Future<void> setExitActive(String id) async {
    if (settings.exitActiveId == id) return;
    final next = settings.exitProfiles.where((profile) => profile.id == id);
    if (next.isEmpty) return;
    // The resolver of the exit node follows the active profile: a server the
    // switch put in the list is replaced with the resolver of the new node.
    final previous = exitDnsServer;
    var servers = [...settings.dnsServers];
    final replacement = next.first.dnsServer;
    if (settings.exitDnsEnabled) {
      if (previous.isNotEmpty) servers.remove(previous);
      if (replacement.isNotEmpty) {
        if (!servers.contains(replacement)) servers.add(replacement);
        servers = _exitDnsFirst(servers, replacement);
      }
    } else if (previous.isNotEmpty && servers.contains(previous)) {
      servers.remove(previous);
      if (replacement.isNotEmpty) servers.add(replacement);
    }
    // The resolver that came with the new node has no result yet: it has to be
    // measured through the tunnel after the switch, or the DNS tab would show
    // the row without a state while every other server is checked.
    final checkNewDns =
        replacement.isNotEmpty &&
        replacement != previous &&
        servers.contains(replacement);
    // The selected node is the only exit the tunnel uses: the pinned peer and
    // the forwarder follow the switch at once, so public traffic moves to the
    // new node without waiting for a reconnect. The banner stays hidden while
    // this runs, otherwise it would flash on every switch.
    _exitApplyInFlight = true;
    try {
      await saveSettings(
        settings.copyWith(exitActiveId: id, dnsServers: servers),
      );
      await _syncExitPeers(settings.exitProfiles);
      unawaited(_resolveExitCountries());
      if (await applyExitConfig()) {
        _exitChecked = await Native.exitStatus() ?? _exitChecked;
        if (checkNewDns) unawaited(_checkSwitchedExitDns(replacement));
      }
    } finally {
      _exitApplyInFlight = false;
      notifyListeners();
    }
  }

  /// The resolvers the exit profiles publish. Used to keep the tunnel list in
  /// step with the profile list.
  static Set<String> _exitDnsAddresses(Iterable<ExitProfile> profiles) => {
    for (final profile in profiles)
      if (profile.hasDns) profile.dnsServer,
  };

  /// Puts [server] in front of the tunnel list: the resolver of the exit node
  /// answers the in-network names first, and the Settings tab shows it at the
  /// top of the "In use" block.
  static List<String> _exitDnsFirst(List<String> servers, String server) {
    if (server.isEmpty ||
        !servers.contains(server) ||
        servers.first == server) {
      return servers;
    }
    return [
      server,
      for (final item in servers)
        if (item != server) item,
    ];
  }

  /// Applies the "DNS exit node" order to a stored configuration. Older builds
  /// appended the resolver to the list, so an upgrade moves it to the front
  /// once instead of waiting for the next profile switch.
  static AppSettings _withExitDnsFirst(AppSettings value) {
    if (!value.exitDnsEnabled || value.dnsMode == DnsMode.system) return value;
    final profile = value.exitActiveProfile;
    if (profile == null || !profile.hasDns) return value;
    final servers = _exitDnsFirst(value.dnsServers, profile.dnsServer);
    if (identical(servers, value.dnsServers)) return value;
    return value.copyWith(dnsServers: servers);
  }

  Future<void> saveExitProfiles(List<ExitProfile> profiles) async {
    var activeId = settings.exitActiveId;
    if (!profiles.any((profile) => profile.id == activeId)) {
      activeId = profiles.isEmpty ? '' : profiles.first.id;
    }
    // An exit node that publishes a resolver turns the "DNS exit node" switch
    // on by itself, so a server installed with the Alfis DNS is used without
    // a trip to the settings. The switch follows the server only until the
    // user flips it by hand: from then on the stored choice stands.
    final learnedDns =
        !settings.exitDnsTouched &&
        !settings.exitDnsHidden &&
        profiles.any((profile) => profile.hasDns);
    final base = learnedDns && !settings.exitDnsEnabled
        ? settings.copyWith(exitDnsEnabled: true)
        : settings;
    // A resolver that belonged to a profile which is gone (or no longer
    // publishes one) leaves the list with it. When the switch was on, the
    // resolver of the profile that is active now takes its place.
    final before = _exitDnsAddresses(settings.exitProfiles);
    final after = _exitDnsAddresses(profiles);
    final previous = exitDnsServer;
    // The switch owns its resolver even before it appears in the list: a
    // profile that learns its resolver from the status API is added here. A
    // resolver the user removed while the exit was off stays out until the
    // exit is switched on.
    final dismissed = base.exitDnsHidden && !base.exitEnabled;
    final hadExitDns =
        !dismissed &&
        (base.exitDnsEnabled ||
            (previous.isNotEmpty && base.dnsServers.contains(previous)));
    final servers = [
      for (final server in base.dnsServers)
        if (!before.contains(server) || after.contains(server)) server,
    ];
    var ordered = servers;
    if (hadExitDns) {
      final active = profiles.isEmpty
          ? null
          : profiles.firstWhere(
              (profile) => profile.id == activeId,
              orElse: () => profiles.first,
            );
      final dns = active?.dnsServer ?? '';
      if (dns.isNotEmpty) {
        if (!ordered.contains(dns)) ordered = [...ordered, dns];
        ordered = _exitDnsFirst(ordered, dns);
      }
    }
    await saveSettings(
      base.copyWith(
        exitProfiles: profiles,
        exitActiveId: activeId,
        exitEnabled: exitEnabledAfter(
          base.exitProfiles,
          profiles,
          base.exitEnabled,
        ),
        dnsServers: ordered,
      ),
    );
    await _syncExitPeers(profiles);
    unawaited(_resolveExitCountries());
  }

  /// Whether the exit switch is on after the profile list changed. Adding the
  /// first node turns it on: that is the moment the user asked for public
  /// traffic to go through an exit. Removing the last node turns it off, since
  /// there is nothing left to route through. In every other case the user's
  /// own choice of the switch stands.
  static bool exitEnabledAfter(
    List<ExitProfile> before,
    List<ExitProfile> after,
    bool current,
  ) {
    if (after.isEmpty) return false;
    return before.isEmpty || current;
  }

  /// Keeps the peer list in step with the exit profiles. Only the profile that
  /// is selected gets a pinned peer: the tunnel talks to the exit node it
  /// actually uses, and a node that is not selected must not be dialled at all.
  /// The pinned entry is never removed by the supervisor or by "Clear".
  Future<void> _syncExitPeers(List<ExitProfile> profiles) async {
    final active = _activeExitProfile(profiles);
    final wanted = <String>{};
    final uri = active?.peer.trim() ?? '';
    // A peer the user removed while the exit was off stays out of the list
    // until the exit is switched on again. While the exit is on, its peer is
    // pinned and cannot be removed: the exit needs that link.
    final hidden = !settings.exitEnabled && settings.exitPeerHidden;
    if (uri.isNotEmpty && !hidden) wanted.add(uri);
    // Every exit host stays out of the public pool: the node reaches those
    // servers through the pinned link, not as ordinary mesh peers.
    final exitHosts = {
      for (final profile in profiles)
        if (profile.peer.trim().isNotEmpty) _hostOf(profile.peer),
    };

    final seen = <String>{};
    final pinned = <PeerEntry>[];
    final others = <PeerEntry>[];
    for (final peer in peers) {
      if (peer.pinned) {
        if (!wanted.contains(peer.uri) || !seen.add(peer.uri)) continue;
        final geo = _exitGeo[_hostOf(peer.uri)];
        pinned.add(
          peer.country.isEmpty && geo != null
              ? peer.copyWith(country: geo.country, city: geo.city)
              : peer,
        );
      } else {
        others.add(peer);
      }
    }
    if (!hidden && uri.isNotEmpty && seen.add(uri)) {
      final geo = _exitGeo[_hostOf(uri)];
      final entry = PeerEntry(
        uri: uri,
        country: geo?.country ?? '',
        city: geo?.city ?? '',
        pinned: true,
      );
      // A manually added copy of the same server is replaced, so the pinned
      // URI (with the key of the exit node) is the one that gets dialled.
      final index = others.indexWhere(
        (peer) => _hostOf(peer.uri) == _hostOf(uri),
      );
      if (index >= 0) others.removeAt(index);
      pinned.add(entry);
    }
    // The pinned exit peer comes first: the node dials the direct link before
    // the public pool, and the list shows it at the top.
    final next = [...pinned, ...others];

    var same = next.length == peers.length;
    if (same) {
      for (var i = 0; i < next.length; i++) {
        if (next[i].uri != peers[i].uri ||
            next[i].pinned != peers[i].pinned ||
            next[i].country != peers[i].country) {
          same = false;
          break;
        }
      }
    }
    if (same) return;

    peers = next;
    pool = [
      for (final peer in pool)
        if (!exitHosts.contains(_hostOf(peer.uri))) peer,
    ];
    await _persistPeers();
  }

  /// The profile the tunnel uses: the stored selection, or the first profile
  /// when the id matches none. The bridge applies the same fallback.
  ExitProfile? _activeExitProfile(List<ExitProfile> profiles) {
    if (profiles.isEmpty) return null;
    for (final profile in profiles) {
      if (profile.id == settings.exitActiveId) return profile;
    }
    return profiles.first;
  }

  /// Fills in the country of the pinned exit peer.
  ///
  /// The public catalogue carries the country of every peer it lists, but the
  /// exit node is not in that list: its address comes from the invite. The
  /// lookup asks a GeoIP service about the server address itself, so the flag
  /// in the peer list shows where the exit server is.
  Future<void> _resolveExitCountries() async {
    final pending = [
      for (final peer in peers)
        if (peer.pinned &&
            peer.country.isEmpty &&
            !_exitGeo.containsKey(_hostOf(peer.uri)))
          peer,
    ];
    if (pending.isEmpty) return;
    var changed = false;
    for (final peer in pending) {
      final host = _hostOf(peer.uri);
      if (host.isEmpty) continue;
      // A Yggdrasil address has no country of its own: the GeoIP services
      // cannot place it, and the peer link always carries the real transport
      // address.
      if (host.contains(':')) continue;
      final geo = await _geoIp.lookupAddress(host);
      if (geo == null || geo.countrySlug.isEmpty) continue;
      // Only a success is remembered: an exit node added while the network was
      // down gets another try instead of a blank flag for the whole session.
      _exitGeo[host] = (country: geo.countrySlug, city: geo.city);
      peers = [
        for (final item in peers)
          if (item.uri == peer.uri)
            item.copyWith(country: geo.countrySlug, city: geo.city)
          else
            item,
      ];
      changed = true;
    }
    if (!changed) return;
    notifyListeners();
    await _persistPeers();
  }

  Future<void> addExitProfile(ExitProfile profile) async {
    final next = [...settings.exitProfiles];
    final index = next.indexWhere(
      (item) =>
          item.id == profile.id ||
          (item.address == profile.address &&
              item.socksPort == profile.socksPort),
    );
    if (index >= 0) {
      final previous = next[index];
      // A link or a QR code carries the invite, not the API token the exit
      // issued to this node: importing the same server again must not throw
      // the token away, or the bridge would have to ask for a new one.
      next[index] = previous.token.isNotEmpty && profile.token.isEmpty
          ? profile.copyWith(token: previous.token)
          : profile;
    } else {
      next.add(profile);
    }
    await saveExitProfiles(next);
  }

  Future<void> updateExitProfile(ExitProfile profile) async {
    final next = [
      for (final item in settings.exitProfiles)
        if (item.id == profile.id) profile else item,
    ];
    await saveExitProfiles(next);
  }

  Future<void> removeExitProfile(String id) async {
    final next = [
      for (final profile in settings.exitProfiles)
        if (profile.id != id) profile,
    ];
    await saveExitProfiles(next);
  }

  Future<void> reorderExitProfiles(int oldIndex, int newIndex) async {
    final list = [...settings.exitProfiles];
    if (oldIndex < 0 || oldIndex >= list.length) return;
    final target = newIndex.clamp(0, list.length - 1);
    if (target == oldIndex) return;
    final item = list.removeAt(oldIndex);
    list.insert(target, item);
    await saveExitProfiles(list);
  }

  /// Rebuilds the forwarder with the stored exit configuration. Needed before a
  /// registration: the running bridge only knows the profiles from the last
  /// connect. Returns true when a running forwarder was rebuilt.
  Future<bool> applyExitConfig() async {
    if (!snapshot.isConnected) return false;
    final applied = await Native.applyExitConfig();
    // The rebuilt forwarder carries the stored configuration, so the warning
    // about pending exit changes must go away without a full reconnect.
    if (applied) appliedExitSignature = _exitSignatureOf(settings);
    return applied;
  }

  /// Redeems the invite of every profile that carries one but has no token
  /// yet. A profile imported from a QR code while the tunnel was down is only
  /// stored: the registration needs Yggdrasil, so it cannot run at that
  /// moment. The service then sends its own refresh with an empty invite,
  /// which the exit refuses for an address that is not allowlisted yet, and
  /// the profile stays without API access. This runs as soon as the tunnel
  /// carries traffic, and retries while the exit peer finishes its handshake.
  Future<void> _redeemPendingInvites() async {
    if (_redeemingInvites) return;
    _redeemingInvites = true;
    try {
      for (var attempt = 0; attempt < 20; attempt++) {
        if (!snapshot.isConnected) return;
        final pending = [
          for (final profile in settings.exitProfiles)
            if (profile.invite.trim().isNotEmpty &&
                profile.token.trim().isEmpty &&
                !_settledInvites.contains(_inviteKey(profile)))
              profile,
        ];
        if (pending.isEmpty) return;
        var progressed = false;
        for (final profile in pending) {
          if (!snapshot.isConnected) return;
          final result = await Native.registerExit(
            profileId: profile.id,
            invite: profile.invite.trim(),
            label: _exitLabel,
          );
          if (result == null) continue;
          if (result.ok) {
            progressed = true;
            _settledInvites.add(_inviteKey(profile));
            final dns = result.dnsAddress;
            if (result.token.isNotEmpty ||
                (dns.isNotEmpty && dns != profile.dnsAddress)) {
              await updateExitProfile(
                profile.copyWith(
                  token: result.token.isNotEmpty ? result.token : null,
                  dnsAddress: dns.isNotEmpty ? dns : null,
                  dnsPort: result.dnsPort > 0 ? result.dnsPort : null,
                ),
              );
            }
            _exitChecked = await Native.exitStatus();
            notifyListeners();
            continue;
          }
          switch (result.error) {
            case 'invite_invalid':
            case 'invite_expired':
            case 'invite_used':
            case 'allowlist_full':
              // The server will never accept this token: asking again only
              // fills its log.
              _settledInvites.add(_inviteKey(profile));
          }
        }
        if (progressed) continue;
        await Future<void>.delayed(const Duration(seconds: 3));
      }
    } finally {
      _redeemingInvites = false;
    }
  }

  /// The retry marker is the pair, not the profile: a new invite entered by
  /// hand for the same node has to be tried again.
  static String _inviteKey(ExitProfile profile) =>
      '${profile.id}|${profile.invite.trim()}';

  /// Redeems an invite on [profile]. The profile is stored first so the bridge
  /// can find it, then the request goes through the live tunnel.
  Future<ExitRegistration> registerExit(
    ExitProfile profile,
    String invite,
  ) async {
    final token = invite.trim();
    if (token.isEmpty) {
      return const ExitRegistration(error: 'invite_missing');
    }
    await addExitProfile(profile.copyWith(invite: token));
    if (!snapshot.isConnected) {
      return const ExitRegistration(error: 'vpn_not_running');
    }
    await applyExitConfig();
    final result =
        await Native.registerExit(
          profileId: profile.id,
          invite: token,
          label: _exitLabel,
        ) ??
        const ExitRegistration(error: 'native_error');
    if (result.ok) {
      final dns = result.dnsAddress;
      if (result.token.isNotEmpty ||
          (dns.isNotEmpty && dns != profile.dnsAddress)) {
        await updateExitProfile(
          profile.copyWith(
            invite: token,
            token: result.token.isNotEmpty ? result.token : null,
            dnsAddress: dns.isNotEmpty ? dns : null,
            dnsPort: result.dnsPort > 0 ? result.dnsPort : null,
          ),
        );
      }
      _exitChecked = await Native.exitStatus();
    } else if (result.error == 'unreachable' ||
        result.error == 'tunnel_unavailable' ||
        result.error == 'native_error') {
      // The exit peer may still be finishing its handshake: keep trying in the
      // background instead of leaving the profile without API access.
      unawaited(_redeemPendingInvites());
    }
    notifyListeners();
    return result;
  }

  Future<ExitStatus?> refreshExitStatus() async {
    if (!snapshot.isConnected) return null;
    final status = await Native.exitStatus();
    if (status != null) {
      _adoptExitStatus(status);
      _exitChecked = status;
      notifyListeners();
    }
    return status;
  }

  /// Checks the selected exit profile. [heal] lets a failed check recreate the
  /// peer links; the automatic check that runs when the tunnel comes up passes
  /// false, because a fresh tunnel is still handshaking its exit session and a
  /// timeout there would restart the links it is waiting for.
  Future<ExitStatus?> checkExitProfiles({bool heal = true}) async {
    if (checkingExit || !snapshot.isConnected) return null;
    checkingExit = true;
    notifyListeners();
    try {
      // Only the selected profile is checked: it is the one the card shows and
      // the one carrying traffic. Checking every stored profile made one
      // silent node delay the answer of the active one.
      final status = await Native.checkExitProfiles(
        profileId: settings.exitActiveProfile?.id ?? '',
        timeoutMs: 8000,
        heal: heal,
      );
      if (status != null) {
        _adoptExitStatus(status);
        _exitChecked = status;
      }
      return status;
    } finally {
      checkingExit = false;
      notifyListeners();
    }
  }

  /// Runs the UDP relay self-check of the active exit: a DNS query through the
  /// exit and a real QUIC handshake. Returns null when the tunnel is down.
  Future<UdpProbeResult?> testExitUdp() async {
    if (testingUdp || !snapshot.isConnected) return null;
    testingUdp = true;
    notifyListeners();
    try {
      final result = await Native.testExitUdp();
      if (result != null) {
        // The check opens a real association, so the counters moved: refresh
        // the card so the numbers match what the user just saw.
        _exitChecked = await Native.exitStatus() ?? _exitChecked;
      }
      return result;
    } finally {
      testingUdp = false;
      notifyListeners();
    }
  }

  /// Runs the IPv6 self-check of the active exit: an HTTPS request to a
  /// literal IPv6 address and an AAAA query over the UDP relay. Returns null
  /// when the tunnel is down.
  Future<Ipv6ProbeResult?> testExitIpv6() async {
    if (testingIpv6 || !snapshot.isConnected) return null;
    testingIpv6 = true;
    notifyListeners();
    try {
      final result = await Native.testExitIpv6();
      if (result != null) {
        // The check opens real connections, so the exit counters moved:
        // refresh the card so the numbers match what the user just saw.
        _exitChecked = await Native.exitStatus() ?? _exitChecked;
      }
      return result;
    } finally {
      testingIpv6 = false;
      notifyListeners();
    }
  }

  /// The address a remote service sees for this device: on the real network or
  /// through the exit node. A failure is a code in [PublicIpResult.error], so
  /// the balloon can explain what went wrong instead of showing nothing.
  Future<PublicIpResult> publicIp({required bool viaExit}) async {
    if (!viaExit) return fetchDirectIp();
    final result = await Native.exitPublicIp();
    return result ?? const PublicIpResult(via: 'exit', error: 'failed');
  }

  // ------------------------------------------------------------------
  // Peers
  // ------------------------------------------------------------------

  Future<void> _persistPeers() async {
    await Native.write(_kPeers, PeerEntry.listToJson(peers));
    await Native.write(_kPool, PeerEntry.listToJson(pool));
    await Native.applyPeers(peers, pool);
    notifyListeners();
  }

  Future<void> _persistProbe() async {
    await Native.write(
      _kPeerSnapshot,
      PeerEntry.listToJson([for (final result in probeAlive) result.toPeer()]),
    );
    if (peersUpdatedAt != null) {
      await Native.write(_kPeersUpdated, peersUpdatedAt!.toIso8601String());
    }
  }

  /// Downloads (or takes the bundled copy of) the public peer list, ranks it by
  /// distance and measures the real Yggdrasil latency in small batches.
  Future<void> probePeers({bool allowDownload = true}) async {
    if (probing) return;
    probing = true;
    _probeCancelled = false;
    lastError = null;
    probeProgress = const ProbeProgress(
      phase: 'preparing',
      tested: 0,
      total: 0,
      alive: 0,
    );
    notifyListeners();

    try {
      final geo = await _geoIp.lookup();
      if (geo != null) {
        detectedCity = geo.city;
        detectedLat = geo.lat;
        detectedLon = geo.lon;
        if (countrySlug.isEmpty && geo.countrySlug.isNotEmpty) {
          countrySlug = geo.countrySlug;
          await Native.write(_kCountry, countrySlug);
        }
      }

      probeProgress = ProbeProgress(
        phase: 'downloading',
        tested: 0,
        total: 0,
        alive: 0,
      );
      notifyListeners();

      final loaded = await _peersSource.load(allowDownload: allowDownload);
      if (loaded.peers.isEmpty) {
        lastError = 'probeNothing';
        return;
      }

      final ranked = PeersSource.rankByDistance(
        loaded.peers,
        lat: detectedLat,
        lon: detectedLon,
        countrySlug: countrySlug,
      );
      // The whole catalogue is kept: the peer browser on the Peers tab filters
      // it. The protocol probe still only walks the most promising part.
      candidates = ranked;
      final probePool = ranked.length > _probePoolSize
          ? ranked.sublist(0, _probePoolSize)
          : ranked;

      final target = (settings.peerCount * 3).clamp(6, 15);
      final session = await _probe.run(
        probePool,
        batch: settings.probeBatch,
        timeoutMs: settings.probeTimeoutMs,
        targetAlive: target,
        homeCountry: countrySlug,
        onProgress: (progress) {
          probeProgress = progress;
          notifyListeners();
        },
        isCancelled: () => _probeCancelled,
      );

      probeAlive = session.alive;
      probeResults = [...session.alive, ...session.dead];
      peersUpdatedAt = DateTime.now();
      await _persistProbe();

      // A probe is also the only way to refill the replacement pool, so the
      // spares are stored right away: otherwise the supervisor would drain the
      // pool and the user would have no way to top it up again.
      if (!_probeCancelled) {
        final activeUris = {for (final peer in peers) peer.uri};
        final activeHosts = {for (final peer in peers) _hostOf(peer.uri)};
        final spare = [
          for (final result in probeAlive)
            if (!activeUris.contains(result.uri) &&
                !activeHosts.contains(_hostOf(result.uri)))
              result.toPeer(),
        ];
        if (spare.isNotEmpty) {
          pool = spare;
          await _persistPeers();
        }
      }
    } catch (error) {
      lastError = 'errorGeneric';
    } finally {
      probing = false;
      probeProgress = null;
      notifyListeners();
    }
  }

  void cancelProbe() {
    _probeCancelled = true;
  }

  /// Downloads (or takes the bundled copy of) the public peer list and ranks it,
  /// without running the protocol probe. Used by the catalogue browser, which
  /// tests only the peers the user actually looks at.
  Future<void> loadCandidates({bool allowDownload = true}) async {
    if (loadingPeers) return;
    loadingPeers = true;
    notifyListeners();
    try {
      final loaded = await _peersSource.load(
        allowDownload: allowDownload,
        allTransports: true,
      );
      if (loaded.peers.isEmpty) {
        lastError = 'probeNothing';
        return;
      }
      candidates = PeersSource.rankByDistance(
        loaded.peers,
        lat: detectedLat,
        lon: detectedLon,
        countrySlug: countrySlug,
      );
    } catch (_) {
      lastError = 'errorGeneric';
    } finally {
      loadingPeers = false;
      notifyListeners();
    }
  }

  /// The message to show after a peer was added, or null. The notice is cleared
  /// as it is taken so it is shown once.
  String? takePeerNotice() {
    final key = peerNotice;
    peerNotice = null;
    if (key == null) return null;
    if (key == 'peerCountRaised') {
      return l10n.tf(key, [settings.peerCount]);
    }
    return l10n.t(key);
  }

  /// Measures the Yggdrasil latency of an explicit list of peers, used by the
  /// catalogue browser. Results are merged into [probeResults] so the rows keep
  /// their latency when the filters change.
  Future<void> probeUris(List<String> uris) async {
    if (uris.isEmpty || probing) return;
    probing = true;
    probingUris = uris.toSet();
    _probeCancelled = false;
    probeProgress = ProbeProgress(
      phase: 'ygg',
      tested: 0,
      total: uris.length,
      alive: 0,
    );
    notifyListeners();
    final merged = <String, ProbeResult>{
      for (final result in probeResults) result.uri: result,
    };
    try {
      var tested = 0;
      var alive = 0;
      for (var start = 0; start < uris.length; start += settings.probeBatch) {
        if (_probeCancelled) break;
        final slice = uris.skip(start).take(settings.probeBatch).toList();
        final results = await Native.probe(
          slice,
          timeoutMs: settings.probeTimeoutMs,
        );
        final byUri = {for (final result in results) result.uri: result};
        for (final uri in slice) {
          final result = byUri[uri] ?? ProbeResult(uri: uri, up: false);
          merged[uri] = result;
          if (result.up) alive++;
          tested++;
        }
        probeProgress = ProbeProgress(
          phase: 'ygg',
          tested: tested,
          total: uris.length,
          alive: alive,
        );
        notifyListeners();
      }
      probeResults = merged.values.toList();
    } finally {
      probing = false;
      probingUris = const {};
      probeProgress = null;
      notifyListeners();
    }
  }

  /// Fills the active list up to [count] peers with the fastest probed ones and
  /// puts the rest into the replacement pool.
  Future<int> addBestPeers({int? count}) async {
    final active = [...peers];
    // The target counts public peers only: the pinned exit links are always
    // there on top of the configured number.
    var target = (count ?? settings.peerCount) + pinnedPeerCount;
    final activeUris = {for (final peer in active) peer.uri};
    final activeHosts = {for (final peer in active) _hostOf(peer.uri)};
    for (final result in probeAlive) {
      if (active.length >= target) break;
      if (activeUris.contains(result.uri)) continue;
      if (!activeHosts.add(_hostOf(result.uri))) continue;
      active.add(result.toPeer());
      activeUris.add(result.uri);
    }
    final unchanged = active.length == peers.length;

    peers = active;
    pool = [
      for (final result in probeAlive)
        if (!activeUris.contains(result.uri) &&
            !activeHosts.contains(_hostOf(result.uri)))
          result.toPeer(),
    ];
    // The lists are already visible in memory: tell the UI before the store
    // round-trip, so the card fills in as soon as the probe is done.
    notifyListeners();
    if (publicPeerCount > settings.peerCount) {
      settings = settings.copyWith(peerCount: publicPeerCount);
      await Native.write(_kSettings, _encode(settings.toJson()));
      peerNotice = 'peerCountRaised';
    }
    await _persistPeers();
    return unchanged ? 0 : publicPeerCount;
  }

  /// Makes the active list the best one the last probe found without growing it.
  ///
  /// The tunnel keeps [AppSettings.peerCount] links, so the button on the
  /// Results card replaces the slowest of them instead of appending new ones:
  /// a candidate only takes the place of a peer that is measurably worse.
  /// Returns how many links changed.
  Future<int> applyBestPeers() async {
    // The setting describes public peers; the pinned exit links are extra.
    final target = settings.peerCount.clamp(1, 20) + pinnedPeerCount;
    final active = [...peers];
    final dropped = <String>{};

    // What the node reports now is the best measure; the value from the last
    // probe is the fallback, and a link with no numbers at all is the worst.
    // A pinned exit peer is never the worst link: it is not a candidate.
    double qualityOf(PeerEntry peer) {
      if (peer.pinned) return double.negativeInfinity;
      final status = statusByUri[peer.uri];
      if (status != null) {
        if (!status.up) return double.infinity;
        if (status.latencyMs > 0) return status.latencyMs;
      }
      if (peer.latencyMs > 0) return peer.latencyMs;
      return double.infinity;
    }

    final ranked = [
      for (final result in probeAlive)
        if (result.latencyMs > 0) result,
    ]..sort((a, b) => a.latencyMs.compareTo(b.latencyMs));

    var usedUris = {for (final peer in active) peer.uri};
    var usedHosts = {for (final peer in active) _hostOf(peer.uri)};
    var changes = 0;

    for (final candidate in ranked) {
      if (usedUris.contains(candidate.uri)) continue;
      if (usedHosts.contains(_hostOf(candidate.uri))) continue;

      // Below the configured size the list is simply filled up.
      if (active.length < target) {
        active.add(candidate.toPeer());
        usedUris.add(candidate.uri);
        usedHosts.add(_hostOf(candidate.uri));
        changes++;
        continue;
      }

      // The slowest link, and only when it is really worse than the candidate.
      var worstIndex = -1;
      var worstQuality = 0.0;
      for (var i = 0; i < active.length; i++) {
        if (active[i].pinned) continue;
        final quality = qualityOf(active[i]);
        if (quality <= candidate.latencyMs) continue;
        if (worstIndex < 0 || quality > worstQuality) {
          worstIndex = i;
          worstQuality = quality;
        }
      }
      if (worstIndex < 0) continue;

      final previous = active[worstIndex];
      usedUris.remove(previous.uri);
      usedHosts.remove(_hostOf(previous.uri));
      active[worstIndex] = candidate.toPeer();
      usedUris.add(candidate.uri);
      usedHosts.add(_hostOf(candidate.uri));
      dropped.add(previous.uri);
      changes++;
    }

    // More links than the setting asks for: keep the pinned exit peers and the
    // fastest of the rest.
    if (active.length > target) {
      final keptUris = {
        for (final peer in active)
          if (peer.pinned) peer.uri,
      };
      final rest = [
        for (final peer in active)
          if (!peer.pinned) peer,
      ]..sort((a, b) => qualityOf(a).compareTo(qualityOf(b)));
      for (final peer in rest) {
        if (keptUris.length >= target) break;
        keptUris.add(peer.uri);
      }
      final kept = [
        for (final peer in active)
          if (keptUris.contains(peer.uri)) peer,
      ];
      for (final peer in active) {
        if (!keptUris.contains(peer.uri)) dropped.add(peer.uri);
      }
      changes += active.length - kept.length;
      active
        ..clear()
        ..addAll(kept);
      usedUris = keptUris;
    }

    peers = active;
    pool = [
      for (final result in ranked)
        if (!usedUris.contains(result.uri) && !dropped.contains(result.uri))
          result.toPeer(),
    ];
    // The list is already visible in memory: show it before the store round-trip.
    notifyListeners();
    await _persistPeers();
    return changes;
  }

  /// Runs the discovery and adds the best nodes to the tunnel in one go. Used
  /// by the empty Active peers card on the Tunnel tab, so the user does not
  /// have to switch to Peers and press a second button there.
  Future<bool> findAndAddPeers() async {
    if (probing) return false;
    lastError = null;
    await probePeers();
    if (_probeCancelled) return false;
    if (probeAlive.isEmpty) {
      lastError ??= 'probeNothing';
      notifyListeners();
      return false;
    }
    await addBestPeers();
    return peers.isNotEmpty;
  }

  /// Downloads the public peer list in the background so the offline copy is
  /// up to date whenever the source is reachable, and fills the catalogue when
  /// nothing has been loaded in this session yet.
  Future<void> refreshPeerCache() async {
    if (_refreshingCache) return;
    _refreshingCache = true;
    try {
      final fresh = await _peersSource.download();
      if (fresh == null || fresh.isEmpty) return;
      if (candidates.isEmpty) {
        candidates = PeersSource.rankByDistance(
          PeersSource.onePerHost(fresh),
          lat: detectedLat,
          lon: detectedLon,
          countrySlug: countrySlug,
        );
        notifyListeners();
      }
    } catch (_) {
      // Offline: the stored copy stays in place.
    } finally {
      _refreshingCache = false;
    }
  }

  Future<String?> addPeer(String rawUri) async {
    final uri = rawUri.trim();
    if (!isValidPeerUri(uri)) return 'invalidUri';
    if (peers.any((peer) => peer.uri == uri)) return 'peerAlreadyExists';
    if (pool.any((peer) => peer.uri == uri)) return 'peerAlreadyExists';
    // The same server over another transport is the same connection: keep one.
    if (peers.any((peer) => _hostOf(peer.uri) == _hostOf(uri))) {
      return 'peerAlreadyExists';
    }

    PeerCandidate? match;
    for (final candidate in candidates) {
      if (candidate.uri == uri) {
        match = candidate;
        break;
      }
    }
    peers = [
      ...peers,
      PeerEntry(
        uri: uri,
        country: match?.country ?? '',
        city: match?.city ?? '',
      ),
    ];
    peerNotice = 'peerAdded';
    // Adding a peer beyond the configured size is allowed: the tunnel grows with
    // the list instead of silently ignoring the new node. The pinned exit links
    // do not count, so only a longer public list raises the setting.
    if (publicPeerCount > settings.peerCount) {
      settings = settings.copyWith(peerCount: publicPeerCount);
      await Native.write(_kSettings, _encode(settings.toJson()));
      peerNotice = 'peerCountRaised';
    }
    await _persistPeers();
    return null;
  }

  static String _hostOf(String uri) {
    final parsed = Uri.tryParse(uri);
    return (parsed?.host ?? uri).toLowerCase();
  }

  /// The node reports a configured peer without its query string: yggdrasil
  /// drops `?key=...` from the link info it keeps for the live status. Matching
  /// on scheme, host, port and path keeps a pinned exit peer connected in the UI.
  static String _peerKey(String uri) => peerKeyOf(uri);

  Future<void> removePeer(String uri) async {
    // A pinned peer belongs to an exit profile. It goes away with the profile,
    // not with a tap in the peer list.
    if (peers.any((peer) => peer.uri == uri && peer.pinned)) return;
    peers = [
      for (final peer in peers)
        if (peer.uri != uri) peer,
    ];
    _topUpFromPool();
    await _persistPeers();
  }

  Future<void> clearPeers() async {
    // Clearing the list keeps the exit nodes: they are infrastructure, not
    // candidates the user picked from the public list.
    peers = [
      for (final peer in peers)
        if (peer.pinned) peer,
    ];
    pool = const [];
    await _persistPeers();
  }

  void _topUpFromPool() {
    if (!settings.autoReplace) return;
    if (publicPeerCount >= settings.peerCount) return;
    final next = [...peers];
    final usedHosts = {for (final peer in next) _hostOf(peer.uri)};
    final remaining = <PeerEntry>[];
    var public = publicPeerCount;
    for (final candidate in pool) {
      if (public < settings.peerCount &&
          usedHosts.add(_hostOf(candidate.uri))) {
        next.add(candidate);
        public++;
      } else {
        remaining.add(candidate);
      }
    }
    peers = next;
    pool = remaining;
  }

  /// Peer statuses from the running service, keyed by URI. Both the exact URI
  /// and its query-free form are present, because the bridge reports a live
  /// peer without the `?key=...` the profile was configured with.
  ///
  /// The map is cached until the snapshot or the peer list changes: every peer
  /// row asks for its own status, and rebuilding the whole map per row made the
  /// list quadratic.
  Map<String, PeerStatus> get statusByUri {
    final cached = _peerStatusCache;
    if (cached != null && _peerStatusCacheVersion == _peerStatusVersion) {
      return cached;
    }
    final out = <String, PeerStatus>{};
    for (final status in snapshot.peers) {
      out[status.uri] = status;
      out.putIfAbsent(_peerKey(status.uri), () => status);
    }
    for (final peer in peers) {
      final status = out[_peerKey(peer.uri)];
      if (status != null) out[peer.uri] = status;
    }
    _peerStatusCache = out;
    _peerStatusCacheVersion = _peerStatusVersion;
    return out;
  }

  /// The last error the supervisor recorded for [uri], if any. The supervisor
  /// stores it under the query-free form of the URI, so a pinned exit peer is
  /// looked up both ways.
  PeerErrorRecord? peerErrorFor(String uri) =>
      peerErrors[uri] ?? peerErrors[_peerKey(uri)];

  // ------------------------------------------------------------------
  // Address book
  // ------------------------------------------------------------------

  static const List<Resource> _defaultResources = [
    Resource(
      id: 'builtin:directory',
      title: 'Yggdrasil Web directory',
      url: 'http://[21e:a51c:885b:7db0:166e:927:98cd:d186]/',
      description: 'A catalogue of sites published inside Yggdrasil',
      builtIn: true,
    ),
    Resource(
      id: 'builtin:howto',
      title: 'HowTo Ygg',
      url: 'http://[222:a8e4:50cd:55c:788e:b0a5:4e2f:a92c]/',
      description: 'Guides, articles and cheatsheets (Yggdrasil wiki)',
      builtIn: true,
    ),
    Resource(
      id: 'builtin:forum',
      title: 'Forum in Yggdrasil',
      url: 'http://[21a:34aa:c782:3ad2:1bf8:73f8:141:66e8]/',
      description: 'A forum in Yggdrasil, about Yggdrasil',
      builtIn: true,
    ),
    Resource(
      id: 'builtin:librespeed',
      title: 'LibreSpeed instance',
      url: 'http://[300:ffb4:8643:34d8::f1fa:1]/',
      description: 'Measure the throughput of your Yggdrasil link',
      builtIn: true,
    ),
    Resource(
      id: 'builtin:peers',
      title: 'Public peers',
      url: 'http://[200:2688:699a:ce30:5897:cd3d:f999:8782]/',
      description: 'The public peer list, served inside the network',
      builtIn: true,
    ),
    Resource(
      id: 'builtin:search',
      title: 'Search engine for Yggdrasil',
      url: 'http://[200:b48d:469e:c7c7:3e13:c41d:ba4d:d2b8]/',
      description: 'A search engine that indexes Yggdrasil sites',
      builtIn: true,
    ),
    Resource(
      id: 'builtin:ipcheck',
      title: 'IP and Port Checker',
      url: 'http://[200:56bd:a9e9:c1fa:8f99:1d3c:3c84:6507]/',
      description: 'Check the address and ports your peer sees',
      builtIn: true,
    ),
    Resource(
      id: 'builtin:myip',
      title: 'Show my IP address',
      url: 'http://[320:9c1:e1fa:a105::ad]/',
      description: 'Shows the Yggdrasil address you are using',
      builtIn: true,
    ),
  ];

  /// The address of the web directory the cloud button reads.
  static const String directoryUrl =
      'http://[21e:a51c:885b:7db0:166e:927:98cd:d186]/';

  /// Refreshes the built-in entries without touching the order the user gave
  /// them: a default keeps its place, a default from a newer build goes on top,
  /// and a built-in the user deleted stays out ([hidden]).
  static List<Resource> _withCurrentBuiltins(
    List<Resource> current,
    Set<String> hidden,
  ) {
    final defaults = {for (final item in _defaultResources) item.id: item};
    final present = <String>{};
    final ordered = <Resource>[];
    for (final item in current) {
      if (!item.builtIn) {
        ordered.add(item);
        continue;
      }
      final fresh = defaults[item.id];
      if (fresh == null || hidden.contains(item.id)) continue;
      present.add(item.id);
      ordered.add(fresh);
    }
    final missing = [
      for (final item in _defaultResources)
        if (!present.contains(item.id) && !hidden.contains(item.id)) item,
    ];
    return [...missing, ...ordered];
  }

  static bool _sameResources(List<Resource> a, List<Resource> b) {
    if (a.length != b.length) return false;
    for (var i = 0; i < a.length; i++) {
      if (a[i].id != b[i].id || a[i].url != b[i].url) return false;
    }
    return true;
  }

  Future<void> _persistResources() =>
      Native.write(_kBook, Resource.listToJson(resources));

  Future<void> _persistHiddenServices() =>
      Native.write(_kHiddenServices, jsonEncode(hiddenServices.toList()));

  static Set<String> _hiddenFromJson(String? raw) {
    if (raw == null || raw.isEmpty) return const {};
    try {
      final list = jsonDecode(raw);
      if (list is! List) return const {};
      return {for (final id in list.whereType<String>()) id};
    } catch (_) {
      return const {};
    }
  }

  Future<void> addResource(Resource resource) async {
    resources = [...resources, resource];
    notifyListeners();
    await _persistResources();
  }

  Future<void> updateResource(Resource resource) async {
    resources = [
      for (final item in resources)
        if (item.id == resource.id) resource else item,
    ];
    notifyListeners();
    await _persistResources();
  }

  Future<void> deleteResource(String id) async {
    final doomed = [
      for (final item in resources)
        if (item.id == id) item,
    ];
    resources = [
      for (final item in resources)
        if (item.id != id) item,
    ];
    if (doomed.any((item) => item.builtIn)) {
      hiddenServices = {...hiddenServices, id};
      await _persistHiddenServices();
    }
    notifyListeners();
    await _persistResources();
  }

  /// Brings back the built-in entries the user deleted. They return on top of
  /// the book in the catalogue order, as on a fresh install.
  Future<int> restoreBuiltIns() async {
    final hidden = hiddenServices;
    if (hidden.isEmpty) return 0;
    hiddenServices = const {};
    resources = _withCurrentBuiltins([
      for (final item in _defaultResources)
        if (hidden.contains(item.id)) item,
      ...resources,
    ], hiddenServices);
    notifyListeners();
    await _persistHiddenServices();
    await _persistResources();
    return hidden.length;
  }

  /// Moves a resource to a new place in the book. The index follows the
  /// `ReorderableListView.onReorderItem` convention: [newIndex] is the slot in
  /// the list after the moved item has been taken out.
  Future<void> reorderResources(int oldIndex, int newIndex) async {
    if (oldIndex < 0 || oldIndex >= resources.length) return;
    final target = newIndex.clamp(0, resources.length - 1);
    if (target == oldIndex) return;
    final next = [...resources];
    final item = next.removeAt(oldIndex);
    next.insert(target, item);
    resources = next;
    await _persistResources();
    notifyListeners();
  }

  Future<int> deleteResources(Iterable<String> ids) async {
    final doomed = ids.toSet();
    if (doomed.isEmpty) return 0;
    final before = resources.length;
    final hiddenBuiltIns = {
      for (final item in resources)
        if (item.builtIn && doomed.contains(item.id)) item.id,
    };
    resources = [
      for (final item in resources)
        if (!doomed.contains(item.id)) item,
    ];
    if (hiddenBuiltIns.isNotEmpty) {
      hiddenServices = {...hiddenServices, ...hiddenBuiltIns};
      await _persistHiddenServices();
    }
    await _persistResources();
    notifyListeners();
    return before - resources.length;
  }

  /// Reads the web directory through the running node. The app process sits
  /// outside the VPN, so the page is fetched by the node itself; without a
  /// tunnel there is nothing to read.
  Future<void> loadDirectory() async {
    if (loadingDirectory) return;
    loadingDirectory = true;
    directoryError = null;
    notifyListeners();
    try {
      final fetched = await Native.fetchUrl(directoryUrl);
      if (!fetched.ok) {
        directoryError = 'directoryFailed';
        return;
      }
      final known = {for (final item in resources) item.url};
      directoryResources = [
        for (final item in WebDirectory.parse(
          fetched.body,
          baseUrl: directoryUrl,
        ))
          if (!known.contains(item.url)) item,
      ];
      if (directoryResources.isEmpty) directoryError = 'directoryEmpty';
    } finally {
      loadingDirectory = false;
      notifyListeners();
    }
  }

  /// How long to wait before checking a failed DNS server again. A resolver can
  /// be slow or briefly unreachable while the link is settling, so one missed
  /// answer is not enough to declare it dead.
  static const List<Duration> _dnsRetryDelays = [
    Duration(seconds: 5),
    Duration(seconds: 15),
  ];

  /// Resolves a real in-network name through every configured DNS server. A
  /// server that fails is checked again after 5 and then 15 seconds; a server
  /// that still does not answer stays in the list and is marked red. A resolver
  /// that is unreachable for a moment must not disappear from "In use": the
  /// user picked it, and it has to be there when it comes back.
  ///
  /// Returns true when the node actually answered for the list (even if every
  /// server failed): an empty result means the stack was not ready yet, and the
  /// caller may try again.
  Future<bool> verifyDns() async {
    if (checkingDns) return false;
    final servers = settings.effectiveDns;
    if (servers.isEmpty || !dnsReady) return false;
    final generation = _dnsGeneration;
    checkingDns = true;
    notifyListeners();
    try {
      final results = await _checkDnsWithRetries(
        servers,
        generation,
        onSettled: (checks) {
          dnsChecks = {
            ...dnsChecks,
            for (final check in checks) check.server: check,
          };
          final recovered = {
            for (final check in checks)
              if (check.ok) check.server,
          };
          if (recovered.isNotEmpty) {
            dnsDead = [
              for (final server in dnsDead)
                if (!recovered.contains(server)) server,
            ];
          }
          notifyListeners();
        },
      );
      // The tunnel can drop while the queries are in flight: a failure then
      // says nothing about the servers, so the results are thrown away instead
      // of marking every server dead.
      if (results == null) return false;
      dnsChecks = {
        ...dnsChecks,
        for (final check in results) check.server: check,
      };
      dnsDead = [
        for (final check in results)
          if (!check.ok) check.server,
      ];
      return true;
    } finally {
      checkingDns = false;
      notifyListeners();
    }
  }

  /// Checks [servers] and retries only the ones that failed. The first failure
  /// is kept private: the previous state stays on screen until the server either
  /// answers or fails all [_dnsRetryDelays] retries. Results that are already
  /// final are reported through [onSettled] as soon as they are known.
  ///
  /// Returns null when the tunnel went down or the native side gave no usable
  /// answer: such a round says nothing about the servers.
  Future<List<DnsCheck>?> _checkDnsWithRetries(
    List<String> servers,
    int generation, {
    void Function(List<DnsCheck> settled)? onSettled,
  }) async {
    final results = <String, DnsCheck>{};
    var pending = [...servers];
    var attempt = 0;
    while (pending.isNotEmpty) {
      if (generation != _dnsGeneration || !dnsReady) return null;
      final checks = await Native.checkDns(pending);
      if (generation != _dnsGeneration || !dnsReady) return null;
      if (checks.isEmpty) return null;
      final byServer = {for (final check in checks) check.server: check};
      final retry = <String>[];
      final settled = <DnsCheck>[];
      for (final server in pending) {
        final check = byServer[server];
        if (check == null) return null;
        results[server] = check;
        if (!check.ok && attempt < _dnsRetryDelays.length) {
          retry.add(server);
        } else {
          settled.add(check);
        }
      }
      if (settled.isNotEmpty) onSettled?.call(settled);
      pending = retry;
      if (pending.isEmpty) break;
      await Future<void>.delayed(_dnsRetryDelays[attempt]);
      attempt++;
    }
    return [
      for (final server in servers)
        if (results[server] != null) results[server]!,
    ];
  }

  /// Forgets the automatic DNS result, so the next snapshot checks the list
  /// again. Called when the DNS mode changes while the tunnel is up.
  void resetDnsVerification() {
    _dnsVerified = false;
    _dnsScheduled = false;
    _dnsReadySince = null;
    _dnsGeneration++;
    _dnsRetry?.cancel();
    _dnsRetry = null;
    notifyListeners();
  }

  /// Checks the resolver that came with the newly selected exit profile. A
  /// full verification may already be running: it started before the switch
  /// and its server list is the old one, so waiting for it is the only way to
  /// measure the new resolver instead of dropping the check.
  Future<void> _checkSwitchedExitDns(String server) async {
    for (var attempt = 0; attempt < 60; attempt++) {
      if (!checkingDns) {
        await checkDnsServer(server);
        return;
      }
      await Future<void>.delayed(const Duration(seconds: 1));
    }
  }

  /// Checks one server that was just added to the list, so the new entry shows
  /// its real state at once instead of waiting for the next full check. The
  /// same 5 s / 15 s retries apply: a single missed answer does not turn the
  /// row red.
  Future<void> checkDnsServer(String server) async {
    if (!dnsReady || server.isEmpty) return;
    if (settings.dnsMode != DnsMode.yggdrasil) return;
    if (checkingDns) return;
    final generation = _dnsGeneration;
    checkingDns = true;
    notifyListeners();
    try {
      final results = await _checkDnsWithRetries(
        [server],
        generation,
        onSettled: (checks) {
          dnsChecks = {
            ...dnsChecks,
            for (final check in checks) check.server: check,
          };
          notifyListeners();
        },
      );
      // Same as in [verifyDns]: a link that dropped mid-check must not leave a
      // red "no answer" on a healthy server.
      if (results == null || results.isEmpty) return;
      dnsChecks = {
        ...dnsChecks,
        for (final check in results) check.server: check,
      };
    } finally {
      checkingDns = false;
      notifyListeners();
    }
  }

  /// Forgets a server the user removed from the list, so the "available"
  /// block offers it again at once instead of hiding it until the next check.
  void forgetDnsDead(String server) {
    dnsDead = [
      for (final item in dnsDead)
        if (item != server) item,
    ];
    notifyListeners();
  }

  /// Re-reads the wiki list of internal DNS servers once per session, so the
  /// available list follows the page instead of the bundled snapshot.
  Future<void> refreshDnsPresets() async {
    try {
      final presets = await _wiki.loadDns();
      if (presets.isEmpty) return;
      final known = {for (final preset in dnsPresets) preset.address};
      final extra = [
        for (final preset in presets)
          if (!known.contains(preset.address)) preset,
      ];
      if (extra.isEmpty) return;
      dnsPresets = [...dnsPresets, ...extra];
      notifyListeners();
    } catch (_) {
      // The bundled list stays.
    }
  }

  Future<int> importResources(Iterable<Resource> selected) async {
    final existing = {for (final item in resources) item.url};
    final added = <Resource>[];
    for (final item in selected) {
      if (existing.add(item.url)) added.add(item);
    }
    if (added.isEmpty) return 0;
    resources = [...resources, ...added];
    // The next browse reads the directory again, so entries published after
    // this import are picked up.
    directoryResources = const [];
    // The book has to show the new entries at once: the write below goes
    // through the platform channel and must never hold the list back.
    notifyListeners();
    await _persistResources();
    return added.length;
  }

  // ------------------------------------------------------------------
  // Split tunnelling
  // ------------------------------------------------------------------

  Future<void> loadInstalledApps({bool force = false}) async {
    if (loadingApps) return;
    if (!force && installedApps.isNotEmpty) return;
    loadingApps = true;
    notifyListeners();
    try {
      final apps = await Native.listApps();
      apps.sort(
        (a, b) => a.label.toLowerCase().compareTo(b.label.toLowerCase()),
      );
      installedApps = apps;
    } finally {
      loadingApps = false;
      notifyListeners();
    }
  }

  Future<void> setSplitApps(List<String> packages) =>
      saveSettings(settings.copyWith(splitApps: packages));

  // ------------------------------------------------------------------
  // Helpers
  // ------------------------------------------------------------------

  static Map<String, dynamic> _decode(String? raw) {
    if (raw == null || raw.isEmpty) return const {};
    try {
      final value = jsonDecode(raw);
      if (value is Map) return Map<String, dynamic>.from(value);
      return const {};
    } catch (_) {
      return const {};
    }
  }

  static String _encode(Map<String, dynamic> value) => jsonEncode(value);

  static List<ProbeResult> _probeFromPeers(List<PeerEntry> entries) => [
    for (final entry in entries)
      ProbeResult(
        uri: entry.uri,
        up: true,
        latencyMs: entry.latencyMs,
        country: entry.country,
        city: entry.city,
        tcpRttMs: entry.tcpRttMs,
      ),
  ];

  static ThemeMode _themeFromCode(String? code) => switch (code) {
    'light' => ThemeMode.light,
    'dark' => ThemeMode.dark,
    _ => ThemeMode.system,
  };

  static String _themeCode(ThemeMode mode) => switch (mode) {
    ThemeMode.light => 'light',
    ThemeMode.dark => 'dark',
    ThemeMode.system => 'system',
  };

  /// Older builds shipped a single DNS server and a third `custom` mode that
  /// duplicated the "Add a server" flow. Two servers are wanted now and the
  /// mode is gone, so the old default is upgraded once; a list the user edited
  /// is left alone.
  static AppSettings _migrateDns(AppSettings value) {
    var next = value;
    if (next.dnsMode == DnsMode.custom) {
      next = next.copyWith(dnsMode: DnsMode.yggdrasil);
    }
    if (next.dnsMode == DnsMode.system) return next;
    if (next.dnsServers.length == 1 &&
        next.dnsServers.first == '308:84:68:55::') {
      return next.copyWith(dnsServers: AppSettings.defaultDnsServers);
    }
    return next;
  }

  /// Before 1.5.43 the built-in pair was 45/15. The desktop client and X-Node
  /// use 90/30: a link that is briefly slow must not be dropped. A pair the
  /// user changed is left alone.
  static AppSettings _migratePeerTimeouts(AppSettings value) {
    if (value.deadPeerTimeoutSec != 45 || value.healthCheckSec != 15) {
      return value;
    }
    return value.copyWith(deadPeerTimeoutSec: 90, healthCheckSec: 30);
  }

  /// Before 1.5.2 the "DNS exit node" switch had no stored flag: its value was
  /// derived from the tunnel list, and a resolver of the active exit profile in
  /// that list meant the switch was on. Keep that state after the upgrade.
  /// Turning the switch off removes the entry, so the guess does not repeat.
  static AppSettings _migrateExitDns(AppSettings value) {
    if (value.exitDnsEnabled || value.dnsMode == DnsMode.system) return value;
    final profile = value.exitActiveProfile;
    if (profile == null || !profile.hasDns) return value;
    if (!value.dnsServers.contains(profile.dnsServer)) return value;
    return value.copyWith(exitDnsEnabled: true);
  }

  /// Country display name.
  String countryNameOf(String slug) => countryName(slug);

  /// Feeds a snapshot through the same path the service stream uses.
  ///
  /// The real entry points are private and need a platform channel, so the
  /// tests call this instead of poking at the fields: the point of the tests is
  /// exactly the "is this a change?" decision made here.
  @visibleForTesting
  void applySnapshotForTest(VpnSnapshot next) => _applySnapshot(next);

  /// The built-in merge the address book runs on start, without a store.
  @visibleForTesting
  static List<Resource> mergeBuiltInsForTest(
    List<Resource> current,
    Set<String> hidden,
  ) => _withCurrentBuiltins(current, hidden);

  /// The order the "DNS exit node" switch gives the tunnel list on start.
  @visibleForTesting
  static AppSettings exitDnsOrderForTest(AppSettings value) =>
      _withExitDnsFirst(value);
}
