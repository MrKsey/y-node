import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:provider/provider.dart';
import 'package:y_node/data/models.dart';
import 'package:y_node/state/app_state.dart';
import 'package:y_node/ui/exit_card.dart';
import 'package:y_node/ui/settings_screen.dart';

/// The exit resolver downloads the Alfis chain on its first start. The app must
/// show that download instead of a broken DNS server: the percentage comes from
/// the exit status and reaches both the exit card and the settings tile.
void main() {
  const profile = ExitProfile(
    id: 'exit-1',
    name: 'Test exit',
    address: '200::1',
    dnsAddress: '200::1',
  );

  ExitProfileStatus statusWith(String dnsState, int percent) =>
      ExitProfileStatus(
        id: 'exit-1',
        name: 'Test exit',
        address: '200::1',
        state: 'online',
        dnsAddress: '200::1',
        dnsPort: 53,
        dnsKnown: true,
        dnsState: dnsState,
        dnsSyncPercent: percent,
      );

  AppState stateWith(ExitProfileStatus profileStatus) {
    final state = AppState();
    state.settings = const AppSettings(
      exitEnabled: true,
      exitDnsEnabled: true,
      exitProfiles: [profile],
      dnsServers: ['200::1'],
    );
    state.snapshot = VpnSnapshot(
      status: 'connected',
      exit: ExitStatus(
        enabled: true,
        state: 'online',
        activeId: 'exit-1',
        profiles: [profileStatus],
        udp: const ExitUdpStatus(enabled: true, state: 'idle'),
        updatedAt: 1,
      ),
    );
    return state;
  }

  testWidgets('the exit card shows the chain percentage', (tester) async {
    final state = stateWith(statusWith('syncing', 42));
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(child: ExitNodeCard(state: state)),
        ),
      ),
    );
    await tester.pump();

    expect(find.text('Exit DNS is loading the chain: 42%'), findsOneWidget);
  });

  testWidgets('the exit card shows the phase before the first block', (
    tester,
  ) async {
    final state = stateWith(statusWith('starting', 0));
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(child: ExitNodeCard(state: state)),
        ),
      ),
    );
    await tester.pump();

    expect(
      find.text('Exit DNS is starting: the chain is not loaded yet'),
      findsOneWidget,
    );
  });

  testWidgets('a ready resolver shows no progress row', (tester) async {
    final state = stateWith(statusWith('ready', 100));
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: SingleChildScrollView(child: ExitNodeCard(state: state)),
        ),
      ),
    );
    await tester.pump();

    expect(find.textContaining('Exit DNS is loading'), findsNothing);
    expect(find.textContaining('Exit DNS is starting'), findsNothing);
  });

  testWidgets('the settings DNS tile shows the percentage', (tester) async {
    tester.view.physicalSize = const Size(1200, 4000);
    tester.view.devicePixelRatio = 1;
    addTearDown(tester.view.reset);

    final state = stateWith(statusWith('syncing', 42));
    // The tile replaces "Not working" only after a failed check, so the app
    // needs one: a resolver that is still loading answers nothing yet.
    state.dnsChecks = {
      '200::1': const DnsCheck(server: '200::1', ok: false, ms: 0),
    };
    await tester.pumpWidget(
      ChangeNotifierProvider<AppState>.value(
        value: state,
        child: const MaterialApp(home: SettingsScreen()),
      ),
    );
    await tester.pump();

    expect(find.text('Initializing: 42%'), findsOneWidget);
  });

  test('the model reads the bridge payload', () {
    final status = ExitProfileStatus.fromJson({
      'id': 'exit-1',
      'name': 'Test exit',
      'address': '200::1',
      'dnsAddress': '200::1',
      'dnsPort': 53,
      'dnsState': 'syncing',
      'dnsSyncPercent': 42,
      'dnsSyncHave': 1000,
      'dnsSyncHeight': 24786,
    });

    expect(status.dnsStarting, isTrue);
    expect(status.dnsSyncPercent, 42);
  });
}
